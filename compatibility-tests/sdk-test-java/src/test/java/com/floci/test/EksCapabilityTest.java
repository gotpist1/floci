package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.waiters.WaiterResponse;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.*;
import software.amazon.awssdk.services.eks.waiters.EksWaiter;
import software.amazon.awssdk.services.iam.IamClient;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class EksCapabilityTest {

    private static final String TRUST_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"Service":"capabilities.eks.amazonaws.com"},"Action":["sts:AssumeRole","sts:TagSession"]}]}""";
    private static final String IDC_INSTANCE_ARN = "arn:aws:sso:::instance/ssoins-1234567890abcdef";

    @Test
    void argoCdCapabilityLifecycle() throws InterruptedException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String cluster = "capability-" + suffix;
        String roleName = "capability-role-" + suffix;
        try (EksClient eks = TestFixtures.eksClient(); IamClient iam = TestFixtures.iamClient()) {
            String role = iam.createRole(builder -> builder.roleName(roleName)
                    .assumeRolePolicyDocument(TRUST_POLICY)).role().arn();
            try {
                createCluster(eks, cluster, role);

                Capability created = eks.createCapability(builder -> builder.clusterName(cluster)
                        .capabilityName("argocd").type(CapabilityType.ARGOCD).roleArn(role)
                        .deletePropagationPolicy(CapabilityDeletePropagationPolicy.RETAIN)
                        .tags(Map.of("team", "platform"))
                        .configuration(CapabilityConfigurationRequest.builder().argoCd(ArgoCdConfigRequest.builder()
                                .awsIdc(ArgoCdAwsIdcConfigRequest.builder().idcInstanceArn(IDC_INSTANCE_ARN)
                                        .idcRegion("us-east-1").build())
                                .rbacRoleMappings(ArgoCdRoleMapping.builder().role(ArgoCdRole.ADMIN)
                                        .identities(SsoIdentity.builder().id("group-1")
                                                .type(SsoIdentityType.SSO_GROUP).build()).build())
                                .build()).build())).capability();
                assertThat(created.status()).isEqualTo(CapabilityStatus.CREATING);
                assertThat(created.arn()).contains(":capability/" + cluster + "/argocd/argocd/");

                Capability active = awaitStatus(eks, cluster, "argocd", CapabilityStatus.ACTIVE);
                assertThat(active.type()).isEqualTo(CapabilityType.ARGOCD);
                assertThat(active.roleArn()).isEqualTo(role);
                assertThat(active.version()).isNotBlank();
                assertThat(active.health().issues()).isEmpty();
                assertThat(active.tags()).containsEntry("team", "platform");
                assertThat(active.createdAt()).isNotNull();
                ArgoCdConfigResponse argo = active.configuration().argoCd();
                assertThat(argo.namespace()).isEqualTo("argocd");
                assertThat(argo.serverUrl()).endsWith(created.arn().substring(created.arn().lastIndexOf('/') + 1));
                assertThat(argo.awsIdc().idcInstanceArn()).isEqualTo(IDC_INSTANCE_ARN);
                assertThat(argo.awsIdc().idcManagedApplicationArn()).isNotBlank();
                assertThat(argo.rbacRoleMappings()).hasSize(1);

                assertThat(eks.listCapabilities(builder -> builder.clusterName(cluster)).capabilities())
                        .extracting(CapabilitySummary::capabilityName).containsExactly("argocd");
                assertThat(eks.listTagsForResource(builder -> builder.resourceArn(created.arn())).tags())
                        .containsEntry("team", "platform");

                assertThatThrownBy(() -> eks.createCapability(builder -> builder.clusterName(cluster)
                        .capabilityName("argocd").type(CapabilityType.ARGOCD).roleArn(role)
                        .deletePropagationPolicy(CapabilityDeletePropagationPolicy.RETAIN)
                        .configuration(CapabilityConfigurationRequest.builder().argoCd(ArgoCdConfigRequest.builder()
                                .awsIdc(ArgoCdAwsIdcConfigRequest.builder().idcInstanceArn(IDC_INSTANCE_ARN).build())
                                .build()).build())))
                        .isInstanceOf(ResourceInUseException.class);

                Update update = eks.updateCapability(builder -> builder.clusterName(cluster).capabilityName("argocd")
                        .configuration(UpdateCapabilityConfiguration.builder().argoCd(UpdateArgoCdConfig.builder()
                                .rbacRoleMappings(UpdateRoleMappings.builder().addOrUpdateRoleMappings(
                                        ArgoCdRoleMapping.builder().role(ArgoCdRole.VIEWER).identities(
                                                SsoIdentity.builder().id("user-1").type(SsoIdentityType.SSO_USER)
                                                        .build()).build()).build()).build()).build())).update();
                assertThat(update.typeAsString()).isEqualTo("CapabilityUpdate");
                assertThat(eks.describeUpdate(builder -> builder.name(cluster).updateId(update.id())
                        .capabilityName("argocd")).update().status()).isEqualTo(UpdateStatus.SUCCESSFUL);
                assertThat(awaitStatus(eks, cluster, "argocd", CapabilityStatus.ACTIVE).configuration().argoCd()
                        .rbacRoleMappings()).hasSize(2);

                Capability deleted = eks.deleteCapability(builder -> builder.clusterName(cluster)
                        .capabilityName("argocd")).capability();
                assertThat(deleted.status()).isEqualTo(CapabilityStatus.DELETING);
                assertThatThrownBy(() -> eks.describeCapability(builder -> builder.clusterName(cluster)
                        .capabilityName("argocd"))).isInstanceOf(ResourceNotFoundException.class);
            } finally {
                try {
                    eks.deleteCapability(builder -> builder.clusterName(cluster).capabilityName("argocd"));
                } catch (Exception ignored) {}
                try {
                    eks.deleteCluster(builder -> builder.name(cluster));
                } catch (Exception ignored) {}
                try {
                    iam.deleteRole(builder -> builder.roleName(roleName));
                } catch (Exception ignored) {}
            }
        }
    }

    private static Capability awaitStatus(EksClient eks, String cluster, String name, CapabilityStatus status)
            throws InterruptedException {
        Capability capability = null;
        for (int attempt = 0; attempt < 300; attempt++) {
            capability = eks.describeCapability(builder -> builder.clusterName(cluster).capabilityName(name))
                    .capability();
            if (capability.status() == status) {
                return capability;
            }
            assertThat(capability.status()).isIn(CapabilityStatus.CREATING, CapabilityStatus.UPDATING, status);
            Thread.sleep(1000);
        }
        throw new AssertionError("Capability " + name + " stayed " + capability.status() + ", not " + status);
    }

    private static void createCluster(EksClient eks, String name, String role) {
        eks.createCluster(builder -> builder.name(name).roleArn(role)
                .resourcesVpcConfig(VpcConfigRequest.builder().build())
                .accessConfig(CreateAccessConfigRequest.builder().authenticationMode(AuthenticationMode.API)
                        .bootstrapClusterCreatorAdminPermissions(false).build()));
        try (EksWaiter waiter = eks.waiter()) {
            WaiterResponse<DescribeClusterResponse> result = waiter.waitUntilClusterActive(
                    DescribeClusterRequest.builder().name(name).build(),
                    TestFixtures.waiterOverride(Duration.ofMinutes(3)));
            assertThat(result.matched().response())
                    .withFailMessage("Cluster %s did not become ACTIVE: %s", name, result.matched().exception())
                    .isPresent();
        }
    }
}
