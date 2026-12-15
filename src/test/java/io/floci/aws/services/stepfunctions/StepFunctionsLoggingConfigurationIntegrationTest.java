package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * The AWS SDKs do not send a false boolean, so a state machine whose logging leaves execution data out sends no
 * includeExecutionData; DescribeStateMachine reports it as false all the same.
 */
@QuarkusTest
class StepFunctionsLoggingConfigurationIntegrationTest {

    private static final String CT = "application/x-amz-json-1.0";
    private static final String DEF = "{\\\"StartAt\\\":\\\"D\\\",\\\"States\\\":{\\\"D\\\":{\\\"Type\\\":\\\"Pass\\\",\\\"End\\\":true}}}";
    private static final String DESTINATION = "{\"cloudWatchLogsLogGroup\":{\"logGroupArn\":"
            + "\"arn:aws:logs:us-east-1:000000000000:log-group:g:*\"}}";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void setup() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static Response call(String target, String body) {
        return given().header("X-Amz-Target", "AWSStepFunctions." + target).contentType(CT).body(body).when().post("/");
    }

    private static String create(String name, String logging) {
        return call("CreateStateMachine", "{\"name\":\"" + name + "\",\"definition\":\"" + DEF
                + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/r1\",\"loggingConfiguration\":" + logging + "}")
                .then().statusCode(200).extract().jsonPath().getString("stateMachineArn");
    }

    @Test
    void includeExecutionDataLeftOutIsReportedAsFalse() {
        String arn = create("logging-default-" + System.nanoTime(),
                "{\"level\":\"ERROR\",\"destinations\":[" + DESTINATION + "]}");

        call("DescribeStateMachine", "{\"stateMachineArn\":\"" + arn + "\"}").then().statusCode(200)
                .body("loggingConfiguration.level", equalTo("ERROR"))
                .body("loggingConfiguration.includeExecutionData", equalTo(false));
    }

    @Test
    void includeExecutionDataGivenIsKept() {
        String arn = create("logging-on-" + System.nanoTime(),
                "{\"level\":\"ALL\",\"includeExecutionData\":true,\"destinations\":[" + DESTINATION + "]}");

        call("DescribeStateMachine", "{\"stateMachineArn\":\"" + arn + "\"}").then().statusCode(200)
                .body("loggingConfiguration.includeExecutionData", equalTo(true));
    }
}
