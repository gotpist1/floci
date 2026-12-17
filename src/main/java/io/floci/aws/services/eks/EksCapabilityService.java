package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.eks.model.Capability;
import io.floci.aws.services.eks.model.CapabilityConfiguration;
import io.floci.aws.services.eks.model.CapabilitySummary;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.CreateAccessEntryRequest;
import io.floci.aws.services.eks.model.CreateCapabilityRequest;
import io.floci.aws.services.eks.model.Update;
import io.floci.aws.services.eks.model.UpdateCapabilityRequest;
import io.floci.aws.services.eks.model.UpdateParam;
import io.floci.aws.services.iam.IamService;
import io.floci.core.storage.StorageBackend;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * The EKS Capabilities API: ArgoCD, ACK and KRO capabilities of a cluster. A capability is created CREATING and
 * turns ACTIVE once its cluster side is in place ({@link EksArgoCdEmulation} for ARGOCD, nothing for the others),
 * which runs off the request, as a real capability is brought up. Capabilities are kept per cluster, like add-ons.
 */
@ApplicationScoped
public class EksCapabilityService {

    static final String TYPE_ARGOCD = "ARGOCD";
    static final String TYPE_ACK = "ACK";
    static final String TYPE_KRO = "KRO";
    private static final Set<String> TYPES = Set.of(TYPE_ARGOCD, TYPE_ACK, TYPE_KRO);
    private static final Set<String> ARGOCD_ROLES = Set.of("ADMIN", "EDITOR", "VIEWER");
    private static final Set<String> IDENTITY_TYPES = Set.of("SSO_USER", "SSO_GROUP");
    private static final String RETAIN = "RETAIN";
    static final String DEFAULT_ARGOCD_NAMESPACE = "argocd";

    /** The software version a capability reports, by type; Floci runs none of it, so these only look the part. */
    private static final Map<String, String> VERSIONS = Map.of(
            TYPE_ARGOCD, "3.1.8-eks-1", TYPE_ACK, "1.0.0-eks-1", TYPE_KRO, "0.5.1-eks-1");

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern ENDPOINT_PREFIX = Pattern.compile("[a-z0-9]([a-z0-9-]*[a-z0-9])?");
    private static final Pattern ACK_SERVICE = Pattern.compile("[a-z][a-z0-9]*");
    private static final Pattern NAMESPACE = Pattern.compile("[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?");
    private static final int DEFAULT_PAGE_SIZE = 100;
    private static final int MAX_PAGE_SIZE = 100;

    /** The path under which a capability's ArgoCD answers, below Floci's own base URL. */
    static final String SERVER_PATH = "/_floci/eks/capabilities/";

