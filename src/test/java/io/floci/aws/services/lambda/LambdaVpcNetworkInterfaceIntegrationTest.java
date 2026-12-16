package io.floci.aws.services.lambda;

import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.FunctionCode;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import software.amazon.awssdk.services.lambda.model.Runtime;
import software.amazon.awssdk.services.lambda.model.VpcConfig;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A function with a VpcConfig holds a {@code lambda} network interface in each of its subnets, as it does on AWS. */
@QuarkusTest
class LambdaVpcNetworkInterfaceIntegrationTest {

    private final String name = "vpc-eni-" + UUID.randomUUID().toString().substring(0, 8);
    private final List<Executable> cleanup = new ArrayList<>();
    private Ec2Client ec2;
    private IamClient iam;
    private LambdaClient lambda;
    private Network first;
    private Network second;
    private String roleArn;
    private FunctionCode code;

    @TestHTTPResource("/")
    URI endpoint;

    @BeforeEach
    void createNetworksAndRole() throws Exception {
        StaticCredentialsProvider credentials = StaticCredentialsProvider.create(
                AwsBasicCredentials.create("test", "test"));
        ec2 = Ec2Client.builder().region(Region.US_EAST_1).endpointOverride(endpoint)
                .credentialsProvider(credentials).build();
        iam = IamClient.builder().region(Region.US_EAST_1).endpointOverride(endpoint)
                .credentialsProvider(credentials).build();
        lambda = LambdaClient.builder().region(Region.US_EAST_1).endpointOverride(endpoint)
                .credentialsProvider(credentials).build();
        first = network("10.92");
        second = network("10.93");
        roleArn = iam.createRole(r -> r.roleName(name).assumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}
                """)).role().arn();
        cleanup.add(() -> iam.deleteRole(r -> r.roleName(name)));
        code = FunctionCode.builder().zipFile(SdkBytes.fromByteArray(
                LambdaCodeFixtures.nodeJsZip("exports.handler = async event => event;"))).build();
        cleanup.add(this::deleteFunctionIfThere);
    }

    private void deleteFunctionIfThere() {
        try {
            lambda.deleteFunction(r -> r.functionName(name));
        } catch (ResourceNotFoundException ignored) {
            // A test may have deleted the function already.
        }
    }

    @AfterEach
    void removeOwnedResources() {
        try {
            Collections.reverse(cleanup);
            assertAll(cleanup);
        } finally {
            lambda.close();
            iam.close();
            ec2.close();
        }
    }

    @Test
    void theFunctionHoldsAnInterfaceInItsSubnetWithItsGroup() {
        createFunction(first.config());

        List<NetworkInterface> held = interfacesOfGroup(first.group());
        assertEquals(1, held.size());
        NetworkInterface eni = held.getFirst();
        assertEquals("lambda", eni.interfaceTypeAsString());
        assertEquals(first.vpc(), eni.vpcId());
        assertEquals(first.subnet(), eni.subnetId());
        assertEquals(List.of(first.group()), eni.groups().stream().map(GroupIdentifier::groupId).toList());
        assertTrue(eni.requesterManaged());
        assertEquals("in-use", eni.statusAsString());
        assertTrue(eni.description().startsWith("AWS Lambda VPC ENI-" + name + "-"), eni.description());
    }

    @Test
    void theAccountCannotDeleteAnInterfaceTheFunctionHolds() {
        createFunction(first.config());
        String eni = interfacesOfGroup(first.group()).getFirst().networkInterfaceId();

        assertThrows(Ec2Exception.class, () -> ec2.deleteNetworkInterface(r -> r.networkInterfaceId(eni)));
        assertEquals(1, interfacesOfGroup(first.group()).size());
    }

    @Test
    void anUnchangedConfigurationKeepsTheInterface() {
        createFunction(first.config());
        String before = interfacesOfGroup(first.group()).getFirst().networkInterfaceId();

        lambda.updateFunctionConfiguration(r -> r.functionName(name).description("changed"));
        lambda.updateFunctionConfiguration(r -> r.functionName(name).vpcConfig(first.config()));

        assertEquals(List.of(before), interfacesOfGroup(first.group()).stream()
                .map(NetworkInterface::networkInterfaceId).toList());
    }

    @Test
    void movingTheFunctionMovesTheInterface() {
        createFunction(first.config());
        lambda.updateFunctionConfiguration(r -> r.functionName(name).vpcConfig(second.config()));

        assertEquals(List.of(), interfacesOfGroup(first.group()));
        List<NetworkInterface> held = interfacesOfGroup(second.group());
        assertEquals(1, held.size());
        assertEquals(second.subnet(), held.getFirst().subnetId());
    }

    @Test
    void anotherGroupInTheSameSubnetReplacesTheInterface() {
        createFunction(first.config());
        String otherGroup = ec2.createSecurityGroup(r -> r.vpcId(first.vpc()).groupName(name + "-b")
                .description("Another group")).groupId();
        cleanup.add(() -> ec2.deleteSecurityGroup(r -> r.groupId(otherGroup)));
        // Run before the group goes: the function's interface holds it.
        cleanup.add(this::deleteFunctionIfThere);

        lambda.updateFunctionConfiguration(r -> r.functionName(name).vpcConfig(VpcConfig.builder()
                .subnetIds(first.subnet()).securityGroupIds(otherGroup).build()));

        assertEquals(List.of(), interfacesOfGroup(first.group()));
        assertEquals(1, interfacesOfGroup(otherGroup).size());
    }

    @Test
    void detachingTheFunctionFromTheVpcReleasesTheInterface() {
        createFunction(first.config());
        lambda.updateFunctionConfiguration(r -> r.functionName(name)
                .vpcConfig(VpcConfig.builder().subnetIds(List.of()).securityGroupIds(List.of()).build()));

        assertEquals(List.of(), interfacesOfGroup(first.group()));
    }

    @Test
    void deletingTheFunctionReleasesTheInterfaceSoTheGroupCanGo() {
        createFunction(first.config());
        assertEquals(1, interfacesOfGroup(first.group()).size());

        lambda.deleteFunction(r -> r.functionName(name));

        assertEquals(List.of(), interfacesOfGroup(first.group()));
        // Held by an interface, the group would answer DependencyViolation here.
        ec2.deleteSecurityGroup(r -> r.groupId(first.group()));
    }

    @Test
    void aSubnetEc2DoesNotKnowGetsNoInterface() {
        createFunction(VpcConfig.builder().subnetIds("subnet-fffffffffffffffff")
                .securityGroupIds(first.group()).build());

        assertEquals(List.of(), interfacesOfGroup(first.group()));
    }

    private List<NetworkInterface> interfacesOfGroup(String group) {
        return ec2.describeNetworkInterfaces(r -> r.filters(Filter.builder().name("group-id").values(group).build()))
                .networkInterfaces();
    }

    private Network network(String prefix) {
        String vpc = ec2.createVpc(r -> r.cidrBlock(prefix + ".0.0/16")).vpc().vpcId();
        cleanup.add(() -> ec2.deleteVpc(r -> r.vpcId(vpc)));
        String subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock(prefix + ".1.0/24")).subnet().subnetId();
        cleanup.add(() -> ec2.deleteSubnet(r -> r.subnetId(subnet)));
        String group = ec2.createSecurityGroup(
                r -> r.vpcId(vpc).groupName(name).description("Lambda network")).groupId();
        cleanup.add(() -> {
            try {
                ec2.deleteSecurityGroup(r -> r.groupId(group));
            } catch (Ec2Exception e) {
                // A test may have deleted it already, once nothing held it.
                if (!"InvalidGroup.NotFound".equals(e.awsErrorDetails().errorCode())) {
                    throw e;
                }
            }
        });
        return new Network(vpc, subnet, group);
    }

    private void createFunction(VpcConfig config) {
        lambda.createFunction(r -> r.functionName(name).runtime(Runtime.NODEJS22_X)
                .role(roleArn).handler("index.handler").code(code).vpcConfig(config));
    }

    private record Network(String vpc, String subnet, String group) {
        private VpcConfig config() {
            return VpcConfig.builder().subnetIds(subnet).securityGroupIds(group).build();
        }
    }
}
