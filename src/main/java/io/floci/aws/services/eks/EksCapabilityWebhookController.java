package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.services.eks.model.Cluster;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

/**
 * The managed ArgoCD's GitHub webhook of an EKS ArgoCD capability, at {@code <serverUrl>/api/webhook}, checked as
 * {@link EksArgoCdWebhook} describes against the secret the cluster holds. Nothing is refreshed or synced.
 *
 * <p>This is Floci plumbing under the {@code _floci/...} namespace, not an AWS API.
 */
@ApplicationScoped
@Path("_floci/eks/capabilities/{capabilityId}")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class EksCapabilityWebhookController {

    private static final Logger LOG = Logger.getLogger(EksCapabilityWebhookController.class);

    /** GitHub refuses to deliver a payload over 25 MB, so a larger body is not one. */
    static final int MAX_BODY_BYTES = 25 * 1024 * 1024;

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
    @Consumes(MediaType.WILDCARD)
    @Produces(MediaType.TEXT_PLAIN)
    public Response webhook(@PathParam("capabilityId") String capabilityId,
                            @HeaderParam("X-GitHub-Event") String event,
                            @HeaderParam("X-Hub-Signature-256") String signature,
                            InputStream body) throws IOException {
        EksCapabilityService.WebhookTarget target = capabilities.webhookTarget(capabilityId)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No ArgoCD capability: " + capabilityId, 404));
        Cluster cluster = eksService.findAuthenticationCluster(target.accountId(), target.region(),
                target.clusterName()).filter(found -> capabilities.heldBy(found, capabilityId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No cluster: " + target.clusterName(), 404));
        Optional<EksArgoCdWebhook.Outcome> early = EksArgoCdWebhook.checkEvent(event);
        if (early.isPresent()) {
            return answer(early.get());
        }
        byte[] payload = body.readNBytes(MAX_BODY_BYTES + 1);
        if (payload.length > MAX_BODY_BYTES) {
            return Response.status(413).type(MediaType.TEXT_PLAIN)
                    .entity("Webhook processing failed: payload too large\n").build();
        }
        try {
            return answer(EksArgoCdWebhook.handle(event, signature, payload,
                    () -> argoCd.hasKubernetes(cluster) ? argoCd.webhookSecret(cluster, target.namespace())
                            : Optional.empty()));
        } catch (IllegalStateException e) {
            // The secret could not be read or holds no usable value: neither accept nor refuse on a guess.
            LOG.warnv("ArgoCD webhook of capability {0} could not use the cluster's secret: {1}", capabilityId,
                    e.getMessage());
            return Response.status(503).type(MediaType.TEXT_PLAIN)
                    .entity("Webhook processing failed: the webhook secret is unavailable\n").build();
        }
    }

    private static Response answer(EksArgoCdWebhook.Outcome outcome) {
        return Response.status(outcome.status()).type(MediaType.TEXT_PLAIN).entity(outcome.body()).build();
    }
}