    private static final Logger LOG = Logger.getLogger(EksCapabilityService.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final StorageBackend<String, StoredCapability> storage;
    private final StorageBackend<String, StoredCapabilityUpdate> updatesStorage;
    private final StorageBackend<String, String> deletedArns;
    private final IamService iam;
    private final EksArgoCdEmulation argoCd;
    private final EksAccessEntryService accessEntries;
    private final Supplier<String> baseUrl;
    private final Executor executor;

    @Inject
    public EksCapabilityService(StorageFactory storageFactory, IamService iam, EksArgoCdEmulation argoCd,
                                EksAccessEntryService accessEntries, EmulatorConfig config) {
        this(storageFactory.create("eks", "eks-capabilities.json",
                        new TypeReference<Map<String, StoredCapability>>() {}),
                storageFactory.create("eks", "eks-capability-updates.json",
                        new TypeReference<Map<String, StoredCapabilityUpdate>>() {}),
                storageFactory.create("eks", "eks-capability-deleted-arns.json",
                        new TypeReference<Map<String, String>>() {}),
                iam, argoCd, accessEntries, config::effectiveBaseUrl, Executors.newVirtualThreadPerTaskExecutor());
    }

    EksCapabilityService(StorageBackend<String, StoredCapability> storage,
                         StorageBackend<String, StoredCapabilityUpdate> updatesStorage,
                         StorageBackend<String, String> deletedArns, IamService iam, EksArgoCdEmulation argoCd,
                         EksAccessEntryService accessEntries, Supplier<String> baseUrl, Executor executor) {
        this.storage = storage;
        this.updatesStorage = updatesStorage;
        this.deletedArns = deletedArns;
        this.iam = iam;
        this.argoCd = argoCd;
        this.accessEntries = accessEntries;
        this.baseUrl = baseUrl;
        this.executor = executor;
    }

    /**
     * What is kept of a capability: the record as EKS answers it, bar the {@code serverUrl} that follows Floci's base
     * URL, with the id its ARN and webhook route end in, the account that owns it, the token that created it, and
     * whether the access entry of its role is one it made, and so removes.
     */
    @RegisterForReflection
    public record StoredCapability(Capability capability, String id, String accountId, String clientRequestToken,
                                   boolean ownsAccessEntry) {

        public StoredCapability(Capability capability, String id, String accountId, String clientRequestToken) {
            this(capability, id, accountId, clientRequestToken, false);
        }

        StoredCapability with(Capability changed) {
            return new StoredCapability(changed, id, accountId, clientRequestToken, ownsAccessEntry);
        }
    }

    @RegisterForReflection
    public record StoredCapabilityUpdate(Update update, String capabilityName) {}

    @RegisterForReflection
    public record CapabilitiesPage(List<CapabilitySummary> capabilities, String nextToken) {}

    /** What an ArgoCD capability's webhook route needs to find its cluster and the secret it holds. */
    record WebhookTarget(String accountId, String region, String clusterName, String namespace) {}

    /** Finds a cluster by its account, Region and name, as {@code EksService.findAuthenticationCluster} does. */
    @FunctionalInterface
    interface ClusterLookup {
        Optional<Cluster> find(String accountId, String region, String clusterName);
    }

    public Capability create(Cluster cluster, CreateCapabilityRequest request) {
        EksAddonService.requireActiveCluster(cluster);
        if (request == null) {
            throw new AwsException("InvalidParameterException", "capabilityName is required", 400);
        }
        String name = requireName(request.capabilityName());
        String type = requireType(request.type());
        validateRoleArn(request.roleArn());
        if (request.deletePropagationPolicy() == null || request.deletePropagationPolicy().isBlank()) {
            throw new AwsException("InvalidParameterException", "deletePropagationPolicy is required", 400);
        }
        validateDeletePropagationPolicy(request.deletePropagationPolicy());
        CapabilityConfiguration configuration = createConfiguration(cluster, type, request.configuration());
        Map<String, String> tags = request.tags() == null ? Map.of() : request.tags();
        validateTags(tags);

        StoredCapability created;
        synchronized (this) {
            String key = prefix(cluster) + name.toLowerCase(Locale.ROOT);
            String account = account(cluster);
            Optional<StoredCapability> existing = AccountAwareStorageBackend.getInAccount(storage, account, key);
            if (existing.isPresent()) {
                StoredCapability stored = existing.get();
                if (request.clientRequestToken() != null && !request.clientRequestToken().isBlank()
                        && request.clientRequestToken().equals(stored.clientRequestToken())) {
                    if (parametersMatch(stored.capability(), request, type, configuration, tags)) {
                        return respond(stored);
                    }
                    throw new AwsException("InvalidParameterException", EksAddonService.TOKEN_REUSED, 400);
                }
                throw new AwsException("ResourceInUseException", "Capability already exists: " + name, 409);
            }
            if (TYPE_ARGOCD.equals(type) && hasArgoCd(cluster)) {
                throw new AwsException("ResourceLimitExceededException",
                        "Cluster " + cluster.getName() + " already has an " + TYPE_ARGOCD + " capability", 400);
            }

            String id = UUID.randomUUID().toString();
            double now = EpochSeconds.fromInstant(Instant.now());
            Capability capability = new Capability(name, arn(cluster, type, name, id), cluster.getName(), type,
                    request.roleArn(), "CREATING", VERSIONS.get(type), configuration, Map.copyOf(tags),
                    new Capability.Health(List.of()), now, now, request.deletePropagationPolicy());
            created = new StoredCapability(capability, id, account, request.clientRequestToken(),
                    ensureAccessEntry(cluster, request.roleArn()));
            AccountAwareStorageBackend.putInAccount(storage, account, key, created);
            AccountAwareStorageBackend.deleteInAccount(deletedArns, account, key);
        }
        LOG.infov("Created EKS capability {0} ({1}) on cluster {2}", name, type, cluster.getName());
        executor.execute(() -> complete(cluster, created));
        return respond(created);
    }

    public Capability describe(Cluster cluster, String capabilityName) {
        return respond(require(cluster, capabilityName));
    }

    public CapabilitiesPage list(Cluster cluster, Integer maxResults, String nextToken) {
        EksAddonService.requireActiveCluster(cluster);
        String p = prefix(cluster);
        List<CapabilitySummary> summaries = AccountAwareStorageBackend.scanInAccount(storage, account(cluster),
                        key -> key.startsWith(p)).stream()
                .map(StoredCapability::capability)
                .map(c -> new CapabilitySummary(c.capabilityName(), c.arn(), c.type(), c.status(), c.version(),
                        c.createdAt(), c.modifiedAt()))
                .sorted(Comparator.comparing(CapabilitySummary::capabilityName))
                .toList();
        PaginatedResult<CapabilitySummary> page = Pagination.paginate(summaries, CapabilitySummary::capabilityName,
                maxResults, nextToken, DEFAULT_PAGE_SIZE, MAX_PAGE_SIZE, "InvalidParameterException");
        return new CapabilitiesPage(page.items(), page.nextToken());
    }

    /**
     * Updates the role, the ArgoCD RBAC role mappings and network access, or the delete propagation policy. The
     * change applies at once and the capability stays ACTIVE; the update it returns is already Successful.
     */
    public synchronized Update update(Cluster cluster, String capabilityName, UpdateCapabilityRequest request) {
        StoredCapability stored = require(cluster, capabilityName);
        Capability current = stored.capability();
        if (!"ACTIVE".equals(current.status())) {
            throw new AwsException("ResourceInUseException", "Capability " + current.capabilityName()
                    + " is " + current.status() + " and cannot be updated", 409);
        }
        List<UpdateParam> params = new ArrayList<>();
        String roleArn = current.roleArn();
        String policy = current.deletePropagationPolicy();
        CapabilityConfiguration configuration = current.configuration();
        if (request != null) {
            if (request.roleArn() != null) {
                validateRoleArn(request.roleArn());
                roleArn = request.roleArn();
                params.add(new UpdateParam("RoleArn", roleArn));
            }
            if (request.deletePropagationPolicy() != null) {
                validateDeletePropagationPolicy(request.deletePropagationPolicy());
                policy = request.deletePropagationPolicy();
            }
            if (request.configuration() != null && request.configuration().argoCd() != null) {
                if (!TYPE_ARGOCD.equals(current.type())) {
                    throw new AwsException("InvalidParameterException",
                            "argoCd configuration is only valid for an " + TYPE_ARGOCD + " capability", 400);
                }
                configuration = updateArgoCd(current.configuration(), request.configuration().argoCd(), params);
            }
            if (request.configuration() != null && request.configuration().ack() != null) {
                if (!TYPE_ACK.equals(current.type())) {
                    throw new AwsException("InvalidParameterException",
                            "ack configuration is only valid for an " + TYPE_ACK + " capability", 400);
                }
                configuration = new CapabilityConfiguration(null,
                        mergeAck(current.configuration().ack(), request.configuration().ack(), params));
            }
        }
        double now = EpochSeconds.fromInstant(Instant.now());
        Capability updated = new Capability(current.capabilityName(), current.arn(), current.clusterName(),
                current.type(), roleArn, current.status(), current.version(), configuration, current.tags(),
                current.health(), current.createdAt(), now, policy);
        boolean owns = stored.ownsAccessEntry();
        if (!roleArn.equals(current.roleArn())) {
            // The role's entry goes with the capability that made it, unless another capability still uses the role.
            releaseAccessEntry(cluster, stored, current.roleArn());
            owns = ensureAccessEntry(cluster, roleArn);
        }
        AccountAwareStorageBackend.putInAccount(storage, stored.accountId(), key(cluster, capabilityName),
                new StoredCapability(updated, stored.id(), stored.accountId(), stored.clientRequestToken(), owns));
        Update update = new Update(UUID.randomUUID().toString(), "Successful", "CapabilityUpdate", params, now,
                List.of());
        AccountAwareStorageBackend.putInAccount(updatesStorage, stored.accountId(),
                prefix(cluster) + update.id(), new StoredCapabilityUpdate(update, current.capabilityName()));
        LOG.infov("Updated EKS capability {0} on cluster {1}", capabilityName, cluster.getName());
        return update;
    }

    /**
     * Deletes the capability and answers it as DELETING. With RETAIN, the only policy EKS has, what the capability
     * made in the cluster stays: the CRDs, the namespace and the objects in it.
     */
    public synchronized Capability delete(Cluster cluster, String capabilityName) {
        StoredCapability stored = require(cluster, capabilityName);
        String key = key(cluster, capabilityName);
        AccountAwareStorageBackend.putInAccount(deletedArns, stored.accountId(), key, stored.capability().arn());
        AccountAwareStorageBackend.deleteInAccount(storage, stored.accountId(), key);
        purgeUpdates(cluster, stored);
        releaseAccessEntry(cluster, stored, stored.capability().roleArn());
        forgetSecret(cluster, stored.capability());
        Capability c = stored.capability();
        LOG.infov("Deleted EKS capability {0} on cluster {1}", capabilityName, cluster.getName());
        return respond(new StoredCapability(new Capability(c.capabilityName(), c.arn(), c.clusterName(), c.type(),
                c.roleArn(), "DELETING", c.version(), c.configuration(), c.tags(), c.health(), c.createdAt(),
                EpochSeconds.fromInstant(Instant.now()), c.deletePropagationPolicy()),
                stored.id(), stored.accountId(), stored.clientRequestToken()));
    }

    /** Whether the cluster has a capability of that name, for a lookup that must not fail. */
    public boolean hasCapability(Cluster cluster, String capabilityName) {
        return AccountAwareStorageBackend.getInAccount(storage, account(cluster), key(cluster, capabilityName))
                .isPresent();
    }

    /** The update an UpdateCapability of this capability made. */
    public Update describeUpdate(Cluster cluster, String updateId, String capabilityName) {
        EksAddonService.requireActiveCluster(cluster);
        StoredCapabilityUpdate stored = AccountAwareStorageBackend.getInAccount(updatesStorage, account(cluster),
                        prefix(cluster) + updateId)
                .filter(found -> found.capabilityName().equalsIgnoreCase(capabilityName.trim()))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No update: " + updateId + " found for capability: " + capabilityName, 404));
        return stored.update();
    }

    /** The ids of the updates made to the capability, oldest first. */
    public PaginatedResult<String> listUpdateIds(Cluster cluster, String capabilityName, Integer maxResults,
                                                 String nextToken) {
        String p = prefix(cluster);
        List<Update> updates = AccountAwareStorageBackend.scanInAccount(updatesStorage, account(cluster),
                        key -> key.startsWith(p)).stream()
                .filter(u -> u.capabilityName().equalsIgnoreCase(capabilityName.trim()))
                .map(StoredCapabilityUpdate::update)
                .toList();
        PaginatedResult<Update> page = Pagination.paginate(updates,
                u -> String.format("%020.6f|%s", u.createdAt(), u.id()), maxResults, nextToken, DEFAULT_PAGE_SIZE,
                MAX_PAGE_SIZE, "InvalidParameterException");
        return new PaginatedResult<>(page.items().stream().map(Update::id).toList(), page.nextToken());
    }

    /** The ARN of a capability EKS holds or held, so a scoped IAM policy still authorizes its deletion waiter. */
    public Optional<String> authorizationArn(Cluster cluster, String capabilityName) {
        if (capabilityName == null || capabilityName.isBlank()) {
            return Optional.empty();
        }
        String key = key(cluster, capabilityName);
        return AccountAwareStorageBackend.getInAccount(storage, account(cluster), key)
                .map(stored -> stored.capability().arn())
                .or(() -> AccountAwareStorageBackend.getInAccount(deletedArns, account(cluster), key));
    }

    /** Drops what is kept of a deleted cluster's capabilities, as its add-ons are dropped. */
    public synchronized void deleteClusterCapabilities(Cluster cluster) {
        if (cluster == null) {
            return;
        }
        String p = prefix(cluster);
        for (StoredCapability stored : AccountAwareStorageBackend.scanInAccount(storage, account(cluster),
                key -> key.startsWith(p))) {
            forgetSecret(cluster, stored.capability());
        }
        for (StorageBackend<String, ?> store : List.of(storage, updatesStorage, deletedArns)) {
            store.keys().stream().filter(k -> k.startsWith(p)).toList().forEach(store::delete);
        }
    }

    /**
     * The access entry EKS makes for a capability's role, so the role can reach the cluster. Returns whether this call
     * made it: an entry that exists already is left as it is and is not the capability's to remove. A cluster that
     * takes no access entries (authentication mode {@code CONFIG_MAP}) gets none.
     */
    private boolean ensureAccessEntry(Cluster cluster, String roleArn) {
        if (!accessEntries.usesAccessEntries(cluster) || accessEntries.exists(cluster, roleArn)) {
            return false;
        }
        accessEntries.create(cluster, new CreateAccessEntryRequest(roleArn, "STANDARD", null, null, null, null));
        return true;
    }

    /**
     * Removes the access entry of {@code roleArn} when {@code leaving} made it, and no other capability of the cluster
     * uses the role; with another one that does, that one takes over removing it.
     */
    private void releaseAccessEntry(Cluster cluster, StoredCapability leaving, String roleArn) {
        if (!leaving.ownsAccessEntry()) {
            return;
        }
        String p = prefix(cluster);
        Optional<StoredCapability> sharer = AccountAwareStorageBackend.scanInAccount(storage, leaving.accountId(),
                        key -> key.startsWith(p)).stream()
                .filter(other -> !other.id().equals(leaving.id()) && roleArn.equals(other.capability().roleArn()))
                .findFirst();
        if (sharer.isPresent()) {
            AccountAwareStorageBackend.putInAccount(storage, leaving.accountId(),
                    key(cluster, sharer.get().capability().capabilityName()), new StoredCapability(
                            sharer.get().capability(), sharer.get().id(), sharer.get().accountId(),
                            sharer.get().clientRequestToken(), true));
            return;
        }
        try {
            if (accessEntries.exists(cluster, roleArn)) {
                accessEntries.delete(cluster, roleArn);
            }
        } catch (AwsException e) {
            LOG.warnv("Could not remove the access entry of {0} on EKS cluster {1}: {2}", roleArn,
                    cluster.getName(), e.getMessage());
        }
    }

    private void purgeUpdates(Cluster cluster, StoredCapability stored) {
        String p = prefix(cluster);
        for (String key : updatesStorage.keys().stream().filter(k -> k.startsWith(p)).toList()) {
            AccountAwareStorageBackend.getInAccount(updatesStorage, stored.accountId(), key)
                    .filter(u -> u.capabilityName().equalsIgnoreCase(stored.capability().capabilityName()))
                    .ifPresent(u -> AccountAwareStorageBackend.deleteInAccount(updatesStorage, stored.accountId(),
                            key));
        }
    }

    private void forgetSecret(Cluster cluster, Capability capability) {
        if (TYPE_ARGOCD.equals(capability.type())) {
            argoCd.forget(cluster, namespaceOf(capability));
        }
    }

    /**
     * Applies {@code change} to the tags of the capability {@code capabilityArn} names on {@code cluster} and returns
     * them, or empty when the cluster has no capability with that ARN. This is how TagResource, UntagResource and
     * ListTagsForResource reach a capability.
     */
    public synchronized Optional<Map<String, String>> retag(Cluster cluster, String capabilityName,
                                                            String capabilityArn,
                                                            UnaryOperator<Map<String, String>> change) {
        String key = key(cluster, capabilityName);
        Optional<StoredCapability> found = AccountAwareStorageBackend.getInAccount(storage, account(cluster), key)
                .filter(stored -> capabilityArn.equals(stored.capability().arn()));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        StoredCapability stored = found.get();
        Capability c = stored.capability();
        Map<String, String> tags = Map.copyOf(change.apply(c.tags() == null ? Map.of() : c.tags()));
        if (!tags.equals(c.tags())) {
            Capability retagged = new Capability(c.capabilityName(), c.arn(), c.clusterName(), c.type(), c.roleArn(),
                    c.status(), c.version(), c.configuration(), tags, c.health(), c.createdAt(), c.modifiedAt(),
                    c.deletePropagationPolicy());
            AccountAwareStorageBackend.putInAccount(storage, stored.accountId(), key,
                    stored.with(retagged));
        }
        return Optional.of(tags);
    }

    /** The tags of the capability named {@code capabilityName} of {@code cluster} in {@code account}, read in place. */
    Optional<Map<String, String>> tagsInAccount(String account, Cluster cluster, String capabilityName,
                                                String capabilityArn) {
        return AccountAwareStorageBackend.readInAccount(storage, account, key(cluster, capabilityName))
                .filter(stored -> capabilityArn.equals(stored.capability().arn()))
                .map(stored -> stored.capability().tags());
    }

    /** What the webhook route of the ArgoCD capability {@code id} needs, or empty for an id no capability has. */
    Optional<WebhookTarget> webhookTarget(String id) {
        return AccountAwareStorageBackend.entriesInEveryAccount(storage, null, key -> true).stream()
                .map(AccountAwareStorageBackend.AccountEntry::value)
                .filter(stored -> id.equals(stored.id()) && TYPE_ARGOCD.equals(stored.capability().type()))
                .findFirst()
                .map(stored -> new WebhookTarget(stored.accountId(),
                        AwsArnUtils.parse(stored.capability().arn()).region(), stored.capability().clusterName(),
                        namespaceOf(stored.capability())));
    }

    /** Whether {@code cluster} holds the capability {@code id}, not one made on a cluster it replaced. */
    boolean heldBy(Cluster cluster, String id) {
        String p = prefix(cluster);
        return AccountAwareStorageBackend.scanInAccount(storage, account(cluster), key -> key.startsWith(p)).stream()
                .anyMatch(stored -> id.equals(stored.id()));
    }

    /**
     * Brings the capabilities up again after a restart: one still CREATING, or CREATE_FAILED, is tried again, and an
     * ArgoCD one has its cluster side applied again, as the cluster may have been made anew. Runs off the caller.
     */
    void restore(ClusterLookup lookup) {
        for (AccountAwareStorageBackend.AccountEntry<StoredCapability> entry
                : AccountAwareStorageBackend.entriesInEveryAccount(storage, null, key -> true)) {
            StoredCapability stored = entry.value();
            AwsArnUtils.Arn arn = AwsArnUtils.parse(stored.capability().arn());
            executor.execute(() -> {
                Optional<Cluster> cluster = lookup.find(stored.accountId(), arn.region(),
                        stored.capability().clusterName());
                if (cluster.isEmpty()) {
                    LOG.warnv("Cluster {0} of the {1} capability {2} was not found, so it is left as it is",
                            stored.capability().clusterName(), stored.capability().type(),
                            stored.capability().capabilityName());
                    return;
                }
                complete(cluster.get(), stored);
            });
        }
    }

    /**
     * Does the cluster side, then turns a CREATING (or, after a restart, CREATE_FAILED) capability ACTIVE, or
     * CREATE_FAILED when that failed. A capability deleted meanwhile is left alone. For one already ACTIVE this only
     * applies the cluster side again, and a failure is logged.
     */
    private void complete(Cluster cluster, StoredCapability stored) {
        Capability capability = stored.capability();
        try {
            String failure = null;
            try {
                if (TYPE_ARGOCD.equals(capability.type()) && argoCd.hasKubernetes(cluster)) {
                    argoCd.install(cluster, namespaceOf(capability));
                }
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not bring up the {0} capability {1} on EKS cluster {2}", capability.type(),
                        capability.capabilityName(), cluster.getName());
                failure = e.getMessage();
            }
            finish(cluster, stored, failure);
        } catch (RuntimeException e) {
            LOG.errorv(e, "Could not record the outcome for the {0} capability {1} on EKS cluster {2}",
                    capability.type(), capability.capabilityName(), cluster.getName());
            try {
                finish(cluster, stored, "The capability could not be recorded: " + e.getMessage());
            } catch (RuntimeException unrecorded) {
                LOG.errorv(unrecorded, "Could not mark the capability {0} of EKS cluster {1} as failed",
                        capability.capabilityName(), cluster.getName());
            }
        }
    }

