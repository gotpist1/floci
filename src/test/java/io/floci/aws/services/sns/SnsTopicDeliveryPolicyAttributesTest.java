package io.floci.aws.services.sns;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sqs.SqsServiceFactory;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * A topic without a delivery policy has no DeliveryPolicy attribute (a client that sends an empty one means the
 * same) and an EffectiveDeliveryPolicy of AWS's defaults; with one, the effective policy is the defaults with the
 * topic's own laid over them.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SnsTopicDeliveryPolicyAttributesTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private SnsService snsService;

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        snsService = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(), regionResolver,
                SqsServiceFactory.createInMemory("http://localhost:4566", regionResolver), null);
    }

    private Map<String, String> attributesOf(Map<String, String> created) {
        String arn = snsService.createTopic("t" + System.nanoTime(), new HashMap<>(created), null, REGION).getTopicArn();
        return snsService.getTopicAttributes(arn, REGION);
    }

    private static JsonNode retry(String effective) {
        return JacksonConfig.jsonMapper().readTree(effective).path("http").path("defaultHealthyRetryPolicy");
    }

    @Test
    void aTopicWithoutAPolicyHasNoDeliveryPolicyAndTheDefaultsAsEffective() {
        Map<String, String> attributes = attributesOf(Map.of());

        assertFalse(attributes.containsKey("DeliveryPolicy"));
        assertEquals(3, retry(attributes.get("EffectiveDeliveryPolicy")).path("numRetries").asInt());
    }

    @Test
    void anEmptyPolicyMeansNone() {
        Map<String, String> attributes = attributesOf(Map.of("DeliveryPolicy", "", "EffectiveDeliveryPolicy", ""));

        assertFalse(attributes.containsKey("DeliveryPolicy"));
        assertEquals(20, retry(attributes.get("EffectiveDeliveryPolicy")).path("minDelayTarget").asInt());
    }

    @Test
    void theEffectivePolicyHasTheTopicsOwnPolicyOverTheDefaults() {
        String own = "{\"http\":{\"defaultHealthyRetryPolicy\":{\"numRetries\":7,\"minDelayTarget\":5}}}";

        Map<String, String> attributes = attributesOf(Map.of("DeliveryPolicy", own));

        assertEquals(own, attributes.get("DeliveryPolicy"));
        JsonNode effective = retry(attributes.get("EffectiveDeliveryPolicy"));
        assertEquals(7, effective.path("numRetries").asInt());
        assertEquals(5, effective.path("minDelayTarget").asInt());
        assertEquals(20, effective.path("maxDelayTarget").asInt());
    }
}
