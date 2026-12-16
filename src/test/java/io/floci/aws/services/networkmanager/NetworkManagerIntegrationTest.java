package io.floci.aws.services.networkmanager;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class NetworkManagerIntegrationTest {

    private static final String ACCOUNT = "210987654322";
    private static final String CORE_NETWORK_ID = "core-network-0123456789abcdef0";
    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
            + "/20260911/us-west-2/networkmanager/aws4_request";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();
    private Ec2Client ec2;
    private String vpcArn;
    private String subnetArn;
    private String secondSubnetArn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createNetwork() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.register(ec2::close);
        String vpc = ec2.createVpc(r -> r.cidrBlock("10.60.0.0/16")).vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(r -> r.vpcId(vpc)));
        String subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.60.1.0/24")).subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(r -> r.subnetId(subnet)));
        String second = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.60.2.0/24")).subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(r -> r.subnetId(second)));
        vpcArn = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/" + vpc;
        subnetArn = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":subnet/" + subnet;
        secondSubnetArn = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":subnet/" + second;
    }

    private static RequestSpecification nm() {
        return given().header("Authorization", AUTH).contentType("application/json");
    }

    private String create(Map<String, Object> extra) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("CoreNetworkId", CORE_NETWORK_ID,
                "VpcArn", vpcArn, "SubnetArns", List.of(subnetArn)));
        body.putAll(extra);
        String id = nm().body(body).when().post("/vpc-attachments")
                .then().statusCode(200).extract().path("VpcAttachment.Attachment.AttachmentId");
        cleanup.register(() -> nm().delete("/attachments/" + id));
        return id;
    }

    @Test
    void noAttachmentHasARoutingPolicyLabel() {
        String id = create(Map.of());

        nm().queryParam("attachmentId", id).when().get("/routing-policy-label/core-network/" + CORE_NETWORK_ID)
            .then().statusCode(200)
                .body("AttachmentRoutingPolicyAssociations", empty());
    }

    @Test
    void createReturnsAnAvailableAttachmentWithTheSynthesisedCoreNetworkArn() {
        nm().body(Map.of("CoreNetworkId", CORE_NETWORK_ID, "VpcArn", vpcArn, "SubnetArns", List.of(subnetArn),
                        "Options", Map.of("Ipv6Support", true),
                        "Tags", List.of(Map.of("Key", "segment", "Value", "prod"), Map.of("Key", "Name", "Value", "x"))))
            .when().post("/vpc-attachments")
            .then().statusCode(200)
                .body("VpcAttachment.Attachment.AttachmentId", matchesPattern("attachment-[0-9a-f]{17}"))
                .body("VpcAttachment.Attachment.CoreNetworkId", equalTo(CORE_NETWORK_ID))
                .body("VpcAttachment.Attachment.CoreNetworkArn",
                        equalTo("arn:aws:networkmanager::" + ACCOUNT + ":core-network/" + CORE_NETWORK_ID))
                .body("VpcAttachment.Attachment.OwnerAccountId", equalTo(ACCOUNT))
                .body("VpcAttachment.Attachment.AttachmentType", equalTo("VPC"))
                .body("VpcAttachment.Attachment.State", equalTo("AVAILABLE"))
                .body("VpcAttachment.Attachment.EdgeLocation", equalTo("us-east-1"))
                .body("VpcAttachment.Attachment.ResourceArn", equalTo(vpcArn))
                .body("VpcAttachment.Attachment.SegmentName", equalTo("prod"))
                .body("VpcAttachment.Attachment.Tags.Key", containsInAnyOrder("segment", "Name"))
                .body("VpcAttachment.SubnetArns", contains(subnetArn))
                .body("VpcAttachment.Options.Ipv6Support", equalTo(true))
                .body("VpcAttachment.Options.ApplianceModeSupport", equalTo(false));
    }

    @Test
    void getUpdateAndDeleteFollowTheAttachmentLifecycle() {
        String id = create(Map.of());

        nm().get("/vpc-attachments/" + id).then().statusCode(200)
                .body("VpcAttachment.Attachment.SegmentName", nullValue())
                .body("VpcAttachment.Attachment.Tags", empty());

        nm().body(Map.of("AddSubnetArns", List.of(secondSubnetArn), "Options", Map.of("ApplianceModeSupport", true)))
            .when().patch("/vpc-attachments/" + id)
            .then().statusCode(200)
                .body("VpcAttachment.SubnetArns", containsInAnyOrder(subnetArn, secondSubnetArn))
                .body("VpcAttachment.Options.ApplianceModeSupport", equalTo(true));
        nm().body(Map.of("RemoveSubnetArns", List.of(subnetArn))).when().patch("/vpc-attachments/" + id)
                .then().statusCode(200).body("VpcAttachment.SubnetArns", contains(secondSubnetArn));

        nm().delete("/attachments/" + id).then().statusCode(200).body("Attachment.State", equalTo("DELETING"));
        nm().get("/vpc-attachments/" + id).then().statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void listFiltersAndPages() {
        String id = create(Map.of());

        nm().queryParam("coreNetworkId", CORE_NETWORK_ID).queryParam("attachmentType", "VPC")
                .queryParam("state", "AVAILABLE").queryParam("edgeLocation", "us-east-1")
            .when().get("/attachments")
            .then().statusCode(200).body("Attachments.AttachmentId", contains(id));
        nm().queryParam("coreNetworkId", "core-network-ffffffffffffffff").get("/attachments")
                .then().statusCode(200).body("Attachments", hasSize(0));
        nm().queryParam("maxResults", 1).queryParam("coreNetworkId", CORE_NETWORK_ID).get("/attachments")
                .then().statusCode(200).body("Attachments", hasSize(1));
        nm().queryParam("attachmentType", "NOPE").get("/attachments").then().statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }

    @Test
    void tagsAreReadFromGetAndChangedThroughTheTagOperations() {
        String id = create(Map.of("Tags", List.of(Map.of("Key", "a", "Value", "1"))));
        String arn = "arn:aws:networkmanager::" + ACCOUNT + ":attachment/" + id;
        String path = "/tags/" + URLEncoder.encode(arn, StandardCharsets.UTF_8);

        nm().urlEncodingEnabled(false).body(Map.of("Tags", List.of(Map.of("Key", "b", "Value", "2"))))
                .when().post(path).then().statusCode(200);
        nm().urlEncodingEnabled(false).get(path).then().statusCode(200)
                .body("TagList.Key", containsInAnyOrder("a", "b"));
        nm().urlEncodingEnabled(false).queryParam("tagKeys", "a").delete(path).then().statusCode(200);
        nm().urlEncodingEnabled(false).get(path).then().statusCode(200)
                .body("TagList.Key", contains("b")).body("TagList.Value", contains("2"));
        nm().get("/vpc-attachments/" + id).then().statusCode(200)
                .body("VpcAttachment.Attachment.Tags.Key", contains("b"));
    }

    @Test
    void invalidRequestsAreRefused() {
        nm().body(Map.of("CoreNetworkId", "nope", "VpcArn", vpcArn, "SubnetArns", List.of(subnetArn)))
                .post("/vpc-attachments").then().statusCode(400).body("__type", equalTo("ValidationException"));
        nm().body(Map.of("CoreNetworkId", CORE_NETWORK_ID, "VpcArn", subnetArn, "SubnetArns", List.of(subnetArn)))
                .post("/vpc-attachments").then().statusCode(400).body("__type", equalTo("ValidationException"));
        nm().body(Map.of("CoreNetworkId", CORE_NETWORK_ID,
                        "VpcArn", "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/vpc-0123456789abcdef0",
                        "SubnetArns", List.of(subnetArn)))
                .post("/vpc-attachments").then().statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"));
        nm().body(Map.of("CoreNetworkId", CORE_NETWORK_ID, "VpcArn", vpcArn,
                        "SubnetArns", List.of("arn:aws:ec2:us-east-1:" + ACCOUNT + ":subnet/subnet-0123456789abcdef0")))
                .post("/vpc-attachments").then().statusCode(404);
        String id = create(Map.of());
        nm().body(Map.of("CoreNetworkId", CORE_NETWORK_ID, "VpcArn", vpcArn, "SubnetArns", List.of(subnetArn)))
                .post("/vpc-attachments").then().statusCode(409).body("__type", equalTo("ConflictException"));
        nm().get("/vpc-attachments/attachment-00000000").then().statusCode(404);
        nm().get("/vpc-attachments/" + id).then().statusCode(200).body(not(equalTo("")));
    }

    @Test
    void aSharedCoreNetworkNamesItsOwnerAccount() {
        String owner = "777788889999";
        String ramAuth = "AWS4-HMAC-SHA256 Credential=" + owner + "/20260911/us-west-2/ram/aws4_request";
        String coreNetwork = "core-network-0fedcba987654321";
        String coreNetworkArn = "arn:aws:networkmanager::" + owner + ":core-network/" + coreNetwork;
        String share = given().header("Authorization", ramAuth).contentType("application/json")
                .body(Map.of("name", "wan", "resourceArns", List.of(coreNetworkArn), "principals", List.of(ACCOUNT)))
                .when().post("/createresourceshare").then().statusCode(200)
                .extract().path("resourceShare.resourceShareArn");
        cleanup.register(() -> given().header("Authorization", ramAuth).queryParam("resourceShareArn", share)
                .delete("/deleteresourceshare"));
        String invitation = given().header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260911/us-west-2/ram/aws4_request")
                .contentType("application/json").body("{}").when().post("/getresourceshareinvitations")
                .then().statusCode(200).extract().path("resourceShareInvitations[0].resourceShareInvitationArn");
        given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20260911/us-west-2/ram/aws4_request")
                .contentType("application/json").body(Map.of("resourceShareInvitationArn", invitation))
                .post("/acceptresourceshareinvitation").then().statusCode(200);

        String id = nm().body(Map.of("CoreNetworkId", coreNetwork, "VpcArn", vpcArn, "SubnetArns", List.of(subnetArn)))
                .when().post("/vpc-attachments").then().statusCode(200)
                .body("VpcAttachment.Attachment.CoreNetworkArn", equalTo(coreNetworkArn))
                .extract().path("VpcAttachment.Attachment.AttachmentId");
        cleanup.register(() -> nm().delete("/attachments/" + id));
    }
}