    private synchronized void finish(Cluster cluster, StoredCapability stored, String failure) {
        String key = key(cluster, stored.capability().capabilityName());
        Optional<StoredCapability> latest = AccountAwareStorageBackend.getInAccount(storage, stored.accountId(), key)
                .filter(found -> found.id().equals(stored.id())
                        && Set.of("CREATING", "CREATE_FAILED").contains(found.capability().status()));
        if (latest.isEmpty()) {
            return;
        }
        Capability c = latest.get().capability();
        Capability.Health health = failure == null ? new Capability.Health(List.of())
                : new Capability.Health(List.of(new Capability.Issue("ClusterUnreachable", failure)));
        Capability finished = new Capability(c.capabilityName(), c.arn(), c.clusterName(), c.type(), c.roleArn(),
                failure == null ? "ACTIVE" : "CREATE_FAILED", c.version(), c.configuration(), c.tags(), health,
                c.createdAt(), EpochSeconds.fromInstant(Instant.now()), c.deletePropagationPolicy());
        AccountAwareStorageBackend.putInAccount(storage, stored.accountId(), key,
                latest.get().with(finished));
    }

    private StoredCapability require(Cluster cluster, String capabilityName) {
        EksAddonService.requireActiveCluster(cluster);
        if (capabilityName == null || capabilityName.isBlank()) {
            throw new AwsException("InvalidParameterException", "capabilityName is required", 400);
        }
        return AccountAwareStorageBackend.getInAccount(storage, account(cluster), key(cluster, capabilityName))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No capability found with name: " + capabilityName, 404));
    }

