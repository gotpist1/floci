package io.floci.aws.services.sns;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sqs.SqsServiceFactory;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A message published to a FIFO topic is answered with a sequence number that grows; a standard topic has none. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SnsFifoSequenceNumberTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private SnsService snsService;
    private String fifoArn;
    private String standardArn;

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        snsService = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(), regionResolver,
                SqsServiceFactory.createInMemory("http://localhost:4566", regionResolver), null);
        fifoArn = snsService.createTopic("seq.fifo", Map.of("FifoTopic", "true", "ContentBasedDeduplication", "true"),
                null, REGION).getTopicArn();
        standardArn = snsService.createTopic("seq", Map.of(), null, REGION).getTopicArn();
    }

    private SnsService.PublishResult publish(String arn, String message, String group, String deduplication) {
        return snsService.publishWithSequenceNumber(arn, null, null, message, null, null, null, group, deduplication, REGION);
    }

    @Test
    void aFifoPublishIsAnsweredWithASequenceNumberThatGrows() {
        SnsService.PublishResult first = publish(fifoArn, "one", "g", null);
        SnsService.PublishResult second = publish(fifoArn, "two", "g", "explicit");

        assertNotNull(first.sequenceNumber());
        assertNotNull(second.sequenceNumber());
        assertTrue(second.sequenceNumber().compareTo(first.sequenceNumber()) > 0);
        assertTrue(first.sequenceNumber().matches("\\d+"));
    }

    @Test
    void aStandardPublishHasNoSequenceNumber() {
        assertNull(publish(standardArn, "one", null, null).sequenceNumber());
    }
}
