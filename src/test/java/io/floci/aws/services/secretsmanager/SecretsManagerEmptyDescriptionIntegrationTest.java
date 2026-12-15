package io.floci.aws.services.secretsmanager;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** CreateSecret with an empty description makes a secret without one: DescribeSecret omits it instead of reporting "". */
@QuarkusTest
class SecretsManagerEmptyDescriptionIntegrationTest {

    private static final String ACCOUNT = "725018802025";

    private SecretsManagerClient client;
    private String name;

    @BeforeEach
    void createClient() {
        client = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT, Region.US_EAST_1);
        name = "empty-description-" + UUID.randomUUID();
    }

    @AfterEach
    void deleteSecretAndCloseClient() {
        try {
            client.deleteSecret(request -> request.secretId(name).forceDeleteWithoutRecovery(true));
        } finally {
            client.close();
        }
    }

    @Test
    void aSecretCreatedWithAnEmptyDescriptionHasNone() {
        client.createSecret(request -> request.name(name).secretString("v").description(""));

        assertNull(client.describeSecret(request -> request.secretId(name)).description());
    }

    @Test
    void aGivenDescriptionIsKept() {
        client.createSecret(request -> request.name(name).secretString("v").description("hello"));

        assertEquals("hello", client.describeSecret(request -> request.secretId(name)).description());
    }
}
