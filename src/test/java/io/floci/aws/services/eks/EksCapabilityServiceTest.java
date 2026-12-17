package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.eks.model.Capability;
import io.floci.aws.services.eks.model.CapabilityConfiguration;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.CreateAccessEntryRequest;
import io.floci.aws.services.eks.model.CreateCapabilityRequest;
import io.floci.aws.services.eks.model.Update;
import io.floci.aws.services.eks.model.UpdateCapabilityRequest;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EksCapabilityServiceTest {

    private static final String ACCOUNT = "123456789012";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/AmazonEKSCapabilityArgoCDRole";
    private static final String IDC = "arn:aws:sso:::instance/ssoins-1234567890abcdef";
    private static final String BASE_URL = "http://floci:4566";

    @Test
    void createReturnsACreatingCapabilityThatTurnsActive() {
        Fixture fixture = fixture();

        Capability created = fixture.service.create(fixture.cluster, argoCdRequest("argocd"));

        assertEquals("CREATING", created.status());
        assertEquals("argocd", created.capabilityName());
        assertEquals("test-cluster", created.clusterName());
        assertEquals("ARGOCD", created.type());
        assertEquals(ROLE, created.roleArn());
        assertEquals("RETAIN", created.deletePropagationPolicy());
        assertNotNull(created.version());
        assertTrue(created.createdAt() > 0);
        assertEquals(created.createdAt(), created.modifiedAt());
        assertEquals(List.of(), created.health().issues());
        assertEquals(1, fixture.pending.size());

        fixture.runPending();

        Capability described = fixture.service.describe(fixture.cluster, "argocd");
        assertEquals("ACTIVE", described.status());
        assertEquals(created.arn(), described.arn());
        assertTrue(described.modifiedAt() >= described.createdAt());
        verify(fixture.argoCd).install(fixture.cluster, "argocd");
    }

    @Test
    void theArnNamesTheClusterTypeNameAndAnId() {
        Fixture fixture = fixture();

        Capability created = fixture.service.create(fixture.cluster, argoCdRequest("argocd"));

        assertTrue(created.arn().matches(
                "arn:aws:eks:us-east-1:123456789012:capability/test-cluster/argocd/argocd/[0-9a-f-]{36}"),
                created.arn());
    }

    @Test
    void theArgoCdConfigurationIsFilledInAsEksAnswersIt() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.runPending();

        CapabilityConfiguration.ArgoCd argo = fixture.service.describe(fixture.cluster, "argocd")
                .configuration().argoCd();

        assertEquals("argocd", argo.namespace());
        assertEquals(IDC, argo.awsIdc().idcInstanceArn());
        assertEquals("us-east-1", argo.awsIdc().idcRegion());
        assertTrue(argo.awsIdc().idcManagedApplicationArn()
                .matches("arn:aws:sso::123456789012:application/ssoins-1234567890abcdef/apl-[0-9a-f]{16}"),
                argo.awsIdc().idcManagedApplicationArn());
        assertTrue(argo.serverUrl().matches(BASE_URL + "/_floci/eks/capabilities/[0-9a-f-]{36}"), argo.serverUrl());
        assertTrue(argo.serverUrl().endsWith(argoCdId(fixture)));
        assertEquals(1, argo.rbacRoleMappings().size());
        assertEquals("ADMIN", argo.rbacRoleMappings().get(0).role());
    }

    @Test
    void theNamespaceIsGivenOrDefaultsToArgocd() {
        Fixture fixture = fixture();
        CapabilityConfiguration configuration = new CapabilityConfiguration(new CapabilityConfiguration.ArgoCd(
                "platform", new CapabilityConfiguration.AwsIdc(IDC, "eu-west-1", null), null, null, null));

        fixture.service.create(fixture.cluster, request("argocd", "ARGOCD", configuration));
        fixture.runPending();

        assertEquals("platform", fixture.service.describe(fixture.cluster, "argocd").configuration().argoCd()
                .namespace());
        assertEquals("eu-west-1", fixture.service.describe(fixture.cluster, "argocd").configuration().argoCd()
                .awsIdc().idcRegion());
        verify(fixture.argoCd).install(fixture.cluster, "platform");
    }

    @Test
    void createWithoutTheClusterSideInMockModeStillTurnsActive() {
        Fixture fixture = fixture();
        when(fixture.argoCd.hasKubernetes(fixture.cluster)).thenReturn(false);

        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.runPending();

        assertEquals("ACTIVE", fixture.service.describe(fixture.cluster, "argocd").status());
        verify(fixture.argoCd, never()).install(any(), anyString());
    }

    @Test
    void aFailedClusterSideLeavesTheCapabilityCreateFailedWithAnIssue() {
        Fixture fixture = fixture();
        doThrow(new IllegalStateException("kubectl apply failed")).when(fixture.argoCd)
                .install(fixture.cluster, "argocd");

        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.runPending();

        Capability described = fixture.service.describe(fixture.cluster, "argocd");
        assertEquals("CREATE_FAILED", described.status());
        assertEquals("ClusterUnreachable", described.health().issues().get(0).code());
        assertTrue(described.health().issues().get(0).message().contains("kubectl apply failed"));
    }

    @Test
    void aCapabilityDeletedWhileCreatingIsNotBroughtBack() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));

        fixture.service.delete(fixture.cluster, "argocd");
        fixture.runPending();

        assertEquals(404, assertThrows(AwsException.class,
                () -> fixture.service.describe(fixture.cluster, "argocd")).getHttpStatus());
    }

    @Test
    void ackAndKroCapabilitiesAreRecordsWithNoClusterSide() {
        Fixture fixture = fixture();

        Capability ack = fixture.service.create(fixture.cluster, request("ack", "ACK", null));
        Capability kro = fixture.service.create(fixture.cluster, request("kro", "KRO", null));
        fixture.runPending();

        assertEquals("ACK", ack.type());
        assertEquals(new CapabilityConfiguration.Ack(false, List.of()), ack.configuration().ack());
        assertNull(kro.configuration());
        assertEquals("ACTIVE", fixture.service.describe(fixture.cluster, "ack").status());
        assertEquals("ACTIVE", fixture.service.describe(fixture.cluster, "kro").status());
        assertTrue(kro.arn().contains(":capability/test-cluster/kro/kro/"));
        verify(fixture.argoCd, never()).install(any(), anyString());
    }

    @Test
    void createRejectsWhatTheModelRefuses() {
        Fixture fixture = fixture();
        CapabilityConfiguration argo = argoCdConfiguration();

        assertInvalid(fixture, new CreateCapabilityRequest(null, null, "ARGOCD", ROLE, argo, null, "RETAIN"),
                "capabilityName is required");
        assertInvalid(fixture, new CreateCapabilityRequest("bad name!", null, "ARGOCD", ROLE, argo, null, "RETAIN"),
                "capabilityName can contain only");
        assertInvalid(fixture, new CreateCapabilityRequest("c", null, null, ROLE, argo, null, "RETAIN"),
                "type is required");
        assertInvalid(fixture, new CreateCapabilityRequest("c", null, "FLUX", ROLE, argo, null, "RETAIN"),
                "type must be one of");
        assertInvalid(fixture, new CreateCapabilityRequest("c", null, "ARGOCD", null, argo, null, "RETAIN"),
                "roleArn is required");
        assertInvalid(fixture, new CreateCapabilityRequest("c", null, "ARGOCD", "not-an-arn", argo, null, "RETAIN"),
                "roleArn must identify an IAM role");
        assertInvalid(fixture, new CreateCapabilityRequest("c", null, "ARGOCD",
                "arn:aws:iam::" + ACCOUNT + ":role/missing", argo, null, "RETAIN"), "Role not found");
        assertInvalid(fixture, new CreateCapabilityRequest("c", null, "ARGOCD", ROLE, argo, null, null),
                "deletePropagationPolicy is required");
        assertInvalid(fixture, new CreateCapabilityRequest("c", null, "ARGOCD", ROLE, argo, null, "DELETE"),
                "deletePropagationPolicy must be RETAIN");
        assertInvalid(fixture, null, "capabilityName is required");
    }

    @Test
    void anArgoCdCapabilityNeedsItsIdentityCenterInstance() {
        Fixture fixture = fixture();

        assertInvalid(fixture, request("c", "ARGOCD", null), "awsIdc.idcInstanceArn is required");
        assertInvalid(fixture, request("c", "ARGOCD", new CapabilityConfiguration(
                new CapabilityConfiguration.ArgoCd(null, null, null, null, null))), "awsIdc.idcInstanceArn is required");
        assertInvalid(fixture, request("c", "ARGOCD", withIdc("arn:aws:iam::123456789012:role/x")),
                "Identity Center instance ARN");
    }

    @Test
    void argoCdConfigurationIsRefusedOnAnotherType() {
        Fixture fixture = fixture();

        assertInvalid(fixture, request("c", "ACK", argoCdConfiguration()), "only valid for an ARGOCD capability");
    }

    @Test
    void theNamespaceAndRoleMappingsAreChecked() {
        Fixture fixture = fixture();

        assertInvalid(fixture, request("c", "ARGOCD", new CapabilityConfiguration(new CapabilityConfiguration.ArgoCd(
                "Bad_Namespace", new CapabilityConfiguration.AwsIdc(IDC, null, null), null, null, null))),
                "valid Kubernetes namespace");
        assertInvalid(fixture, request("c", "ARGOCD", withMappings(mapping("OWNER", identity("g", "SSO_GROUP")))),
                "role must be one of [ADMIN, EDITOR, VIEWER]");
        assertInvalid(fixture, request("c", "ARGOCD", withMappings(mapping("ADMIN", identity("g", "SSO_TEAM")))),
                "SSO_USER or SSO_GROUP");
        assertInvalid(fixture, request("c", "ARGOCD", withMappings(mapping("ADMIN", identity("", "SSO_GROUP")))),
                "SSO_USER or SSO_GROUP");
    }

    @Test
    void createRejectsAnInactiveClusterAndAMissingOne() {
        Fixture fixture = fixture();
        fixture.cluster.setStatus(ClusterStatus.CREATING);

        assertThrows(AwsException.class, () -> fixture.service.create(fixture.cluster, argoCdRequest("argocd")));
        assertEquals(404, assertThrows(AwsException.class,
                () -> fixture.service.create(null, argoCdRequest("argocd"))).getHttpStatus());
    }

    @Test
    void aCapabilityNameIsUniqueWithinAClusterWhateverItsCase() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request("tools", "KRO", null));

        AwsException e = assertThrows(AwsException.class,
                () -> fixture.service.create(fixture.cluster, request("Tools", "KRO", null)));

        assertEquals("ResourceInUseException", e.getErrorCode());
        assertEquals(409, e.getHttpStatus());
    }

    @Test
    void aClusterHoldsOneArgoCdCapability() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, argoCdRequest("first"));

        AwsException e = assertThrows(AwsException.class,
                () -> fixture.service.create(fixture.cluster, argoCdRequest("second")));

        assertEquals("ResourceLimitExceededException", e.getErrorCode());
    }

    @Test
    void theSameClientRequestTokenRepeatsACreateAndAChangedOneIsRefused() {
        Fixture fixture = fixture();
        CreateCapabilityRequest first = new CreateCapabilityRequest("argocd", "token-1", "ARGOCD", ROLE,
                argoCdConfiguration(), Map.of("team", "a"), "RETAIN");
        Capability created = fixture.service.create(fixture.cluster, first);

        Capability repeated = fixture.service.create(fixture.cluster, first);

        assertEquals(created.arn(), repeated.arn());
        assertEquals(1, fixture.pending.size());
        AwsException changed = assertThrows(AwsException.class, () -> fixture.service.create(fixture.cluster,
                new CreateCapabilityRequest("argocd", "token-1", "ARGOCD", ROLE, argoCdConfiguration(),
                        Map.of("team", "b"), "RETAIN")));
        assertEquals("InvalidParameterException", changed.getErrorCode());
        assertEquals(EksAddonService.TOKEN_REUSED, changed.getMessage());
    }

    @Test
    void describeOfAnUnknownCapabilityIsNotFound() {
        Fixture fixture = fixture();

        AwsException e = assertThrows(AwsException.class, () -> fixture.service.describe(fixture.cluster, "nope"));

        assertEquals("ResourceNotFoundException", e.getErrorCode());
        assertEquals(404, e.getHttpStatus());
    }

    @Test
    void listSummarisesTheCapabilitiesByNameAndPages() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request("zeta", "KRO", null));
        fixture.service.create(fixture.cluster, request("alpha", "ACK", null));
        fixture.service.create(fixture.cluster, argoCdRequest("middle"));
        fixture.runPending();

        EksCapabilityService.CapabilitiesPage all = fixture.service.list(fixture.cluster, null, null);
        EksCapabilityService.CapabilitiesPage first = fixture.service.list(fixture.cluster, 2, null);
        EksCapabilityService.CapabilitiesPage second = fixture.service.list(fixture.cluster, 2, first.nextToken());

        assertEquals(List.of("alpha", "middle", "zeta"),
                all.capabilities().stream().map(c -> c.capabilityName()).toList());
        assertNull(all.nextToken());
        assertEquals("ACTIVE", all.capabilities().get(0).status());
        assertEquals("ACK", all.capabilities().get(0).type());
        assertNotNull(all.capabilities().get(0).version());
        assertEquals(List.of("alpha", "middle"), first.capabilities().stream().map(c -> c.capabilityName()).toList());
        assertNotNull(first.nextToken());
        assertEquals(List.of("zeta"), second.capabilities().stream().map(c -> c.capabilityName()).toList());
        assertNull(second.nextToken());
    }

    @Test
    void listIsPerCluster() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request("alpha", "ACK", null));
        Cluster other = cluster("other-cluster");

        assertEquals(List.of(), fixture.service.list(other, null, null).capabilities());
        assertEquals(1, fixture.service.list(fixture.cluster, null, null).capabilities().size());
    }

    @Test
    void updateChangesTheRoleAndRecordsASuccessfulUpdate() {
        Fixture fixture = fixture();
        String newRole = "arn:aws:iam::" + ACCOUNT + ":role/other-role";
        fixture.role("other-role", newRole);
        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.runPending();
        double before = fixture.service.describe(fixture.cluster, "argocd").modifiedAt();

        Update update = fixture.service.update(fixture.cluster, "argocd",
                new UpdateCapabilityRequest(newRole, null, null, null));

        assertEquals("Successful", update.status());
        assertEquals("CapabilityUpdate", update.type());
        assertEquals("RoleArn", update.params().get(0).type());
        assertEquals(newRole, update.params().get(0).value());
        Capability described = fixture.service.describe(fixture.cluster, "argocd");
        assertEquals(newRole, described.roleArn());
        assertEquals("ACTIVE", described.status());
        assertTrue(described.modifiedAt() >= before);
        assertEquals(update, fixture.service.describeUpdate(fixture.cluster, update.id(), "argocd"));
        assertEquals(List.of(update.id()),
                fixture.service.listUpdateIds(fixture.cluster, "argocd", null, null).items());
    }

    @Test
    void updateAddsReplacesAndRemovesRoleMappingsAndSetsNetworkAccess() {
        Fixture fixture = fixture();
        CapabilityConfiguration.RoleMapping admin = mapping("ADMIN", identity("g-admin", "SSO_GROUP"),
                identity("u-admin", "SSO_USER"));
        fixture.service.create(fixture.cluster, request("argocd", "ARGOCD", withMappings(admin)));
        fixture.runPending();

        fixture.service.update(fixture.cluster, "argocd", new UpdateCapabilityRequest(null,
                new UpdateCapabilityRequest.Configuration(new UpdateCapabilityRequest.ArgoCd(
                        new UpdateCapabilityRequest.RoleMappings(
                                List.of(mapping("VIEWER", identity("g-view", "SSO_GROUP"))),
                                List.of(mapping("ADMIN", identity("u-admin", "SSO_USER")))),
                        new CapabilityConfiguration.NetworkAccess(List.of("vpce-0123")))), null, null));

        CapabilityConfiguration.ArgoCd argo = fixture.service.describe(fixture.cluster, "argocd")
                .configuration().argoCd();
        assertEquals(List.of("ADMIN", "VIEWER"), argo.rbacRoleMappings().stream().map(m -> m.role()).toList());
        assertEquals(List.of(identity("g-admin", "SSO_GROUP")), argo.rbacRoleMappings().get(0).identities());
        assertEquals(List.of(identity("g-view", "SSO_GROUP")), argo.rbacRoleMappings().get(1).identities());
        assertEquals(List.of("vpce-0123"), argo.networkAccess().vpceIds());

        fixture.service.update(fixture.cluster, "argocd", new UpdateCapabilityRequest(null,
                new UpdateCapabilityRequest.Configuration(new UpdateCapabilityRequest.ArgoCd(
                        new UpdateCapabilityRequest.RoleMappings(
                                List.of(mapping("ADMIN", identity("g-new", "SSO_GROUP"))),
                                List.of(mapping("VIEWER", identity("g-view", "SSO_GROUP")))), null)), null, null));

        argo = fixture.service.describe(fixture.cluster, "argocd").configuration().argoCd();
        assertEquals(List.of("ADMIN"), argo.rbacRoleMappings().stream().map(m -> m.role()).toList());
        assertEquals(List.of(identity("g-new", "SSO_GROUP")), argo.rbacRoleMappings().get(0).identities());
        assertEquals(List.of("vpce-0123"), argo.networkAccess().vpceIds());
    }

    @Test
    void updateRefusesAnUnknownCapabilityABadRoleAndAConfigurationOfAnotherType() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request("ack", "ACK", null));
        fixture.runPending();

        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, () -> fixture.service
                .update(fixture.cluster, "nope", new UpdateCapabilityRequest(null, null, null, null))).getErrorCode());
        assertEquals("InvalidParameterException", assertThrows(AwsException.class, () -> fixture.service
                .update(fixture.cluster, "ack", new UpdateCapabilityRequest("nope", null, null, null))).getErrorCode());
        assertEquals("InvalidParameterException", assertThrows(AwsException.class, () -> fixture.service
                .update(fixture.cluster, "ack", new UpdateCapabilityRequest(null,
                        new UpdateCapabilityRequest.Configuration(new UpdateCapabilityRequest.ArgoCd(null, null)),
                        null, null))).getErrorCode());
        assertEquals("InvalidParameterException", assertThrows(AwsException.class, () -> fixture.service
                .update(fixture.cluster, "ack", new UpdateCapabilityRequest(null, null, null, "DELETE")))
                .getErrorCode());
    }

    @Test
    void updateOfACapabilityStillCreatingIsRefusedAsInUse() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request("ack", "ACK", null));

        AwsException e = assertThrows(AwsException.class, () -> fixture.service.update(fixture.cluster, "ack",
                new UpdateCapabilityRequest(null, null, null, null)));

        assertEquals("ResourceInUseException", e.getErrorCode());
    }

    @Test
    void describeUpdateOfAnotherCapabilityOrAnUnknownUpdateIsNotFound() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request("ack", "ACK", null));
        fixture.service.create(fixture.cluster, request("kro", "KRO", null));
        fixture.runPending();
        Update update = fixture.service.update(fixture.cluster, "ack",
                new UpdateCapabilityRequest(null, null, null, "RETAIN"));

        assertEquals(404, assertThrows(AwsException.class,
                () -> fixture.service.describeUpdate(fixture.cluster, update.id(), "kro")).getHttpStatus());
        assertEquals(404, assertThrows(AwsException.class,
                () -> fixture.service.describeUpdate(fixture.cluster, "unknown", "ack")).getHttpStatus());
        assertEquals(List.of(), fixture.service.listUpdateIds(fixture.cluster, "kro", null, null).items());
    }

    @Test
    void deleteAnswersDeletingAndRemovesTheCapabilityKeepingItsArnForAuthorization() {
        Fixture fixture = fixture();
        Capability created = fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.runPending();

        Capability deleted = fixture.service.delete(fixture.cluster, "argocd");

        assertEquals("DELETING", deleted.status());
        assertEquals(created.arn(), deleted.arn());
        assertEquals(404, assertThrows(AwsException.class,
                () -> fixture.service.describe(fixture.cluster, "argocd")).getHttpStatus());
        assertEquals(404, assertThrows(AwsException.class,
                () -> fixture.service.delete(fixture.cluster, "argocd")).getHttpStatus());
        assertEquals(Optional.of(created.arn()), fixture.service.authorizationArn(fixture.cluster, "argocd"));
        assertEquals(Optional.empty(), fixture.service.authorizationArn(fixture.cluster, "never-existed"));
        assertFalse(fixture.service.hasCapability(fixture.cluster, "argocd"));
    }

    @Test
    void deleteLeavesTheClusterSideAlone() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.runPending();

        fixture.service.delete(fixture.cluster, "argocd");

        // RETAIN is the only policy: the CRDs, the namespace and the objects are never removed, so the one
        // thing the emulation did with the cluster is the install.
        verify(fixture.argoCd, times(1)).install(fixture.cluster, "argocd");
        verify(fixture.argoCd, never()).webhookSecret(any(), anyString());
    }

    @Test
    void aDeletedNameCanBeCreatedAgain() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.runPending();
        fixture.service.delete(fixture.cluster, "argocd");

        Capability again = fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.runPending();

        assertEquals("CREATING", again.status());
        assertEquals("ACTIVE", fixture.service.describe(fixture.cluster, "argocd").status());
    }

    @Test
    void tagsAreStoredReadAndChangedByArn() {
        Fixture fixture = fixture();
        Capability created = fixture.service.create(fixture.cluster, new CreateCapabilityRequest("argocd", null,
                "ARGOCD", ROLE, argoCdConfiguration(), Map.of("env", "test"), "RETAIN"));
        assertEquals(Map.of("env", "test"), created.tags());

        Optional<Map<String, String>> tagged = fixture.service.retag(fixture.cluster, "argocd", created.arn(), t -> {
            Map<String, String> next = new HashMap<>(t);
            next.put("team", "platform");
            return next;
        });
        Optional<Map<String, String>> untagged = fixture.service.retag(fixture.cluster, "argocd", created.arn(), t -> {
            Map<String, String> next = new HashMap<>(t);
            next.remove("env");
            return next;
        });

        assertEquals(Optional.of(Map.of("env", "test", "team", "platform")), tagged);
        assertEquals(Optional.of(Map.of("team", "platform")), untagged);
        assertEquals(Map.of("team", "platform"), fixture.service.describe(fixture.cluster, "argocd").tags());
        assertEquals(Optional.of(Map.of("team", "platform")),
                fixture.service.tagsInAccount(ACCOUNT, fixture.cluster, "argocd", created.arn()));
    }

    @Test
    void tagsOfAnotherArnOrAnotherNameAreNotFound() {
        Fixture fixture = fixture();
        Capability created = fixture.service.create(fixture.cluster, argoCdRequest("argocd"));

        assertEquals(Optional.empty(), fixture.service.retag(fixture.cluster, "argocd",
                created.arn() + "x", t -> t));
        assertEquals(Optional.empty(), fixture.service.retag(fixture.cluster, "other", created.arn(), t -> t));
        assertEquals(Optional.empty(), fixture.service.tagsInAccount(ACCOUNT, fixture.cluster, "argocd",
                created.arn() + "x"));
    }

    @Test
    void createRejectsInvalidTags() {
        Fixture fixture = fixture();

        assertInvalid(fixture, new CreateCapabilityRequest("c", null, "ACK", ROLE, null,
                Map.of("k".repeat(129), "v"), "RETAIN"), "Invalid tag key");
        assertInvalid(fixture, new CreateCapabilityRequest("c", null, "ACK", ROLE, null,
                Map.of("k", "v".repeat(257)), "RETAIN"), "Invalid tag value");
    }

    @Test
    void theWebhookTargetNamesTheClusterAndNamespaceOfAnArgoCdCapabilityOnly() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.service.create(fixture.cluster, request("ack", "ACK", null));
        String id = argoCdId(fixture);

        Optional<EksCapabilityService.WebhookTarget> target = fixture.service.webhookTarget(id);

        assertEquals(Optional.of(new EksCapabilityService.WebhookTarget(ACCOUNT, "us-east-1", "test-cluster",
                "argocd")), target);
        assertEquals(Optional.empty(), fixture.service.webhookTarget("unknown-id"));
        fixture.service.delete(fixture.cluster, "argocd");
        assertEquals(Optional.empty(), fixture.service.webhookTarget(id));
    }

    @Test
    void deletingAClusterDropsItsCapabilities() {
        Fixture fixture = fixture();
        Capability created = fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.runPending();
        Update update = fixture.service.update(fixture.cluster, "argocd",
                new UpdateCapabilityRequest(null, null, null, "RETAIN"));

        fixture.service.deleteClusterCapabilities(fixture.cluster);

        assertEquals(List.of(), fixture.service.list(fixture.cluster, null, null).capabilities());
        assertEquals(Optional.empty(), fixture.service.authorizationArn(fixture.cluster, "argocd"));
        assertEquals(404, assertThrows(AwsException.class,
                () -> fixture.service.describeUpdate(fixture.cluster, update.id(), "argocd")).getHttpStatus());
        assertNotNull(created);
    }

    @Test
    void restoreFinishesACreatingCapabilityAndAppliesTheClusterSideOfAnActiveOneAgain() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.pending.clear();

        fixture.service.restore((account, region, name) -> {
            assertEquals(ACCOUNT, account);
            assertEquals("us-east-1", region);
            return Optional.of(fixture.cluster);
        });
        fixture.runPending();

        assertEquals("ACTIVE", fixture.service.describe(fixture.cluster, "argocd").status());
        verify(fixture.argoCd).install(fixture.cluster, "argocd");

        fixture.service.restore((account, region, name) -> Optional.of(fixture.cluster));
        fixture.runPending();

        assertEquals("ACTIVE", fixture.service.describe(fixture.cluster, "argocd").status());
        verify(fixture.argoCd, times(2)).install(fixture.cluster, "argocd");
    }

    @Test
    void restoreLeavesACapabilityWhoseClusterIsGone() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.pending.clear();

        fixture.service.restore((account, region, name) -> Optional.empty());
        fixture.runPending();

        assertEquals("CREATING", fixture.service.describe(fixture.cluster, "argocd").status());
    }

    @Test
    void anAckConfigurationRoundTripsAndUpdatesAsTheModelSays() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request("ack", "ACK", new CapabilityConfiguration(null,
                new CapabilityConfiguration.Ack(true, List.of("s3", "iam")))));
        fixture.runPending();

        assertEquals(new CapabilityConfiguration.Ack(true, List.of("s3", "iam")),
                fixture.service.describe(fixture.cluster, "ack").configuration().ack());

        Update left = fixture.service.update(fixture.cluster, "ack", ackUpdate(new CapabilityConfiguration.Ack(
                false, null)));
        assertEquals(new CapabilityConfiguration.Ack(false, List.of("s3", "iam")),
                fixture.service.describe(fixture.cluster, "ack").configuration().ack());
        assertEquals("EnableCrossNamespace", left.params().get(0).type());

        fixture.service.update(fixture.cluster, "ack", ackUpdate(new CapabilityConfiguration.Ack(null, List.of("ec2"))));
        assertEquals(new CapabilityConfiguration.Ack(false, List.of("ec2")),
                fixture.service.describe(fixture.cluster, "ack").configuration().ack());
        fixture.service.update(fixture.cluster, "ack", ackUpdate(new CapabilityConfiguration.Ack(null, List.of())));
        assertEquals(List.of(), fixture.service.describe(fixture.cluster, "ack").configuration().ack()
                .disabledServices());
    }

    @Test
    void ackConfigurationIsCheckedAndOnlyForAckCapabilities() {
        Fixture fixture = fixture();

        assertInvalid(fixture, request("c", "ACK", new CapabilityConfiguration(null,
                new CapabilityConfiguration.Ack(null, List.of("S3")))), "must match ^[a-z][a-z0-9]*$");
        assertInvalid(fixture, request("c", "KRO", new CapabilityConfiguration(null,
                new CapabilityConfiguration.Ack(true, null))), "only valid for an ACK capability");
        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.runPending();
        assertEquals("InvalidParameterException", assertThrows(AwsException.class, () -> fixture.service.update(
                fixture.cluster, "argocd", ackUpdate(new CapabilityConfiguration.Ack(true, null)))).getErrorCode());
    }

    @Test
    void theArgoCdEndpointPrefixRoundTripsAndIsChecked() {
        Fixture fixture = fixture();
        assertInvalid(fixture, request("c", "ARGOCD", withPrefix("Bad_Prefix")), "endpointPrefix must match");
        assertInvalid(fixture, request("c", "ARGOCD", withPrefix("-lead")), "endpointPrefix must match");
        assertInvalid(fixture, request("c", "ARGOCD", withPrefix("a".repeat(51))), "at most 50");

        fixture.service.create(fixture.cluster, request("argocd", "ARGOCD", withPrefix("team-a1")));
        fixture.runPending();

        assertEquals("team-a1", fixture.service.describe(fixture.cluster, "argocd").configuration().argoCd()
                .endpointPrefix());
        fixture.service.update(fixture.cluster, "argocd", new UpdateCapabilityRequest(null, null, null, "RETAIN"));
        assertEquals("team-a1", fixture.service.describe(fixture.cluster, "argocd").configuration().argoCd()
                .endpointPrefix());
    }

    @Test
    void deletingACapabilityDropsItsUpdatesAndForgetsItsSecret() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.runPending();
        Update update = fixture.service.update(fixture.cluster, "argocd",
                new UpdateCapabilityRequest(null, null, null, "RETAIN"));

        fixture.service.delete(fixture.cluster, "argocd");
        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.runPending();

        assertEquals(List.of(), fixture.service.listUpdateIds(fixture.cluster, "argocd", null, null).items());
        assertEquals(404, assertThrows(AwsException.class,
                () -> fixture.service.describeUpdate(fixture.cluster, update.id(), "argocd")).getHttpStatus());
        verify(fixture.argoCd).forget(fixture.cluster, "argocd");
    }

    @Test
    void deletingAClusterForgetsTheSecretOfItsArgoCdCapability() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));

        fixture.service.deleteClusterCapabilities(fixture.cluster);

        verify(fixture.argoCd).forget(fixture.cluster, "argocd");
    }

    @Test
    void aCapabilityIsHeldOnlyByTheClusterItWasMadeOn() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        String id = argoCdId(fixture);
        Cluster recreated = cluster("test-cluster");
        recreated.setCreatedAt(Instant.parse("2026-12-02T12:00:00Z"));

        assertTrue(fixture.service.heldBy(fixture.cluster, id));
        assertFalse(fixture.service.heldBy(recreated, id));
        assertFalse(fixture.service.heldBy(fixture.cluster, "other-id"));
    }

    @Test
    void aStorageFailureWhileFinishingLeavesTheCapabilityCreateFailed() {
        InMemoryStorage<String, EksCapabilityService.StoredCapability> flaky = new InMemoryStorage<>() {
            private int puts;

            @Override
            public void put(String key, EksCapabilityService.StoredCapability value) {
                if (puts++ == 1) {
                    throw new IllegalStateException("disk full");
                }
                super.put(key, value);
            }
        };
        Fixture fixture = fixture(flaky);
        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));

        fixture.runPending();

        Capability described = fixture.service.describe(fixture.cluster, "argocd");
        assertEquals("CREATE_FAILED", described.status());
        assertTrue(described.health().issues().get(0).message().contains("disk full"));
    }

    @Test
    void restoreTriesACreateFailedCapabilityAgain() {
        Fixture fixture = fixture();
        doThrow(new IllegalStateException("unreachable")).doNothing().when(fixture.argoCd)
                .install(fixture.cluster, "argocd");
        fixture.service.create(fixture.cluster, argoCdRequest("argocd"));
        fixture.runPending();
        assertEquals("CREATE_FAILED", fixture.service.describe(fixture.cluster, "argocd").status());

        fixture.service.restore((account, region, name) -> Optional.of(fixture.cluster));
        fixture.runPending();

        Capability described = fixture.service.describe(fixture.cluster, "argocd");
        assertEquals("ACTIVE", described.status());
        assertEquals(List.of(), described.health().issues());
    }

    @Test
    void createMakesAStandardAccessEntryForTheRoleBeforeTheCapabilityIsActive() {
        Fixture fixture = fixture();

        fixture.service.create(fixture.cluster, request("ack", "ACK", null));

        assertEquals(Set.of(ROLE), fixture.entries);
        verify(fixture.accessEntries).create(fixture.cluster,
                new CreateAccessEntryRequest(ROLE, "STANDARD", null, null, null, null));
        assertEquals("CREATING", fixture.service.describe(fixture.cluster, "ack").status());
    }

    @Test
    void anExistingAccessEntryIsLeftAloneAndSurvivesTheCapability() {
        Fixture fixture = fixture();
        fixture.entries.add(ROLE);

        fixture.service.create(fixture.cluster, request("ack", "ACK", null));
        fixture.runPending();
        fixture.service.delete(fixture.cluster, "ack");

        verify(fixture.accessEntries, never()).create(any(), any());
        verify(fixture.accessEntries, never()).delete(any(), anyString());
        assertEquals(Set.of(ROLE), fixture.entries);
    }

    @Test
    void deletingTheCapabilityRemovesTheEntryItMade() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request("ack", "ACK", null));
        fixture.runPending();

        fixture.service.delete(fixture.cluster, "ack");

        assertEquals(Set.of(), fixture.entries);
    }

    @Test
    void anotherCapabilityOfTheSameRoleKeepsTheEntryAndTakesOverRemovingIt() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, request("ack", "ACK", null));
        fixture.service.create(fixture.cluster, request("kro", "KRO", null));
        fixture.runPending();

        fixture.service.delete(fixture.cluster, "ack");
        assertEquals(Set.of(ROLE), fixture.entries);

        fixture.service.delete(fixture.cluster, "kro");
        assertEquals(Set.of(), fixture.entries);
    }

    @Test
    void aClusterThatTakesNoAccessEntriesGetsNone() {
        Fixture fixture = fixture();
        when(fixture.accessEntries.usesAccessEntries(any())).thenReturn(false);

        fixture.service.create(fixture.cluster, request("ack", "ACK", null));
        fixture.runPending();
        fixture.service.delete(fixture.cluster, "ack");

        verify(fixture.accessEntries, never()).create(any(), any());
        verify(fixture.accessEntries, never()).delete(any(), anyString());
    }

    @Test
    void changingTheRoleMovesTheEntryItMade() {
        Fixture fixture = fixture();
        String newRole = "arn:aws:iam::" + ACCOUNT + ":role/other-role";
        fixture.role("other-role", newRole);
        fixture.service.create(fixture.cluster, request("ack", "ACK", null));
        fixture.runPending();

        fixture.service.update(fixture.cluster, "ack", new UpdateCapabilityRequest(newRole, null, null, null));
        assertEquals(Set.of(newRole), fixture.entries);

        fixture.service.delete(fixture.cluster, "ack");
        assertEquals(Set.of(), fixture.entries);
    }

    @Test
    void changingToARoleThatAlreadyHasAnEntryLeavesItAlone() {
        Fixture fixture = fixture();
        String newRole = "arn:aws:iam::" + ACCOUNT + ":role/other-role";
        fixture.role("other-role", newRole);
        fixture.entries.add(newRole);
        fixture.service.create(fixture.cluster, request("ack", "ACK", null));
        fixture.runPending();

        fixture.service.update(fixture.cluster, "ack", new UpdateCapabilityRequest(newRole, null, null, null));
        assertEquals(Set.of(newRole), fixture.entries);

        fixture.service.delete(fixture.cluster, "ack");
        assertEquals(Set.of(newRole), fixture.entries);
    }

    @Test
    void changingTheRoleKeepsTheOldEntryWhileAnotherCapabilityUsesIt() {
        Fixture fixture = fixture();
        String newRole = "arn:aws:iam::" + ACCOUNT + ":role/other-role";
        fixture.role("other-role", newRole);
        fixture.service.create(fixture.cluster, request("ack", "ACK", null));
        fixture.service.create(fixture.cluster, request("kro", "KRO", null));
        fixture.runPending();

        fixture.service.update(fixture.cluster, "ack", new UpdateCapabilityRequest(newRole, null, null, null));

        assertEquals(Set.of(ROLE, newRole), fixture.entries);
        fixture.service.delete(fixture.cluster, "kro");
        assertEquals(Set.of(newRole), fixture.entries);
    }

    private static UpdateCapabilityRequest ackUpdate(CapabilityConfiguration.Ack ack) {
        return new UpdateCapabilityRequest(null, new UpdateCapabilityRequest.Configuration(null, ack), null, null);
    }

    private static CapabilityConfiguration withPrefix(String prefix) {
        return new CapabilityConfiguration(new CapabilityConfiguration.ArgoCd(null,
                new CapabilityConfiguration.AwsIdc(IDC, null, null), null, null, null, prefix));
    }

    private static String argoCdId(Fixture fixture) {
        String arn = fixture.service.describe(fixture.cluster, "argocd").arn();
        return arn.substring(arn.lastIndexOf('/') + 1);
    }

    private static void assertInvalid(Fixture fixture, CreateCapabilityRequest request, String message) {
        AwsException e = assertThrows(AwsException.class, () -> fixture.service.create(fixture.cluster, request));
        assertEquals("InvalidParameterException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertTrue(e.getMessage().contains(message), e.getMessage());
    }

    private static CreateCapabilityRequest argoCdRequest(String name) {
        return request(name, "ARGOCD", argoCdConfiguration());
    }

    private static CreateCapabilityRequest request(String name, String type, CapabilityConfiguration configuration) {
        return new CreateCapabilityRequest(name, null, type, ROLE, configuration, null, "RETAIN");
    }

    private static CapabilityConfiguration argoCdConfiguration() {
        return withMappings(mapping("ADMIN", identity("g-1", "SSO_GROUP")));
    }

    private static CapabilityConfiguration withIdc(String idcInstanceArn) {
        return new CapabilityConfiguration(new CapabilityConfiguration.ArgoCd(null,
                new CapabilityConfiguration.AwsIdc(idcInstanceArn, null, null), null, null, null));
    }

    private static CapabilityConfiguration withMappings(CapabilityConfiguration.RoleMapping... mappings) {
        return new CapabilityConfiguration(new CapabilityConfiguration.ArgoCd(null,
                new CapabilityConfiguration.AwsIdc(IDC, null, null), List.of(mappings), null, null));
    }

    private static CapabilityConfiguration.RoleMapping mapping(String role,
                                                              CapabilityConfiguration.Identity... identities) {
        return new CapabilityConfiguration.RoleMapping(role, List.of(identities));
    }

    private static CapabilityConfiguration.Identity identity(String id, String type) {
        return new CapabilityConfiguration.Identity(id, type);
    }

    private static Cluster cluster(String name) {
        Cluster cluster = new Cluster();
        cluster.setName(name);
        cluster.setArn("arn:aws:eks:us-east-1:" + ACCOUNT + ":cluster/" + name);
        cluster.setCreatedAt(Instant.parse("2026-12-01T12:00:00Z"));
        cluster.setStatus(ClusterStatus.ACTIVE);
        cluster.setContainerId("container-" + name);
        return cluster;
    }

    private static Fixture fixture() {
        return fixture(new InMemoryStorage<>());
    }

    private static Fixture fixture(InMemoryStorage<String, EksCapabilityService.StoredCapability> capabilities) {
        IamService iam = mock(IamService.class);
        IamRole role = new IamRole("AROA-argocd", "AmazonEKSCapabilityArgoCDRole", "/", ROLE, "{}");
        when(iam.findRole(ACCOUNT, "AmazonEKSCapabilityArgoCDRole")).thenReturn(Optional.of(role));
        EksArgoCdEmulation argoCd = mock(EksArgoCdEmulation.class);
        when(argoCd.hasKubernetes(any())).thenReturn(true);
        Set<String> entries = new HashSet<>();
        EksAccessEntryService accessEntries = mock(EksAccessEntryService.class);
        when(accessEntries.usesAccessEntries(any())).thenReturn(true);
        when(accessEntries.exists(any(), anyString())).thenAnswer(call -> entries.contains(call.<String>getArgument(1)));
        when(accessEntries.create(any(), any())).thenAnswer(call -> {
            entries.add(call.<CreateAccessEntryRequest>getArgument(1).principalArn());
            return null;
        });
        doAnswer(call -> entries.remove(call.<String>getArgument(1))).when(accessEntries).delete(any(), anyString());
        List<Runnable> pending = new ArrayList<>();
        Executor queued = pending::add;
        EksCapabilityService service = new EksCapabilityService(capabilities, new InMemoryStorage<>(),
                new InMemoryStorage<>(), iam, argoCd, accessEntries, () -> BASE_URL, queued);
        return new Fixture(cluster("test-cluster"), iam, argoCd, service, pending, entries, accessEntries);
    }

    private record Fixture(Cluster cluster, IamService iam, EksArgoCdEmulation argoCd, EksCapabilityService service,
                           List<Runnable> pending, Set<String> entries, EksAccessEntryService accessEntries) {

        /** Runs what the service handed its executor, as the background thread would have. */
        void runPending() {
            List<Runnable> tasks = new ArrayList<>(pending);
            pending.clear();
            tasks.forEach(Runnable::run);
        }

        void role(String name, String arn) {
            when(iam.findRole(ACCOUNT, name)).thenReturn(Optional.of(new IamRole("AROA-" + name, name, "/", arn, "{}")));
        }
    }
}
