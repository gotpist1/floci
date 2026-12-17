package io.floci.aws.services.eks;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The EKS Capabilities API over HTTP, with an ARGOCD capability as {@code aws_eks_capability} drives it: create,
 * poll DescribeCapability until ACTIVE, update and wait for the update, read the {@code serverUrl}, post to its
 * {@code /api/webhook}, and delete until the capability is not found. The cluster is in mock mode, with no
 * Kubernetes to hold a webhook secret, so a delivery is checked as ArgoCD checks one it has no secret for.
 */
@QuarkusTest
class EksCapabilityIntegrationTest {

    private static final String ACCOUNT = "112233445566";
    private static final String IDC_ARN = "arn:aws:sso:::instance/ssoins-1234567890abcdef";

    @Test
    void anArgoCdCapabilityGoesThroughItsWholeLifecycle() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String cluster = "cap-" + suffix;
        String role = "capability-role-" + suffix;
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/" + role;
        createRole(role);
        createCluster(cluster, roleArn);
        String base = "/clusters/" + cluster + "/capabilities";
        try {
            String arn = eks().body(Map.of(
                            "capabilityName", "argocd", "type", "ARGOCD", "roleArn", roleArn,
                            "deletePropagationPolicy", "RETAIN", "tags", Map.of("team", "platform"),
                            "configuration", Map.of("argoCd", Map.of(
                                    "awsIdc", Map.of("idcInstanceArn", IDC_ARN, "idcRegion", "us-east-1"),
                                    "rbacRoleMappings", List.of(Map.of("role", "ADMIN", "identities",
                                            List.of(Map.of("id", "group-1", "type", "SSO_GROUP"))))))))
                    .post(base).then().statusCode(200)
                    .body("capability.status", equalTo("CREATING"))
                    .body("capability.type", equalTo("ARGOCD"))
                    .body("capability.deletePropagationPolicy", equalTo("RETAIN"))
                    .body("capability.arn", matchesPattern(
                            "arn:aws:eks:us-east-1:" + ACCOUNT + ":capability/" + cluster + "/argocd/argocd/[0-9a-f-]{36}"))
                    .extract().path("capability.arn");

            String serverUrl = awaitActive(base + "/argocd");
            eks().get(base + "/argocd").then().statusCode(200)
                    .body("capability.roleArn", equalTo(roleArn))
                    .body("capability.version", notNullValue())
                    .body("capability.health.issues", hasSize(0))
                    .body("capability.tags.team", equalTo("platform"))
                    .body("capability.configuration.argoCd.namespace", equalTo("argocd"))
                    .body("capability.configuration.argoCd.awsIdc.idcInstanceArn", equalTo(IDC_ARN))
                    .body("capability.configuration.argoCd.awsIdc.idcRegion", equalTo("us-east-1"))
                    .body("capability.configuration.argoCd.awsIdc.idcManagedApplicationArn", containsString(":sso::"))
                    .body("capability.configuration.argoCd.rbacRoleMappings[0].role", equalTo("ADMIN"))
                    .body("capability.configuration.argoCd.rbacRoleMappings[0].identities[0].id", equalTo("group-1"));

            // EKS makes the access entry of the capability's role, which the module then associates a policy with.
            eks().get("/clusters/" + cluster + "/access-entries/" + URLEncoder.encode(roleArn, StandardCharsets.UTF_8))
                    .then().statusCode(200).body("accessEntry.type", equalTo("STANDARD"));

            eks().get(base).then().statusCode(200)
                    .body("capabilities", hasSize(1))
                    .body("capabilities[0].capabilityName", equalTo("argocd"))
                    .body("capabilities[0].status", equalTo("ACTIVE"))
                    .body("capabilities[0].arn", equalTo(arn));

            eks().body(Map.of("capabilityName", "argocd", "type", "ARGOCD", "roleArn", roleArn,
                            "deletePropagationPolicy", "RETAIN",
                            "configuration", Map.of("argoCd", Map.of("awsIdc", Map.of("idcInstanceArn", IDC_ARN)))))
                    .post(base).then().statusCode(409).body("__type", equalTo("ResourceInUseException"));

            String updateId = eks().body(Map.of("configuration", Map.of("argoCd", Map.of("rbacRoleMappings",
                            Map.of("addOrUpdateRoleMappings", List.of(Map.of("role", "VIEWER", "identities",
                                    List.of(Map.of("id", "user-1", "type", "SSO_USER")))))))))
                    .post(base + "/argocd").then().statusCode(200)
                    .body("update.type", equalTo("CapabilityUpdate"))
                    .body("update.status", equalTo("Successful"))
                    .extract().path("update.id");
            eks().queryParam("capabilityName", "argocd").get("/clusters/" + cluster + "/updates/" + updateId)
                    .then().statusCode(200).body("update.id", equalTo(updateId));
            eks().queryParam("capabilityName", "argocd").get("/clusters/" + cluster + "/updates")
                    .then().statusCode(200).body("updateIds", equalTo(List.of(updateId)));
            eks().get(base + "/argocd").then().statusCode(200)
                    .body("capability.status", equalTo("ACTIVE"))
                    .body("capability.configuration.argoCd.rbacRoleMappings", hasSize(2));

            eks().get(tagsPath(arn)).then().statusCode(200).body("tags.team", equalTo("platform"));
            eks().body(Map.of("tags", Map.of("env", "test"))).post(tagsPath(arn)).then().statusCode(200);
            eks().queryParam("tagKeys", "team").delete(tagsPath(arn)).then().statusCode(200);
            eks().get(tagsPath(arn)).then().statusCode(200).body("tags.env", equalTo("test"))
                    .body("tags.team", equalTo(null));

            assertWebhook(serverUrl);

            eks().delete(base + "/argocd").then().statusCode(200)
                    .body("capability.status", equalTo("DELETING"))
                    .body("capability.arn", equalTo(arn));
            eks().get(base + "/argocd").then().statusCode(404)
                    .body("__type", equalTo("ResourceNotFoundException"));
            eks().get("/clusters/" + cluster + "/access-entries/" + URLEncoder.encode(roleArn, StandardCharsets.UTF_8))
                    .then().statusCode(404);
            eks().get(base).then().statusCode(200).body("capabilities", hasSize(0));
            assertThat(serverUrl, matchesPattern("http://localhost:4566/_floci/eks/capabilities/[0-9a-f-]{36}"));
            given().header("Content-Type", "application/json").header("X-GitHub-Event", "push").body("{}")
                    .post(webhookUrl(serverUrl)).then().statusCode(404);
        } finally {
            eks().delete(base + "/argocd");
            eks().delete("/clusters/" + cluster).then().statusCode(200);
            given().header("Authorization", auth("iam")).contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DeleteRole").formParam("RoleName", role).post("/");
        }
    }

    @Test
    void ackConfigurationAndArgoCdEndpointPrefixRoundTrip() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String cluster = "capack-" + suffix;
        String role = "capability-role-" + suffix;
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/" + role;
        createRole(role);
        createCluster(cluster, roleArn);
        String base = "/clusters/" + cluster + "/capabilities";
        try {
            eks().body(Map.of("capabilityName", "ack", "type", "ACK", "roleArn", roleArn,
                            "deletePropagationPolicy", "RETAIN",
                            "configuration", Map.of("ack", Map.of("enableCrossNamespace", true,
                                    "disabledServices", List.of("s3")))))
                    .post(base).then().statusCode(200);
            awaitActive(base + "/ack");
            eks().body(Map.of("configuration", Map.of("ack", Map.of("disabledServices", List.of("ec2", "iam")))))
                    .post(base + "/ack").then().statusCode(200).body("update.status", equalTo("Successful"));
            eks().get(base + "/ack").then().statusCode(200)
                    .body("capability.configuration.ack.enableCrossNamespace", equalTo(true))
                    .body("capability.configuration.ack.disabledServices", equalTo(List.of("ec2", "iam")))
                    .body("capability.configuration.argoCd", equalTo(null));

            eks().body(Map.of("capabilityName", "argocd", "type", "ARGOCD", "roleArn", roleArn,
                            "deletePropagationPolicy", "RETAIN",
                            "configuration", Map.of("argoCd", Map.of("endpointPrefix", "team-a",
                                    "awsIdc", Map.of("idcInstanceArn", IDC_ARN)))))
                    .post(base).then().statusCode(200);
            awaitActive(base + "/argocd");
            eks().get(base + "/argocd").then().statusCode(200)
                    .body("capability.configuration.argoCd.endpointPrefix", equalTo("team-a"));
        } finally {
            eks().delete(base + "/ack");
            eks().delete(base + "/argocd");
            eks().delete("/clusters/" + cluster).then().statusCode(200);
            given().header("Authorization", auth("iam")).contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DeleteRole").formParam("RoleName", role).post("/");
        }
    }

    @Test
    void createRefusesWhatTheModelRefuses() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String cluster = "capv-" + suffix;
        String role = "capability-role-" + suffix;
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/" + role;
        createRole(role);
        createCluster(cluster, roleArn);
        try {
            String base = "/clusters/" + cluster + "/capabilities";
            eks().body(Map.of("capabilityName", "c", "type", "FLUX", "roleArn", roleArn,
                    "deletePropagationPolicy", "RETAIN")).post(base).then().statusCode(400)
                    .body("__type", equalTo("InvalidParameterException"));
            eks().body(Map.of("capabilityName", "c", "type", "ACK", "roleArn", roleArn,
                    "deletePropagationPolicy", "DELETE")).post(base).then().statusCode(400)
                    .body("__type", equalTo("InvalidParameterException"));
            eks().body(Map.of("capabilityName", "c", "type", "ARGOCD", "roleArn", roleArn,
                    "deletePropagationPolicy", "RETAIN")).post(base).then().statusCode(400)
                    .body("message", containsString("idcInstanceArn is required"));
            eks().body(Map.of("capabilityName", "c", "type", "ACK", "roleArn", roleArn,
                    "deletePropagationPolicy", "RETAIN")).post("/clusters/no-such-" + suffix + "/capabilities")
                    .then().statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
            eks().get(base + "/nope").then().statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
            eks().queryParam("maxResults", 0).get(base).then().statusCode(400);
        } finally {
            eks().delete("/clusters/" + cluster).then().statusCode(200);
            given().header("Authorization", auth("iam")).contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DeleteRole").formParam("RoleName", role).post("/");
        }
    }

    private static void assertWebhook(String serverUrl) {
        // The URL names Floci's configured base URL; the test server listens on its own port, so only the path is used.
        String url = webhookUrl(serverUrl);
        String body = "{\"ref\":\"refs/heads/main\",\"commits\":[]}";

        // No secret reached the cluster, so, as with ArgoCD, an unsigned delivery is taken.
        given().header("Content-Type", "application/json").header("X-GitHub-Event", "push").body(body)
                .post(url).then().statusCode(200);
        given().header("Content-Type", "application/json").header("X-GitHub-Event", "ping").body(body)
                .post(url).then().statusCode(200);
        given().header("Content-Type", "application/json").header("X-GitHub-Event", "issues").body(body)
                .post(url).then().statusCode(400).body(containsString("event not defined to be parsed"));
        given().header("Content-Type", "application/json").body(body)
                .post(url).then().statusCode(400).body(containsString("missing X-GitHub-Event Header"));
        given().header("Content-Type", "application/json").header("X-GitHub-Event", "push").body("not json")
                .post(url).then().statusCode(400).body(containsString("error parsing payload"));
        given().get(url).then().statusCode(405);
    }

    private static String webhookUrl(String serverUrl) {
        return URI.create(serverUrl).getPath() + "/api/webhook";
    }

    /** Polls DescribeCapability as Terraform does; returns the {@code serverUrl}, if it has one, once the capability is ACTIVE. */
    private static String awaitActive(String path) throws InterruptedException {
        for (int attempt = 0; attempt < 100; attempt++) {
            ExtractableResponse<Response> response = eks().get(path).then().statusCode(200).extract();
            if ("ACTIVE".equals(response.path("capability.status"))) {
                String serverUrl = response.path("capability.configuration.argoCd.serverUrl");
                return serverUrl;
            }
            assertEquals("CREATING", response.path("capability.status"));
            Thread.sleep(100);
        }
        throw new AssertionError("The capability did not turn ACTIVE");
    }

    /** Sends paths as given, so a tags path keeps the one encoding {@link #tagsPath} gives it. */
    private static RequestSpecification eks() {
        return given().urlEncodingEnabled(false).header("Authorization", auth("eks"))
                .contentType("application/json");
    }

    private static String tagsPath(String arn) {
        return "/tags/" + URLEncoder.encode(arn, StandardCharsets.UTF_8);
    }

    private static void createRole(String role) {
        given().header("Authorization", auth("iam")).contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateRole").formParam("RoleName", role).formParam("Path", "/")
                .formParam("AssumeRolePolicyDocument", EMPTY_POLICY_DOCUMENT).post("/").then().statusCode(200);
    }

    private static void createCluster(String name, String roleArn) {
        eks().body(Map.of("name", name, "roleArn", roleArn,
                        "accessConfig", Map.of("authenticationMode", "API",
                                "bootstrapClusterCreatorAdminPermissions", false)))
                .post("/clusters").then().statusCode(200);
    }

    private static String auth(String service) {
        return "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                + "/20260916/us-east-1/" + service + "/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