    /** The capability as EKS answers it: with the URL its ArgoCD, if it is one, is reached at. */
    private Capability respond(StoredCapability stored) {
        Capability c = stored.capability();
        if (!TYPE_ARGOCD.equals(c.type()) || c.configuration() == null || c.configuration().argoCd() == null) {
            return c;
        }
        CapabilityConfiguration.ArgoCd argo = c.configuration().argoCd();
        String serverUrl = baseUrl.get() + SERVER_PATH + stored.id();
        return new Capability(c.capabilityName(), c.arn(), c.clusterName(), c.type(), c.roleArn(), c.status(),
                c.version(), new CapabilityConfiguration(new CapabilityConfiguration.ArgoCd(argo.namespace(),
                        argo.awsIdc(), argo.rbacRoleMappings(), argo.networkAccess(), serverUrl,
                        argo.endpointPrefix()), c.configuration().ack()),
                c.tags(), c.health(), c.createdAt(), c.modifiedAt(), c.deletePropagationPolicy());
    }

    private boolean hasArgoCd(Cluster cluster) {
        String p = prefix(cluster);
        return AccountAwareStorageBackend.scanInAccount(storage, account(cluster), key -> key.startsWith(p)).stream()
                .anyMatch(stored -> TYPE_ARGOCD.equals(stored.capability().type()));
    }

