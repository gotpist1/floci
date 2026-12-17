package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.eks.model.Cluster;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.Optional;

/**
 * The managed ArgoCD's GitHub webhook of an EKS ArgoCD capability, at {@code <serverUrl>/api/webhook}, where
 * {@code serverUrl} is the capability's {@code configuration.argoCd.serverUrl}.
 *
 * <p>The delivery is checked as ArgoCD checks it ({@link EksArgoCdWebhook}), against the shared secret the cluster
 * holds, which is read afresh as it is synced into the cluster after the capability exists. Nothing is refreshed
 * or synced. Hosted under {@code _floci/eks/...} rather than a host of its own, which Floci's embedded DNS could not
 * resolve for a client outside the cluster.
 *
 * <p>This is Floci plumbing under the {@code _floci/...} namespace, not an AWS API.
 */
@ApplicationScoped
@Path("_floci/eks/capabilities/{capabilityId}")
public class EksCapabilityWebhookController {

    private static final Logger LOG = Logger.getLogger(EksCapabilityWebhookController.class);

    private final EksCapabilityService capabilities;
    private final EksService eksService;
    private final EksArgoCdEmulation argoCd;

    @Inject
    public EksCapabilityWebhookController(EksCapabilityService capabilities, EksService eksService,
                                          EksArgoCdEmulation argoCd) {
        this.capabilities = capabilities;
        this.eksService = eksService;
        this.argoCd = argoCd;
    }

    @POST
    @Path("api/webhook")
    @Produces(MediaType.TEXT_PLAIN)
    public Response webhook(@PathParam("capabilityId") String capabilityId,
                            @HeaderParam("X-GitHub-Event") String event,
                            @HeaderParam("X-Hub-Signature-256") String signature,
                            byte[] body) {
        EksCapabilityService.WebhookTarget target = capabilities.webhookTarget(capabilityId)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No ArgoCD capability: " + capabilityId, 404));
        Cluster cluster = eksService.findAuthenticationCluster(target.accountId(), target.region(),
                target.clusterName()).orElseThrow(() -> new AwsException("ResourceNotFoundException",
                "No cluster: " + target.clusterName(), 404));
        try {
            EksArgoCdWebhook.Outcome outcome = EksArgoCdWebhook.handle(event, signature,
                    body == null ? new byte[0] : body,
                    () -> argoCd.hasKubernetes(cluster) ? argoCd.webhookSecret(cluster, target.namespace())
                            : Optional.empty());
            return Response.status(outcome.status()).entity(outcome.body()).build();
        } catch (IllegalStateException e) {
            // The secret could not be read, which says nothing about it: neither accept nor refuse the delivery.
            LOG.warnv("ArgoCD webhook of capability {0} could not read the cluster's secret: {1}", capabilityId,
                    e.getMessage());
            return Response.status(503).entity("Webhook processing failed: the cluster is unreachable\n").build();
        }
    }
}
