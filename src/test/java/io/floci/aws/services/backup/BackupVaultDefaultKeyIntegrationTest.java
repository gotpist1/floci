package io.floci.aws.services.backup;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/**
 * A vault created without a key is encrypted with the account's AWS managed Backup key, which
 * DescribeBackupVault reports as its EncryptionKeyArn; a key given at creation is reported as it was given.
 */
@QuarkusTest
class BackupVaultDefaultKeyIntegrationTest {

    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/backup/aws4_request";

    private static String defaultBackupKeyArn() {
        return given()
                .header("X-Amz-Target", "TrentService.DescribeKey")
                .contentType("application/x-amz-json-1.1")
                .body("{\"KeyId\": \"alias/aws/backup\"}".getBytes(StandardCharsets.UTF_8))
                .when().post("/").then().statusCode(200).extract().path("KeyMetadata.Arn");
    }

    private static void createVault(String name, String body) {
        given().header("Authorization", AUTH).contentType("application/json").body(body)
                .when().put("/backup-vaults/" + name).then().statusCode(200);
    }

    @Test
    void aVaultWithoutAKeyReportsTheDefaultBackupKey() {
        createVault("default-key-vault", "{}");

        given().header("Authorization", AUTH)
                .when().get("/backup-vaults/default-key-vault")
                .then().statusCode(200)
                .body("EncryptionKeyArn", equalTo(defaultBackupKeyArn()));
    }

    @Test
    void aVaultWithAKeyReportsItAsGiven() {
        String key = "arn:aws:kms:us-east-1:000000000000:key/11111111-2222-3333-4444-555555555555";
        createVault("own-key-vault", "{\"EncryptionKeyArn\":\"" + key + "\"}");

        given().header("Authorization", AUTH)
                .when().get("/backup-vaults/own-key-vault")
                .then().statusCode(200)
                .body("EncryptionKeyArn", equalTo(key))
                .body("EncryptionKeyArn", not(nullValue()));
    }
}
