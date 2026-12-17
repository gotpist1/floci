package io.floci.aws.services.eks;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EksArgoCdWebhookTest {

    private static final byte[] BODY = "{\"ref\":\"refs/heads/main\",\"commits\":[]}".getBytes(StandardCharsets.UTF_8);

    @Test
    void aCorrectlySignedPushIsAccepted() {
        EksArgoCdWebhook.Outcome outcome = EksArgoCdWebhook.handle("push", sign("s3cret", BODY), BODY,
                () -> Optional.of("s3cret"));

        assertEquals(200, outcome.status());
        assertEquals("", outcome.body());
    }

    @Test
    void anUnsignedDeliveryIsRefusedOnceASecretIsConfigured() {
        EksArgoCdWebhook.Outcome outcome = EksArgoCdWebhook.handle("push", null, BODY, () -> Optional.of("s3cret"));

        assertEquals(400, outcome.status());
        assertTrue(outcome.body().contains("missing X-Hub-Signature-256 Header"));
    }

    @Test
    void aWronglySignedDeliveryIsRefusedWithArgoCdsMessage() {
        EksArgoCdWebhook.Outcome outcome = EksArgoCdWebhook.handle("push", sign("other", BODY), BODY,
                () -> Optional.of("s3cret"));

        assertEquals(400, outcome.status());
        assertEquals("Webhook processing failed: HMAC verification failed\n", outcome.body());
    }

    @Test
    void aSignatureOfAnotherBodyOrWithoutItsPrefixIsRefused() {
        byte[] tampered = "{\"ref\":\"refs/heads/evil\"}".getBytes(StandardCharsets.UTF_8);

        assertEquals(400, EksArgoCdWebhook.handle("push", sign("s3cret", BODY), tampered,
                () -> Optional.of("s3cret")).status());
        assertEquals(400, EksArgoCdWebhook.handle("push", sign("s3cret", BODY).substring("sha256=".length()), BODY,
                () -> Optional.of("s3cret")).status());
        assertEquals(400, EksArgoCdWebhook.handle("push", "sha1=" + "0".repeat(40), BODY,
                () -> Optional.of("s3cret")).status());
        assertEquals(400, EksArgoCdWebhook.handle("push", "sha256=", BODY, () -> Optional.of("s3cret")).status());
    }

    @Test
    void anUnsignedDeliveryIsAcceptedWhileNoSecretIsConfigured() {
        assertEquals(200, EksArgoCdWebhook.handle("push", null, BODY, Optional::empty).status());
        assertEquals(200, EksArgoCdWebhook.handle("push", "sha256=wrong", BODY, Optional::empty).status());
    }

    @Test
    void pingAndPullRequestEventsAreParsedLikePush() {
        for (String event : new String[]{"ping", "pull_request"}) {
            assertEquals(200, EksArgoCdWebhook.handle(event, sign("s3cret", BODY), BODY,
                    () -> Optional.of("s3cret")).status(), event);
        }
    }

    @Test
    void anyOtherEventIsRefusedWithoutReadingTheSecret() {
        AtomicInteger reads = new AtomicInteger();

        EksArgoCdWebhook.Outcome outcome = EksArgoCdWebhook.handle("issues", sign("s3cret", BODY), BODY, () -> {
            reads.incrementAndGet();
            return Optional.of("s3cret");
        });

        assertEquals(400, outcome.status());
        assertTrue(outcome.body().contains("event not defined to be parsed"));
        assertEquals(0, reads.get());
    }

    @Test
    void aMissingEventHeaderIsRefused() {
        EksArgoCdWebhook.Outcome outcome = EksArgoCdWebhook.handle(null, sign("s3cret", BODY), BODY,
                () -> Optional.of("s3cret"));

        assertEquals(400, outcome.status());
        assertTrue(outcome.body().contains("missing X-GitHub-Event Header"));
    }

    @Test
    void aSignedBodyThatIsNotJsonIsRefusedAsAnUnparsablePayload() {
        byte[] notJson = "not json".getBytes(StandardCharsets.UTF_8);

        EksArgoCdWebhook.Outcome outcome = EksArgoCdWebhook.handle("push", sign("s3cret", notJson), notJson,
                () -> Optional.of("s3cret"));

        assertEquals(400, outcome.status());
        assertTrue(outcome.body().contains("error parsing payload"));
    }

    @Test
    void signatureMatchesComparesTheWholeHexDigest() {
        String good = sign("s3cret", BODY);

        assertTrue(EksArgoCdWebhook.signatureMatches("s3cret", BODY, good));
        assertFalse(EksArgoCdWebhook.signatureMatches("s3cret", BODY, good.substring(0, good.length() - 1)));
        assertFalse(EksArgoCdWebhook.signatureMatches("s3cret", BODY, good + "0"));
        assertFalse(EksArgoCdWebhook.signatureMatches("s3cret", BODY, good.toUpperCase()));
    }

    @Test
    void theEventHeaderCanBeCheckedBeforeTheBodyIsRead() {
        assertEquals(Optional.empty(), EksArgoCdWebhook.checkEvent("push"));
        assertEquals(400, EksArgoCdWebhook.checkEvent("issues").orElseThrow().status());
        assertEquals(400, EksArgoCdWebhook.checkEvent(null).orElseThrow().status());
        assertEquals(400, EksArgoCdWebhook.checkEvent("").orElseThrow().status());
    }

    static String sign(String secret, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