    private static String namespaceOf(Capability capability) {
        return capability.configuration() != null && capability.configuration().argoCd() != null
                && capability.configuration().argoCd().namespace() != null
                ? capability.configuration().argoCd().namespace() : DEFAULT_ARGOCD_NAMESPACE;
    }

    private CapabilityConfiguration createConfiguration(Cluster cluster, String type,
                                                        CapabilityConfiguration requested) {
        CapabilityConfiguration.ArgoCd argo = requested == null ? null : requested.argoCd();
        CapabilityConfiguration.Ack ack = requested == null ? null : requested.ack();
        if (argo != null && !TYPE_ARGOCD.equals(type)) {
            throw new AwsException("InvalidParameterException",
                    "argoCd configuration is only valid for an " + TYPE_ARGOCD + " capability", 400);
        }
        if (ack != null && !TYPE_ACK.equals(type)) {
            throw new AwsException("InvalidParameterException",
                    "ack configuration is only valid for an " + TYPE_ACK + " capability", 400);
        }
        if (TYPE_ACK.equals(type)) {
            // As EKS reports the setting in effect: cross-namespace references off and no service disabled by default.
            return new CapabilityConfiguration(null, mergeAck(null, ack, null));
        }
        if (!TYPE_ARGOCD.equals(type)) {
            return null;
        }
        if (argo == null || argo.awsIdc() == null || isBlank(argo.awsIdc().idcInstanceArn())) {
            throw new AwsException("InvalidParameterException",
                    "configuration.argoCd.awsIdc.idcInstanceArn is required for an " + TYPE_ARGOCD + " capability",
                    400);
        }
        String namespace = isBlank(argo.namespace()) ? DEFAULT_ARGOCD_NAMESPACE : argo.namespace();
        if (!NAMESPACE.matcher(namespace).matches()) {
            throw new AwsException("InvalidParameterException",
                    "configuration.argoCd.namespace must be a valid Kubernetes namespace name: " + namespace, 400);
        }
        if (argo.endpointPrefix() != null && (argo.endpointPrefix().length() > 50
                || !ENDPOINT_PREFIX.matcher(argo.endpointPrefix()).matches())) {
            throw new AwsException("InvalidParameterException",
                    "configuration.argoCd.endpointPrefix must match ^[a-z0-9]([a-z0-9-]*[a-z0-9])?$ and be at most "
                            + "50 characters: " + argo.endpointPrefix(), 400);
        }
        String idcInstanceArn = argo.awsIdc().idcInstanceArn();
        if (!AwsArnUtils.isArnFor(idcInstanceArn, "sso", "instance")) {
            throw new AwsException("InvalidParameterException",
                    "configuration.argoCd.awsIdc.idcInstanceArn must be an IAM Identity Center instance ARN", 400);
        }
        String idcRegion = isBlank(argo.awsIdc().idcRegion()) ? AwsArnUtils.regionOrDefault(cluster.getArn(), null)
                : argo.awsIdc().idcRegion();
        String partition = AwsArnUtils.parse(idcInstanceArn).partition();
        String managedApplication = AwsArnUtils.Arn.global(partition, "sso", account(cluster),
                "application/" + AwsArnUtils.parse(idcInstanceArn).resourceId() + "/apl-"
                        + UUID.randomUUID().toString().replace("-", "").substring(0, 16)).toString();
        List<CapabilityConfiguration.RoleMapping> mappings = argo.rbacRoleMappings() == null ? List.of()
                : argo.rbacRoleMappings();
        mappings.forEach(EksCapabilityService::validateRoleMapping);
        return new CapabilityConfiguration(new CapabilityConfiguration.ArgoCd(namespace,
                new CapabilityConfiguration.AwsIdc(idcInstanceArn, idcRegion, managedApplication),
                mappings.isEmpty() ? null : List.copyOf(mappings), argo.networkAccess(), null,
                argo.endpointPrefix()), null);
    }

