package io.floci.aws.services.eks;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * What the managed ArgoCD's {@code /api/webhook} answers a GitHub delivery, as ArgoCD's webhook handler does with the
 * go-playground GitHub parser: the event header is read first, then, once a shared secret is configured, the
 * {@code X-Hub-Signature-256} HMAC of the raw body, then the payload. Every refusal is a 400 reading
 * {@code Webhook processing failed: <reason>}; an accepted delivery is an empty 200. Nothing is refreshed: the
 * delivery is checked and dropped, as no Application is synced.
 */
final class EksArgoCdWebhook {

    /** The events ArgoCD's GitHub handler parses; any other event is refused. */
    static final Set<String> EVENTS = Set.of("push", "ping", "pull_request");

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String PREFIX = "sha256=";

    /** The status and plain-text body of the answer. */
    record Outcome(int status, String body) {

        static Outcome accepted() {
            return new Outcome(200, "");
        }

        static Outcome refused(String reason) {
            return new Outcome(400, "Webhook processing failed: " + reason + "\n");
        }
    }

    private EksArgoCdWebhook() {
    }

    /**
     * @param event     the {@code X-GitHub-Event} header, or null
     * @param signature the {@code X-Hub-Signature-256} header, or null
     * @param body      the raw request body
     * @param secret    reads the shared secret the cluster holds, only once the event is one ArgoCD parses; empty
     *                  while there is none, which accepts an unsigned delivery
     */
    static Outcome handle(String event, String signature, byte[] body, Supplier<Optional<String>> secret) {
        Optional<Outcome> refused = checkEvent(event);
        if (refused.isPresent()) {
            return refused.get();
        }
        Optional<String> shared = secret.get();
        if (shared.isPresent()) {
            if (signature == null || signature.isEmpty()) {
                return Outcome.refused("missing X-Hub-Signature-256 Header");
            }
            if (!signatureMatches(shared.get(), body, signature)) {
                return Outcome.refused("HMAC verification failed");
            }
        }
        try {
            MAPPER.readTree(body);
        } catch (RuntimeException e) {
            return Outcome.refused("error parsing payload");
        }
        return Outcome.accepted();
    }

    /** The refusal of an event header ArgoCD would not parse, so a caller can refuse before it reads the body. */
    static Optional<Outcome> checkEvent(String event) {
        if (event == null || event.isEmpty()) {
            return Optional.of(Outcome.refused("missing X-GitHub-Event Header"));
        }
        return EVENTS.contains(event) ? Optional.empty()
                : Optional.of(Outcome.refused("event not defined to be parsed"));
    }

    /** Whether {@code header} is {@code sha256=<hex>} of the HMAC-SHA256 of {@code body} under {@code secret}. */
    static boolean signatureMatches(String secret, byte[] body, String header) {
        if (!header.startsWith(PREFIX)) {
            return false;
        }
        byte[] expected = hmacHex(secret, body).getBytes(StandardCharsets.US_ASCII);
        byte[] given = header.substring(PREFIX.length()).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, given);
    }

    private static String hmacHex(String secret, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }
}
