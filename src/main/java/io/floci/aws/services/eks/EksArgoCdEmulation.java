package io.floci.aws.services.eks;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.eks.model.Cluster;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.MissingNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The cluster side of the EKS ArgoCD capability, which is no ArgoCD: it installs the {@code argoproj.io} CRDs a
 * chart of {@code Application} and {@code AppProject} objects needs, creates the capability's namespace, and reads
 * the webhook shared secret the cluster holds. Everything runs through {@code kubectl} in the cluster's k3s
 * container, as the rest of the EKS emulation does. A cluster with no container (EKS mock mode) has none of this.
 */
@ApplicationScoped
public class EksArgoCdEmulation {

    private static final Logger LOG = Logger.getLogger(EksArgoCdEmulation.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    static final String CRD_GROUP = "argoproj.io";
    static final List<String> CRD_NAMES = List.of("applications." + CRD_GROUP, "appprojects." + CRD_GROUP);

    /**
     * The secret the managed ArgoCD reads its GitHub webhook secret from: the Kubernetes secret EKS documents for the
     * capability, labelled {@link #WEBHOOK_SECRET_LABEL}, holding {@link #WEBHOOK_SECRET_KEY}.
     */
    static final String WEBHOOK_SECRET_NAME = "argocd-webhook-creds-secret";
    static final String WEBHOOK_SECRET_LABEL = "argocd.argoproj.io/secret-type";
    static final String WEBHOOK_SECRET_LABEL_VALUE = "webhook";
    static final String WEBHOOK_SECRET_KEY = "webhook.github.secret";
    /** Where upstream ArgoCD itself keeps {@link #WEBHOOK_SECRET_KEY}; read when no webhook secret exists. */
    private static final String ARGOCD_SECRET_NAME = "argocd-secret";

    private static final Duration SECRET_CACHE_TTL = Duration.ofSeconds(3);
    private static final int KUBECTL_TIMEOUT_SECONDS = 15;

    /** Runs a command in the cluster's server container, keeping stdout and stderr apart. */
    @FunctionalInterface
    interface Kubectl {
        ContainerExec.Result run(Cluster cluster, String[] command, int timeoutSeconds);
    }

    private record CachedSecret(Optional<String> secret, Instant readAt) {}

    private final Kubectl kubectl;
    private final Clock clock;
    private final Duration installTimeout;
    private final Duration installRetryInterval;
    private final Map<String, CachedSecret> secretCache = new ConcurrentHashMap<>();

    @Inject
    public EksArgoCdEmulation(EksClusterManager clusterManager) {
        this((cluster, command, timeout) ->
                        clusterManager.execInContainerSeparatingStderr(cluster.getContainerId(), command, timeout),
                Clock.systemUTC(), Duration.ofSeconds(180), Duration.ofSeconds(3));
    }

    EksArgoCdEmulation(Kubectl kubectl, Clock clock, Duration installTimeout, Duration installRetryInterval) {
        this.kubectl = kubectl;
        this.clock = clock;
        this.installTimeout = installTimeout;
        this.installRetryInterval = installRetryInterval;
    }

    /** Whether the cluster has a container to run {@code kubectl} in, which a cluster in mock mode has not. */
    boolean hasKubernetes(Cluster cluster) {
        return cluster.getContainerId() != null && !cluster.getContainerId().isBlank();
    }

    /**
     * Creates the capability's namespace and the {@code applications} and {@code appprojects} CRDs, and waits for
     * the CRDs to be served. The API server of a cluster that has only just started may not answer yet, so a failed
     * apply is retried until {@code installTimeout}. Idempotent, so a restore applies it again.
     *
     * @throws IllegalStateException when the cluster did not take them in time
     */
    void install(Cluster cluster, String namespace) {
        String manifest = manifest(namespace);
        Instant deadline = clock.instant().plus(installTimeout);
        String failure;
        while (true) {
            ContainerExec.Result applied = kubectl.run(cluster, EksClusterManager.kubectlApply(manifest),
                    KUBECTL_TIMEOUT_SECONDS);
            if (!applied.timedOut() && applied.exitCode() == 0) {
                ContainerExec.Result established = establishedCrds(cluster);
                if (!established.timedOut() && established.exitCode() == 0) {
                    LOG.infov("Installed the ArgoCD CRDs and namespace {0} on EKS cluster {1}", namespace,
                            cluster.getName());
                    return;
                }
                failure = "the CRDs were not established: " + established.summary();
            } else {
                failure = "kubectl apply failed: " + applied.summary();
            }
            if (!clock.instant().isBefore(deadline)) {
                throw new IllegalStateException("Could not install the ArgoCD CRDs on cluster " + cluster.getName()
                        + ": " + failure);
            }
            sleep(installRetryInterval);
        }
    }

    private ContainerExec.Result establishedCrds(Cluster cluster) {
        List<String> command = new ArrayList<>(List.of("kubectl", "wait", "--for=condition=Established",
                "--timeout=60s"));
        CRD_NAMES.forEach(name -> command.add("crd/" + name));
        return kubectl.run(cluster, command.toArray(String[]::new), 70);
    }

    /**
     * The GitHub webhook shared secret the cluster holds for the capability in {@code namespace}, read afresh unless it
     * was read in the last few seconds, since it is synced into the cluster after the capability exists. Empty while
     * there is none, as for ArgoCD itself, which then takes any webhook. Only named secrets are read, never a list of
     * the namespace's: the one EKS names, one labelled as a webhook secret, then ArgoCD's own {@code argocd-secret}.
     *
     * @throws IllegalStateException when the cluster could not be asked, or a webhook secret exists but holds no usable
     *                               value, so the webhook neither opens nor takes a delivery on a guess
     */
    Optional<String> webhookSecret(Cluster cluster, String namespace) {
        String cacheKey = cluster.getArn() + "/" + namespace;
        CachedSecret cached = secretCache.get(cacheKey);
        Instant now = clock.instant();
        if (cached != null && now.isBefore(cached.readAt().plus(SECRET_CACHE_TTL))) {
            return cached.secret();
        }
        Optional<String> secret = readWebhookSecret(cluster, namespace);
        secretCache.put(cacheKey, new CachedSecret(secret, now));
        return secret;
    }

    /** Forgets what was read for a capability's namespace, so a recreated one reads the cluster again. */
    void forget(Cluster cluster, String namespace) {
        secretCache.remove(cluster.getArn() + "/" + namespace);
    }

    private Optional<String> readWebhookSecret(Cluster cluster, String namespace) {
        JsonNode named = get(cluster, namespace, "secret", WEBHOOK_SECRET_NAME);
        if (!named.isMissingNode()) {
            return Optional.of(value(named));
        }
        for (JsonNode labelled : get(cluster, namespace, "secrets", "-l",
                WEBHOOK_SECRET_LABEL + "=" + WEBHOOK_SECRET_LABEL_VALUE).path("items")) {
            return Optional.of(value(labelled));
        }
        JsonNode own = get(cluster, namespace, "secret", ARGOCD_SECRET_NAME);
        return own.isMissingNode() || own.path("data").path(WEBHOOK_SECRET_KEY).isMissingNode()
                ? Optional.empty() : Optional.of(value(own));
    }

    /** {@code kubectl get <kind> <args> -o json}: the object, or a missing node for one the cluster does not have. */
    private JsonNode get(Cluster cluster, String namespace, String kind, String... selector) {
        List<String> command = new ArrayList<>(List.of("kubectl", "--request-timeout=5s", "get", kind));
        command.addAll(List.of(selector));
        command.addAll(List.of("-n", namespace, "-o", "json"));
        if (selector.length == 1) {
            command.add("--ignore-not-found");
        }
        ContainerExec.Result result = kubectl.run(cluster, command.toArray(String[]::new), KUBECTL_TIMEOUT_SECONDS);
        if (result.timedOut() || result.exitCode() != 0) {
            throw new IllegalStateException("Could not read " + kind + " " + String.join(" ", selector)
                    + " of namespace " + namespace + " of cluster " + cluster.getName() + ": " + result.summary());
        }
        if (result.stdout().isBlank()) {
            return MissingNode.getInstance();
        }
        try {
            return MAPPER.readTree(result.stdout());
        } catch (RuntimeException e) {
            throw new IllegalStateException("kubectl returned no JSON for " + kind + ": " + e.getMessage(), e);
        }
    }

    /** The decoded {@link #WEBHOOK_SECRET_KEY} of a secret; a value that is missing, empty or not base64 is refused. */
    private static String value(JsonNode secret) {
        String name = secret.path("metadata").path("name").asString("");
        String encoded = secret.path("data").path(WEBHOOK_SECRET_KEY).asString("");
        try {
            String decoded = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
            if (!decoded.isEmpty()) {
                return decoded;
            }
        } catch (IllegalArgumentException invalid) {
            // Refused below, as an empty value is.
        }
        throw new IllegalStateException("Secret " + name + " holds no usable " + WEBHOOK_SECRET_KEY);
    }

    /** The namespace and the two CRDs as one {@code List} for {@code kubectl apply}. */
    static String manifest(String namespace) {
        Map<String, Object> list = new LinkedHashMap<>();
        list.put("apiVersion", "v1");
        list.put("kind", "List");
        list.put("items", List.of(
                Map.of("apiVersion", "v1", "kind", "Namespace", "metadata", Map.of("name", namespace)),
                crd("Application", "applications", List.of("app", "apps")),
                crd("AppProject", "appprojects", List.of("appproj", "appprojs"))));
        return MAPPER.writeValueAsString(list);
    }

    /**
     * A CRD that accepts any object, as ArgoCD's own are checked by its controllers and not the API server. The
     * status subresource is on, as ArgoCD's {@code Application} has one, so a {@code kubectl patch --subresource}
     * of a status works.
     */
    private static Map<String, Object> crd(String kind, String plural, List<String> shortNames) {
        Map<String, Object> version = new LinkedHashMap<>();
        version.put("name", "v1alpha1");
        version.put("served", true);
        version.put("storage", true);
        version.put("schema", Map.of("openAPIV3Schema",
                Map.of("type", "object", "x-kubernetes-preserve-unknown-fields", true)));
        version.put("subresources", Map.of("status", Map.of()));
        Map<String, Object> names = new LinkedHashMap<>();
        names.put("kind", kind);
        names.put("listKind", kind + "List");
        names.put("plural", plural);
        names.put("singular", kind.toLowerCase(Locale.ROOT));
        names.put("shortNames", shortNames);
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("group", CRD_GROUP);
        spec.put("scope", "Namespaced");
        spec.put("names", names);
        spec.put("versions", List.of(version));
        Map<String, Object> crd = new LinkedHashMap<>();
        crd.put("apiVersion", "apiextensions.k8s.io/v1");
        crd.put("kind", "CustomResourceDefinition");
        crd.put("metadata", Map.of("name", plural + "." + CRD_GROUP));
        crd.put("spec", spec);
        return crd;
    }

    private static void sleep(Duration interval) {
        try {
            Thread.sleep(interval.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while installing the ArgoCD CRDs", e);
        }
    }
}