    /** The ACK setting after {@code change}, what it leaves out keeping its value in {@code current}. */
    private static CapabilityConfiguration.Ack mergeAck(CapabilityConfiguration.Ack current,
                                                       CapabilityConfiguration.Ack change, List<UpdateParam> params) {
        Boolean crossNamespace = current == null ? Boolean.FALSE : current.enableCrossNamespace();
        List<String> disabled = current == null ? List.of() : current.disabledServices();
        if (change != null && change.enableCrossNamespace() != null) {
            crossNamespace = change.enableCrossNamespace();
            if (params != null) {
                params.add(new UpdateParam("EnableCrossNamespace", crossNamespace.toString()));
            }
        }
        if (change != null && change.disabledServices() != null) {
            if (change.disabledServices().size() > 200) {
                throw new AwsException("InvalidParameterException",
                        "configuration.ack.disabledServices holds at most 200 services", 400);
            }
            for (String service : change.disabledServices()) {
                if (service == null || service.length() > 63 || !ACK_SERVICE.matcher(service).matches()) {
                    throw new AwsException("InvalidParameterException",
                            "configuration.ack.disabledServices names must match ^[a-z][a-z0-9]*$: " + service, 400);
                }
            }
            disabled = List.copyOf(change.disabledServices());
            if (params != null) {
                params.add(new UpdateParam("DisabledServices", MAPPER.writeValueAsString(disabled)));
            }
        }
        return new CapabilityConfiguration.Ack(crossNamespace, disabled);
    }

