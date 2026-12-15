package io.floci.aws.services.ecs;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * The AWS SDKs do not send a false boolean, so a cluster created with {@code cloudWatchEncryptionEnabled} off sends
 * no such member; DescribeClusters reports it as false all the same.
 */
@QuarkusTest
class EcsClusterExecuteCommandConfigurationIntegrationTest {

    private static final String TARGET_PREFIX = "AmazonEC2ContainerServiceV20141113.";
    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String LOG_CONFIGURATION = "clusters[0].configuration.executeCommandConfiguration.logConfiguration.";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static RequestSpecification ecs(String action) {
        return given().contentType(CONTENT_TYPE).header("X-Amz-Target", TARGET_PREFIX + action);
    }

    @Test
    void cloudWatchEncryptionLeftOutIsReportedAsFalse() {
        String cluster = "exec-config-" + Long.toString(System.nanoTime(), 36);
        ecs("CreateCluster").body("""
                {"clusterName": "%s", "configuration": {"executeCommandConfiguration": {"logging": "OVERRIDE",
                 "logConfiguration": {"cloudWatchLogGroupName": "group"}}}}
                """.formatted(cluster)).when().post("/").then().statusCode(200);

        ecs("DescribeClusters").body("{\"clusters\": [\"%s\"], \"include\": [\"CONFIGURATIONS\"]}".formatted(cluster))
                .when().post("/").then().statusCode(200)
                .body(LOG_CONFIGURATION + "cloudWatchLogGroupName", equalTo("group"))
                .body(LOG_CONFIGURATION + "cloudWatchEncryptionEnabled", equalTo(false));
    }

    @Test
    void cloudWatchEncryptionGivenIsKept() {
        String cluster = "exec-config-on-" + Long.toString(System.nanoTime(), 36);
        ecs("CreateCluster").body("""
                {"clusterName": "%s", "configuration": {"executeCommandConfiguration":
                 {"logConfiguration": {"cloudWatchEncryptionEnabled": true}}}}
                """.formatted(cluster)).when().post("/").then().statusCode(200);

        ecs("DescribeClusters").body("{\"clusters\": [\"%s\"], \"include\": [\"CONFIGURATIONS\"]}".formatted(cluster))
                .when().post("/").then().statusCode(200)
                .body(LOG_CONFIGURATION + "cloudWatchEncryptionEnabled", equalTo(true));
    }
}
