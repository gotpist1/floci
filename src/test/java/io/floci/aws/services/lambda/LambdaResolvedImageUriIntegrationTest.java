package io.floci.aws.services.lambda;

import io.floci.aws.services.ecr.EcrService;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** GetFunction reports the image a function was created with, and the digest its tag had then. */
@QuarkusTest
class LambdaResolvedImageUriIntegrationTest {

    private static final String BASE_PATH = "/2015-03-31";
    private static final String NAME = "resolved-image-uri";
    private static final String REPOSITORY = "000000000000.dkr.ecr.us-east-1.amazonaws.com/lambda_test";
    private static final String DIGEST = "sha256:" + "c".repeat(64);

    @InjectMock
    EcrService ecr;

    @AfterEach
    void deleteFunction() {
        given().when().delete(BASE_PATH + "/functions/" + NAME);
    }

    @Test
    void getFunctionReportsTheTagAsAskedAndTheImageAtItsDigest() {
        when(ecr.imageDigestIfRegistryRunning(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.of(DIGEST));
        create(REPOSITORY + ":5.3.3");

        given().when().get(BASE_PATH + "/functions/" + NAME)
                .then().statusCode(200)
                .body("Code.RepositoryType", equalTo("ECR"))
                .body("Code.ImageUri", equalTo(REPOSITORY + ":5.3.3"))
                .body("Code.ResolvedImageUri", equalTo(REPOSITORY + "@" + DIGEST));
    }

    @Test
    void anImageEcrDoesNotHoldIsReportedAsAsked() {
        when(ecr.imageDigestIfRegistryRunning(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.empty());
        create(REPOSITORY + ":5.3.3");

        given().when().get(BASE_PATH + "/functions/" + NAME)
                .then().statusCode(200)
                .body("Code.ResolvedImageUri", equalTo(REPOSITORY + ":5.3.3"));
    }

    private void create(String imageUri) {
        given().contentType("application/json").body("""
                {"FunctionName": "%s", "PackageType": "Image",
                 "Role": "arn:aws:iam::000000000000:role/lambda-role",
                 "Code": {"ImageUri": "%s"}}
                """.formatted(NAME, imageUri))
                .when().post(BASE_PATH + "/functions")
                .then().statusCode(201);
    }
}