    private static CapabilityConfiguration updateArgoCd(CapabilityConfiguration current,
                                                        UpdateCapabilityRequest.ArgoCd change,
                                                        List<UpdateParam> params) {
        CapabilityConfiguration.ArgoCd argo = current.argoCd();
        Map<String, List<CapabilityConfiguration.Identity>> byRole = new LinkedHashMap<>();
        if (argo.rbacRoleMappings() != null) {
            argo.rbacRoleMappings().forEach(m -> byRole.put(m.role(), new ArrayList<>(m.identities())));
        }
        if (change.rbacRoleMappings() != null) {
            List<CapabilityConfiguration.RoleMapping> add =
                    nullToEmpty(change.rbacRoleMappings().addOrUpdateRoleMappings());
            List<CapabilityConfiguration.RoleMapping> remove =
                    nullToEmpty(change.rbacRoleMappings().removeRoleMappings());
            add.forEach(EksCapabilityService::validateRoleMapping);
            remove.forEach(EksCapabilityService::validateRoleMapping);
            for (CapabilityConfiguration.RoleMapping mapping : add) {
                byRole.put(mapping.role(), new ArrayList<>(mapping.identities()));
            }
            for (CapabilityConfiguration.RoleMapping mapping : remove) {
                List<CapabilityConfiguration.Identity> kept = byRole.get(mapping.role());
                if (kept != null) {
                    kept.removeAll(mapping.identities());
                    if (kept.isEmpty()) {
                        byRole.remove(mapping.role());
                    }
                }
            }
            if (!add.isEmpty()) {
                params.add(new UpdateParam("RoleMappingsToAddOrUpdate", MAPPER.writeValueAsString(add)));
            }
            if (!remove.isEmpty()) {
                params.add(new UpdateParam("RoleMappingsToRemove", MAPPER.writeValueAsString(remove)));
            }
        }
        List<CapabilityConfiguration.RoleMapping> mappings = byRole.entrySet().stream()
                .map(e -> new CapabilityConfiguration.RoleMapping(e.getKey(), List.copyOf(e.getValue()))).toList();
        CapabilityConfiguration.NetworkAccess network = argo.networkAccess();
        if (change.networkAccess() != null) {
            network = change.networkAccess();
            params.add(new UpdateParam("NetworkAccess", MAPPER.writeValueAsString(network)));
        }
        return new CapabilityConfiguration(new CapabilityConfiguration.ArgoCd(argo.namespace(), argo.awsIdc(),
                mappings.isEmpty() ? null : mappings, network, null, argo.endpointPrefix()), current.ack());
    }

    private static <T> List<T> nullToEmpty(List<T> list) {
        return list == null ? List.of() : list;
    }

