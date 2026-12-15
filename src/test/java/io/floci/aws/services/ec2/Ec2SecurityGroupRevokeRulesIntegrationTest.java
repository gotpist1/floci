package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Revoking a rule by permission takes it out of DescribeSecurityGroupRules too, and an all-protocol rule is
 * described with ports of -1: Terraform's aws_security_group revokes the default allow-all egress rule by
 * permission, and then lists the group's rules to confirm it is gone.
 */
@QuarkusTest
class Ec2SecurityGroupRevokeRulesIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/ec2/aws4_request";

    private String createGroup() {
        String vpcId = given().formParam("Action", "CreateVpc").formParam("CidrBlock", "10.0.0.0/16")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200)
                .extract().path("CreateVpcResponse.vpc.vpcId");
        return given().formParam("Action", "CreateSecurityGroup").formParam("GroupName", "revoke-" + System.nanoTime())
                .formParam("GroupDescription", "revoke").formParam("VpcId", vpcId)
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200)
                .extract().path("CreateSecurityGroupResponse.groupId");
    }

    /** The rule list of a group without the request id, which differs between two identical calls. */
    private String rulesOf(String groupId) {
        return describeRules(groupId).replaceAll("<requestId>[^<]*</requestId>", "");
    }

    private String describeRules(String groupId) {
        return given().formParam("Action", "DescribeSecurityGroupRules")
                .formParam("Filter.1.Name", "group-id").formParam("Filter.1.Value.1", groupId)
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200)
                .extract().body().asString();
    }

    @Test
    void revokingTheDefaultEgressRuleByPermissionRemovesItFromTheRuleList() {
        String groupId = createGroup();
        assertContains(describeRules(groupId), "<isEgress>true</isEgress>");

        given().formParam("Action", "RevokeSecurityGroupEgress").formParam("GroupId", groupId)
                .formParam("IpPermissions.1.IpProtocol", "-1")
                .formParam("IpPermissions.1.FromPort", "0").formParam("IpPermissions.1.ToPort", "0")
                .formParam("IpPermissions.1.IpRanges.1.CidrIp", "0.0.0.0/0")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);

        assertThat(describeRules(groupId), not(containsString("<isEgress>true</isEgress>")));
    }

    @Test
    void revokingOneIngressRuleLeavesTheOther() {
        String groupId = createGroup();
        for (String port : new String[] {"80", "443"}) {
            given().formParam("Action", "AuthorizeSecurityGroupIngress").formParam("GroupId", groupId)
                    .formParam("IpPermissions.1.IpProtocol", "tcp")
                    .formParam("IpPermissions.1.FromPort", port).formParam("IpPermissions.1.ToPort", port)
                    .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.0.0.0/8")
                    .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);
        }

        given().formParam("Action", "RevokeSecurityGroupIngress").formParam("GroupId", groupId)
                .formParam("IpPermissions.1.IpProtocol", "tcp")
                .formParam("IpPermissions.1.FromPort", "80").formParam("IpPermissions.1.ToPort", "80")
                .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.0.0.0/8")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);

        String rules = describeRules(groupId);
        assertContains(rules, "<fromPort>443</fromPort>");
        assertThat(rules, not(containsString("<fromPort>80</fromPort>")));
    }

    @Test
    void anAllProtocolRuleIsDescribedWithPortsOfMinusOne() {
        String groupId = createGroup();
        given().formParam("Action", "AuthorizeSecurityGroupIngress").formParam("GroupId", groupId)
                .formParam("IpPermissions.1.IpProtocol", "-1")
                .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.2.0.0/16")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);

        String rules = describeRules(groupId);
        assertContains(rules, "<fromPort>-1</fromPort>");
        assertContains(rules, "<toPort>-1</toPort>");
    }

    @Test
    void anAllProtocolRuleAuthorizedWithPortsOfZeroIsDescribedWithPortsOfMinusOne() {
        String groupId = createGroup();
        given().formParam("Action", "AuthorizeSecurityGroupIngress").formParam("GroupId", groupId)
                .formParam("IpPermissions.1.IpProtocol", "-1")
                .formParam("IpPermissions.1.FromPort", "0").formParam("IpPermissions.1.ToPort", "0")
                .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.3.0.0/16")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);

        String rules = describeRules(groupId);
        assertContains(rules, "<fromPort>-1</fromPort>");
        assertThat(rules, not(containsString("<fromPort>0</fromPort>")));
    }

    @Test
    void aRevokeThatMatchesNothingLeavesEveryRule() {
        String groupId = createGroup();
        String before = rulesOf(groupId);

        given().formParam("Action", "RevokeSecurityGroupEgress").formParam("GroupId", groupId)
                .formParam("IpPermissions.1.IpProtocol", "tcp")
                .formParam("IpPermissions.1.FromPort", "443").formParam("IpPermissions.1.ToPort", "443")
                .formParam("IpPermissions.1.IpRanges.1.CidrIp", "192.168.0.0/16")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);

        assertEquals(before, rulesOf(groupId));
    }

    @Test
    void revokingARuleOfOneGroupLeavesTheSameRuleOfAnother() {
        String first = createGroup();
        String second = createGroup();
        for (String groupId : new String[] {first, second}) {
            given().formParam("Action", "AuthorizeSecurityGroupIngress").formParam("GroupId", groupId)
                    .formParam("IpPermissions.1.IpProtocol", "tcp")
                    .formParam("IpPermissions.1.FromPort", "22").formParam("IpPermissions.1.ToPort", "22")
                    .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.0.0.0/8")
                    .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);
        }

        given().formParam("Action", "RevokeSecurityGroupIngress").formParam("GroupId", first)
                .formParam("IpPermissions.1.IpProtocol", "tcp")
                .formParam("IpPermissions.1.FromPort", "22").formParam("IpPermissions.1.ToPort", "22")
                .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.0.0.0/8")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);

        assertThat(describeRules(first), not(containsString("<fromPort>22</fromPort>")));
        assertContains(describeRules(second), "<fromPort>22</fromPort>");
    }

    private static void assertContains(String body, String fragment) {
        assertThat(body, containsString(fragment));
    }
}