    private static void validateRoleMapping(CapabilityConfiguration.RoleMapping mapping) {
        if (mapping == null || mapping.role() == null || !ARGOCD_ROLES.contains(mapping.role())) {
            throw new AwsException("InvalidParameterException",
                    "rbacRoleMappings role must be one of " + new TreeSet<>(ARGOCD_ROLES), 400);
        }
        if (mapping.identities() == null) {
            throw new AwsException("InvalidParameterException", "rbacRoleMappings identities is required", 400);
        }
        for (CapabilityConfiguration.Identity identity : mapping.identities()) {
            if (identity == null || isBlank(identity.id()) || identity.type() == null
                    || !IDENTITY_TYPES.contains(identity.type())) {
                throw new AwsException("InvalidParameterException",
                        "rbacRoleMappings identities need an id and a type of SSO_USER or SSO_GROUP", 400);
            }
        }
    }

    private static String requireName(String name) {
        if (isBlank(name)) {
            throw new AwsException("InvalidParameterException", "capabilityName is required", 400);
        }
        if (!NAME.matcher(name.trim()).matches()) {
            throw new AwsException("InvalidParameterException",
                    "capabilityName can contain only alphanumeric characters, hyphens and underscores: " + name, 400);
        }
        return name.trim();
    }

    private static String requireType(String type) {
        if (isBlank(type)) {
            throw new AwsException("InvalidParameterException", "type is required", 400);
        }
        if (!TYPES.contains(type)) {
            throw new AwsException("InvalidParameterException",
                    "type must be one of " + new TreeSet<>(TYPES) + ": " + type, 400);
        }
        return type;
    }

    private static void validateDeletePropagationPolicy(String policy) {
        if (!RETAIN.equals(policy)) {
            throw new AwsException("InvalidParameterException",
                    "deletePropagationPolicy must be " + RETAIN + ": " + policy, 400);
        }
    }

    private void validateRoleArn(String roleArn) {
        if (isBlank(roleArn)) {
            throw new AwsException("InvalidParameterException", "roleArn is required", 400);
        }
        AwsArnUtils.Arn arn = AwsArnUtils.isArn(roleArn) ? AwsArnUtils.parse(roleArn) : null;
        if (arn == null || !arn.partition().matches(AwsArnUtils.PARTITION_REGEX)
                || !"iam".equals(arn.service()) || !arn.region().isEmpty() || !arn.accountId().matches("[0-9]{12}")
                || !arn.resource().startsWith("role/") || roleArn.endsWith("/")) {
            throw new AwsException("InvalidParameterException", "roleArn must identify an IAM role", 400);
        }
        if (iam != null) {
            String roleName = AwsArnShapes.roleName(arn)
                    .orElseThrow(() -> new AwsException("InvalidParameterException",
                            "roleArn must identify an IAM role", 400));
            iam.findRole(arn.accountId(), roleName)
                    .filter(role -> IamService.roleArnMatches(roleArn, role))
                    .orElseThrow(() -> new AwsException("InvalidParameterException",
                            "Role not found: " + roleArn, 400));
        }
    }

    private static void validateTags(Map<String, String> tags) {
        if (tags.size() > 50) {
            throw new AwsException("InvalidParameterException", "Too many tags: maximum is 50", 400);
        }
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || key.isBlank() || key.length() > 128) {
                throw new AwsException("InvalidParameterException", "Invalid tag key: " + key, 400);
            }
            if (value == null || value.length() > 256) {
                throw new AwsException("InvalidParameterException", "Invalid tag value: " + value, 400);
            }
        }
    }

    private static boolean parametersMatch(Capability existing, CreateCapabilityRequest request, String type,
                                           CapabilityConfiguration configuration, Map<String, String> tags) {
        CapabilityConfiguration.ArgoCd stored = existing.configuration() == null ? null
                : existing.configuration().argoCd();
        CapabilityConfiguration.ArgoCd given = configuration == null ? null : configuration.argoCd();
        boolean sameConfiguration = stored == null ? given == null : given != null
                && Objects.equals(stored.namespace(), given.namespace())
                && Objects.equals(stored.awsIdc().idcInstanceArn(), given.awsIdc().idcInstanceArn())
                && Objects.equals(stored.rbacRoleMappings(), given.rbacRoleMappings())
                && Objects.equals(stored.networkAccess(), given.networkAccess());
        return existing.type().equals(type) && existing.roleArn().equals(request.roleArn())
                && existing.deletePropagationPolicy().equals(request.deletePropagationPolicy())
                && Objects.equals(existing.tags(), tags) && sameConfiguration;
    }

    private static String prefix(Cluster cluster) {
        return cluster.getArn() + "/" + Objects.toString(cluster.getCreatedAt()) + "/";
    }

    private static String key(Cluster cluster, String capabilityName) {
        return prefix(cluster) + capabilityName.trim().toLowerCase(Locale.ROOT);
    }

    private static String account(Cluster cluster) {
        return AwsArnUtils.parse(cluster.getArn()).accountId();
    }

    private static String arn(Cluster cluster, String type, String name, String id) {
        AwsArnUtils.Arn clusterArn = AwsArnUtils.parse(cluster.getArn());
        return new AwsArnUtils.Arn(clusterArn.partition(), "eks", clusterArn.region(), clusterArn.accountId(),
                "capability/" + cluster.getName() + "/" + type.toLowerCase(Locale.ROOT) + "/" + name + "/" + id)
                .toString();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
