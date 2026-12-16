package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpnConnection;
import io.floci.aws.services.ec2.model.VpnConnection.Tunnel;
import io.floci.aws.services.ec2.model.VpnGateway;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.MutableClock;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Ec2VpnServiceTest {

    private static final String REGION = "us-east-1";
    private static final Predicate<VpnGateway> ANY_GATEWAY = gateway -> true;
    private static final Predicate<VpnConnection> ANY_CONNECTION = connection -> true;

    private Ec2Service ec2;
    private MutableClock clock;
    private Ec2CustomerGatewayService customerGateways;
    private Ec2VpnService service;
    private String customerGatewayId;
    private String vpcId;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ec2 = Ec2ServiceFixtures.mockModeService();
        clock = new MutableClock();
        Instance<Ec2CustomerGatewayUsage> usages = mock(Instance.class);
        when(usages.stream()).thenAnswer(invocation -> Stream.of(service));
        customerGateways = new Ec2CustomerGatewayService(new InMemoryStorage<>(), ec2, usages);
        service = new Ec2VpnService(new InMemoryStorage<>(), new InMemoryStorage<>(), ec2, customerGateways, clock);
        customerGatewayId = customerGateways.create(REGION, new Ec2CustomerGatewayService.CreateRequest(
                "ipsec.1", "203.0.113.12", 65000, null, null, null), List.of()).customerGatewayId();
        vpcId = ec2.createVpc(REGION, "10.60.0.0/16", false).getVpcId();
    }

    // ─── Gateways ──────────────────────────────────────────────────────────────

    @Test
    void aGatewayIsCreatedAvailableWithTheDefaultAsn() {
        VpnGateway created = gateway();

        assertTrue(created.vpnGatewayId().matches("vgw-[0-9a-f]{17}"), created.vpnGatewayId());
        assertEquals("available", created.state());
        assertEquals("ipsec.1", created.type());
        assertEquals(64512L, created.amazonSideAsn());
        assertEquals(List.of(), created.attachments());
        assertEquals(List.of(created), service.describeGateways(REGION, List.of(), ANY_GATEWAY));
    }

    @Test
    void aGatewayTakesAnAsnAndAZoneAndTags() {
        VpnGateway created = service.createGateway(REGION,
                new Ec2VpnService.CreateGatewayRequest("ipsec.1", 4_200_000_001L, "us-east-1b"),
                List.of(new Tag("Name", "edge")));

        assertEquals(4_200_000_001L, created.amazonSideAsn());
        assertEquals("us-east-1b", created.availabilityZone());
        assertEquals("edge", ec2.resourceTags(REGION, created.vpnGatewayId()).getFirst().getValue());
    }

    @Test
    void aGatewayRequestIsValidated() {
        assertError("MissingParameter", () -> service.createGateway(REGION,
                new Ec2VpnService.CreateGatewayRequest(null, null, null), List.of()));
        assertError("InvalidParameterValue", () -> service.createGateway(REGION,
                new Ec2VpnService.CreateGatewayRequest("ipsec.2", null, null), List.of()));
        assertError("InvalidParameterValue", () -> service.createGateway(REGION,
                new Ec2VpnService.CreateGatewayRequest("ipsec.1", 64000L, null), List.of()));
        assertError("InvalidParameterValue", () -> service.createGateway(REGION,
                new Ec2VpnService.CreateGatewayRequest("ipsec.1", null, "eu-west-1a"), List.of()));
    }

    @Test
    void attachingMakesTheAttachmentAttachedAndIsIdempotent() {
        VpnGateway created = gateway();

        assertEquals(new VpnGateway.Attachment(vpcId, "attached"), service.attachGateway(REGION,
                created.vpnGatewayId(), vpcId));
        assertEquals(new VpnGateway.Attachment(vpcId, "attached"), service.attachGateway(REGION,
                created.vpnGatewayId(), vpcId));
        VpnGateway described = service.describeGateways(REGION, List.of(created.vpnGatewayId()), ANY_GATEWAY)
                .getFirst();
        assertEquals(List.of(new VpnGateway.Attachment(vpcId, "attached")), described.attachments());
        assertTrue(service.hasVpcDependency(REGION, vpcId));
    }

    @Test
    void aGatewayAttachesToOneVpcAndAVpcTakesOneGateway() {
        VpnGateway first = gateway();
        VpnGateway second = gateway();
        String otherVpc = ec2.createVpc(REGION, "10.61.0.0/16", false).getVpcId();
        service.attachGateway(REGION, first.vpnGatewayId(), vpcId);

        assertError("VpnGatewayAttachmentLimitExceeded",
                () -> service.attachGateway(REGION, first.vpnGatewayId(), otherVpc));
        assertError("InvalidVpcState", () -> service.attachGateway(REGION, second.vpnGatewayId(), vpcId));
        assertError("InvalidVpcID.NotFound",
                () -> service.attachGateway(REGION, second.vpnGatewayId(), "vpc-0123456789abcdef0"));
        assertError("InvalidVpnGatewayID.NotFound",
                () -> service.attachGateway(REGION, "vgw-0123456789abcdef0", otherVpc));
    }

    @Test
    void aDetachedAttachmentIsReportedOnceThenDropped() {
        VpnGateway created = gateway();
        service.attachGateway(REGION, created.vpnGatewayId(), vpcId);

        service.detachGateway(REGION, created.vpnGatewayId(), vpcId);

        assertFalse(service.hasVpcDependency(REGION, vpcId));
        assertEquals(List.of(new VpnGateway.Attachment(vpcId, "detached")),
                service.describeGateways(REGION, List.of(created.vpnGatewayId()), ANY_GATEWAY).getFirst()
                        .attachments());
        assertEquals(List.of(), service.describeGateways(REGION, List.of(created.vpnGatewayId()), ANY_GATEWAY)
                .getFirst().attachments());
    }

    @Test
    void detachingWhatIsNotAttachedFails() {
        VpnGateway created = gateway();
        String otherVpc = ec2.createVpc(REGION, "10.61.0.0/16", false).getVpcId();
        service.attachGateway(REGION, created.vpnGatewayId(), vpcId);

        assertError("InvalidVpnGatewayAttachment.NotFound",
                () -> service.detachGateway(REGION, created.vpnGatewayId(), otherVpc));
        service.detachGateway(REGION, created.vpnGatewayId(), vpcId);
        assertError("InvalidVpnGatewayAttachment.NotFound",
                () -> service.detachGateway(REGION, created.vpnGatewayId(), vpcId));
    }

    @Test
    void aDetachedGatewayCanBeAttachedToAnotherVpc() {
        VpnGateway created = gateway();
        String otherVpc = ec2.createVpc(REGION, "10.61.0.0/16", false).getVpcId();
        service.attachGateway(REGION, created.vpnGatewayId(), vpcId);
        service.detachGateway(REGION, created.vpnGatewayId(), vpcId);

        service.attachGateway(REGION, created.vpnGatewayId(), otherVpc);

        assertEquals(List.of(new VpnGateway.Attachment(otherVpc, "attached")),
                service.describeGateways(REGION, List.of(created.vpnGatewayId()), ANY_GATEWAY).getFirst()
                        .attachments());
    }

    @Test
    void aGatewayIsDeletedOnlyWhenDetachedAndUnused() {
        VpnGateway created = gateway();
        service.attachGateway(REGION, created.vpnGatewayId(), vpcId);
        assertError("IncorrectState", () -> service.deleteGateway(REGION, created.vpnGatewayId()));
        service.detachGateway(REGION, created.vpnGatewayId(), vpcId);

        VpnConnection connection = connection(created.vpnGatewayId());
        assertError("DependencyViolation", () -> service.deleteGateway(REGION, created.vpnGatewayId()));
        service.deleteConnection(REGION, connection.vpnConnectionId());

        service.deleteGateway(REGION, created.vpnGatewayId());
        VpnGateway deleted = service.describeGateways(REGION, List.of(created.vpnGatewayId()), ANY_GATEWAY)
                .getFirst();
        assertEquals("deleted", deleted.state());
        assertEquals(List.of(), deleted.attachments());
        service.deleteGateway(REGION, created.vpnGatewayId());
        assertError("InvalidVpnGatewayID.NotFound", () -> service.requireResource(REGION, created.vpnGatewayId()));
    }

    @Test
    void aDeletedGatewayIsKeptForAnHourAndThenForgotten() {
        VpnGateway created = gateway();
        service.deleteGateway(REGION, created.vpnGatewayId());

        clock.advance(Duration.ofMinutes(59));
        assertEquals(1, service.describeGateways(REGION, List.of(), ANY_GATEWAY).size());
        clock.advance(Duration.ofMinutes(2));
        assertEquals(List.of(), service.describeGateways(REGION, List.of(), ANY_GATEWAY));
        assertError("InvalidVpnGatewayID.NotFound",
                () -> service.describeGateways(REGION, List.of(created.vpnGatewayId()), ANY_GATEWAY));
    }

    @Test
    void gatewaysAreScopedToTheirRegion() {
        gateway();

        assertEquals(List.of(), service.describeGateways("eu-west-1", List.of(), ANY_GATEWAY));
    }

    @Test
    void aRouteMayNameAnAttachedGatewayOfItsOwnVpc() {
        VpnGateway created = gateway();
        String routeTableId = ec2.createRouteTable(REGION, vpcId, false).getRouteTableId();

        assertError("InvalidGatewayID.NotFound",
                () -> service.requireRoutable(REGION, vpcId, routeTableId, "vgw-0123456789abcdef0"));
        AwsException detached = assertThrows(AwsException.class,
                () -> service.requireRoutable(REGION, vpcId, routeTableId, created.vpnGatewayId()));
        assertEquals("InvalidParameterValue", detached.getErrorCode());
        assertTrue(detached.getMessage().contains("belong to different networks"), detached.getMessage());

        service.attachGateway(REGION, created.vpnGatewayId(), vpcId);
        service.requireRoutable(REGION, vpcId, routeTableId, created.vpnGatewayId());
        assertTrue(service.handlesGateway(created.vpnGatewayId()));
        assertFalse(service.handlesGateway("igw-0123456789abcdef0"));
    }

    // ─── Connections ───────────────────────────────────────────────────────────

    @Test
    void aConnectionTakesAwsDefaults() {
        VpnGateway vgw = gateway();
        VpnConnection created = connection(vgw.vpnGatewayId());

        assertTrue(created.vpnConnectionId().matches("vpn-[0-9a-f]{17}"), created.vpnConnectionId());
        assertEquals("available", created.state());
        assertEquals(customerGatewayId, created.customerGatewayId());
        assertEquals(vgw.vpnGatewayId(), created.vpnGatewayId());
        assertFalse(created.options().staticRoutesOnly());
        assertFalse(created.options().enableAcceleration());
        assertEquals("0.0.0.0/0", created.options().localIpv4NetworkCidr());
        assertEquals("0.0.0.0/0", created.options().remoteIpv4NetworkCidr());
        assertEquals("ipv4", created.options().tunnelInsideIpVersion());
        assertEquals("PublicIpv4", created.options().outsideIpAddressType());
        assertEquals("standard", created.options().tunnelBandwidth());
        assertEquals(2, created.tunnels().size());
        for (Tunnel tunnel : created.tunnels()) {
            assertEquals(28800, tunnel.phase1LifetimeSeconds());
            assertEquals(3600, tunnel.phase2LifetimeSeconds());
            assertEquals(270, tunnel.rekeyMarginTimeSeconds());
            assertEquals(100, tunnel.rekeyFuzzPercentage());
            assertEquals(1024, tunnel.replayWindowSize());
            assertEquals(40, tunnel.dpdTimeoutSeconds());
            assertEquals("clear", tunnel.dpdTimeoutAction());
            assertEquals("add", tunnel.startupAction());
            assertEquals(List.of("ikev1", "ikev2"), tunnel.ikeVersions());
            assertEquals(List.of("AES128", "AES256", "AES128-GCM-16", "AES256-GCM-16"),
                    tunnel.phase1EncryptionAlgorithms());
            assertEquals(List.of("SHA1", "SHA2-256", "SHA2-384", "SHA2-512"), tunnel.phase2IntegrityAlgorithms());
            assertEquals(List.of(2, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24), tunnel.phase1DhGroupNumbers());
            assertEquals(List.of(2, 5, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24), tunnel.phase2DhGroupNumbers());
            assertFalse(tunnel.logEnabled());
            assertNull(tunnel.logGroupArn());
            assertTrue(tunnel.preSharedKey().matches("[A-Za-z][A-Za-z0-9._]{7,63}"), tunnel.preSharedKey());
        }
        assertEquals(created, service.describeConnections(REGION, List.of(created.vpnConnectionId()),
                ANY_CONNECTION).getFirst());
    }

    @Test
    void tunnelsGetDistinctPublicAndInsideAddressesPerConnection() {
        VpnGateway vgw = gateway();
        Set<String> outside = new HashSet<>();
        Set<String> inside = new HashSet<>();
        for (int i = 0; i < 20; i++) {
            VpnConnection created = connection(vgw.vpnGatewayId());
            Tunnel first = created.tunnels().get(0);
            Tunnel second = created.tunnels().get(1);
            assertTrue(first.outsideIpAddress().startsWith("192.0.2."), first.outsideIpAddress());
            assertTrue(second.outsideIpAddress().startsWith("198.51.100."), second.outsideIpAddress());
            assertTrue(first.outsideIpAddress().compareTo(second.outsideIpAddress()) < 0);
            assertTrue(outside.add(first.outsideIpAddress()) && outside.add(second.outsideIpAddress()));
            for (Tunnel tunnel : created.tunnels()) {
                assertTrue(tunnel.insideCidr().matches("169\\.254\\.(\\d+)\\.(\\d+)/30"), tunnel.insideCidr());
                int third = Integer.parseInt(tunnel.insideCidr().split("\\.")[2]);
                assertTrue(third >= 6, tunnel.insideCidr());
                assertNotEquals("169.254.169.252/30", tunnel.insideCidr());
                assertTrue(inside.add(tunnel.insideCidr()), "inside CIDR reused: " + tunnel.insideCidr());
            }
        }
    }

    @Test
    void everyTunnelOptionTheModuleSetsRoundTrips() {
        VpnGateway vgw = gateway();
        String arn1 = "arn:aws:logs:us-east-1:000000000000:log-group:/aws/vendedlogs/t-vpn-tunnel1-logs";
        String arn2 = "arn:aws:logs:us-east-1:000000000000:log-group:/aws/vendedlogs/t-vpn-tunnel2-logs";
        Ec2VpnService.TunnelSpec first = new Ec2VpnService.TunnelSpec(null, null, null, null, null, null, null, null,
                "restart", List.of("AES256"), List.of("AES256-GCM-16"), List.of("SHA2-512"), List.of("SHA2-256"),
                List.of(14, 20), List.of(5, 24), List.of("ikev2"), "start", true, arn1, "text", null);
        Ec2VpnService.TunnelSpec second = new Ec2VpnService.TunnelSpec("169.254.20.0/30", "Secret.key_12", 1800, 1200,
                300, 50, 512, 45, "none", null, null, List.of("SHA2-256", "SHA2-384"), null, null, null,
                List.of("ikev1", "ikev2"), null, true, arn2, null, true);
        VpnConnection created = service.createConnection(REGION, new Ec2VpnService.CreateConnectionRequest("ipsec.1",
                customerGatewayId, vgw.vpnGatewayId(), null, null, null, new Ec2VpnService.OptionsSpec(true, false,
                "172.22.0.0/24", "10.60.0.0/16", "ipv4", null, null, false, List.of(first, second))),
                List.of(new Tag("Name", "t")));

        assertTrue(created.options().staticRoutesOnly());
        assertEquals("172.22.0.0/24", created.options().localIpv4NetworkCidr());
        assertEquals("10.60.0.0/16", created.options().remoteIpv4NetworkCidr());
        Tunnel one = created.tunnels().get(0);
        assertEquals("restart", one.dpdTimeoutAction());
        assertEquals("start", one.startupAction());
        assertEquals(List.of("AES256"), one.phase1EncryptionAlgorithms());
        assertEquals(List.of("AES256-GCM-16"), one.phase2EncryptionAlgorithms());
        assertEquals(List.of("SHA2-512"), one.phase1IntegrityAlgorithms());
        assertEquals(List.of("SHA2-256"), one.phase2IntegrityAlgorithms());
        assertEquals(List.of(14, 20), one.phase1DhGroupNumbers());
        assertEquals(List.of(5, 24), one.phase2DhGroupNumbers());
        assertEquals(List.of("ikev2"), one.ikeVersions());
        assertTrue(one.logEnabled());
        assertEquals(arn1, one.logGroupArn());
        assertEquals("text", one.logOutputFormat());
        Tunnel two = created.tunnels().get(1);
        assertEquals("169.254.20.0/30", two.insideCidr());
        assertEquals("Secret.key_12", two.preSharedKey());
        assertEquals(1800, two.phase1LifetimeSeconds());
        assertEquals(1200, two.phase2LifetimeSeconds());
        assertEquals(300, two.rekeyMarginTimeSeconds());
        assertEquals(50, two.rekeyFuzzPercentage());
        assertEquals(512, two.replayWindowSize());
        assertEquals(45, two.dpdTimeoutSeconds());
        assertEquals("none", two.dpdTimeoutAction());
        assertEquals(List.of("SHA2-256", "SHA2-384"), two.phase1IntegrityAlgorithms());
        assertEquals(List.of("AES128", "AES256", "AES128-GCM-16", "AES256-GCM-16"), two.phase1EncryptionAlgorithms());
        assertEquals("json", two.logOutputFormat());
        assertTrue(two.enableTunnelLifecycleControl());
        assertEquals("t", ec2.resourceTags(REGION, created.vpnConnectionId()).getFirst().getValue());
    }

    @Test
    void theModelsExtraDhGroupsAreAllowedAndPhase2MustBeShorterThanPhase1() {
        VpnGateway vgw = gateway();
        Ec2VpnService.TunnelSpec groups = new Ec2VpnService.TunnelSpec(null, null, null, null, null, null, null, null,
                null, null, null, null, null, List.of(35), List.of(35, 36, 37), null, null, null, null, null, null);
        Tunnel tunnel = service.createConnection(REGION, new Ec2VpnService.CreateConnectionRequest("ipsec.1",
                customerGatewayId, vgw.vpnGatewayId(), null, null, null, options(false, List.of(groups))), List.of())
                .tunnels().getFirst();
        assertEquals(List.of(35), tunnel.phase1DhGroupNumbers());
        assertEquals(List.of(35, 36, 37), tunnel.phase2DhGroupNumbers());

        Ec2VpnService.TunnelSpec equalLifetimes = new Ec2VpnService.TunnelSpec(null, null, 3000, 3000, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        AwsException refused = assertThrows(AwsException.class, () -> service.createConnection(REGION,
                new Ec2VpnService.CreateConnectionRequest("ipsec.1", customerGatewayId, vgw.vpnGatewayId(), null,
                        null, null, options(false, List.of(equalLifetimes))), List.of()));
        assertEquals("InvalidParameterValue", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("must be less than the value for Phase1LifetimeSeconds"));
    }

    @Test
    void aDeletingConnectionNeverDescribedExpiresAnHourAfterTheDeleteRequest() {
        VpnConnection created = connection(gateway().vpnGatewayId());
        service.deleteConnection(REGION, created.vpnConnectionId());

        clock.advance(Duration.ofMinutes(61));

        assertEquals(List.of(), service.describeConnections(REGION, List.of(), ANY_CONNECTION));
        assertEquals(List.of(), service.describeConnections(REGION, List.of(), ANY_CONNECTION));
    }

    @Test
    void aConnectionNeedsExistingGatewaysAndASupportedTarget() {
        VpnGateway vgw = gateway();
        assertError("MissingParameter", () -> create(null, "ipsec.1", vgw.vpnGatewayId(), null));
        assertError("MissingParameter", () -> create(customerGatewayId, null, vgw.vpnGatewayId(), null));
        assertError("InvalidParameterValue", () -> create(customerGatewayId, "ipsec.2", vgw.vpnGatewayId(), null));
        assertError("InvalidCustomerGatewayID.NotFound",
                () -> create("cgw-0123456789abcdef0", "ipsec.1", vgw.vpnGatewayId(), null));
        assertError("InvalidVpnGatewayID.NotFound",
                () -> create(customerGatewayId, "ipsec.1", "vgw-0123456789abcdef0", null));
        AwsException transit = assertThrows(AwsException.class,
                () -> create(customerGatewayId, "ipsec.1", null, "tgw-0123456789abcdef0"));
        assertEquals("UnsupportedOperation", transit.getErrorCode());
        assertTrue(transit.getMessage().contains("transit gateway"), transit.getMessage());
        assertEquals(List.of(), service.describeConnections(REGION, List.of(), ANY_CONNECTION));
    }

    @Test
    void aDeletedCustomerGatewayIsNotFoundForAConnection() {
        String doomed = customerGateways.create(REGION, new Ec2CustomerGatewayService.CreateRequest("ipsec.1",
                "203.0.113.99", 65001, null, null, null), List.of()).customerGatewayId();
        customerGateways.delete(REGION, doomed);

        assertError("InvalidCustomerGatewayID.NotFound", () -> create(doomed, "ipsec.1", null, null));
    }

    @Test
    void invalidTunnelOptionsAreRefusedAndCreateNothing() {
        VpnGateway vgw = gateway();
        for (Ec2VpnService.TunnelSpec spec : List.of(
                tunnelSpec(null, "short"),
                tunnelSpec(null, "0startswithzero"),
                tunnelSpec(null, "has space in it"),
                tunnelSpec("169.254.1.0/30", null),
                tunnelSpec("169.254.20.0/29", null),
                tunnelSpec("169.254.169.252/30", null),
                tunnelSpec("10.0.0.0/30", null),
                tunnelSpec("169.254.20.1/30", null),
                new Ec2VpnService.TunnelSpec(null, null, 899, null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null),
                new Ec2VpnService.TunnelSpec(null, null, null, 3601, null, null, null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null),
                new Ec2VpnService.TunnelSpec(null, null, null, null, 1801, null, null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null),
                new Ec2VpnService.TunnelSpec(null, null, null, null, null, 101, null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null),
                new Ec2VpnService.TunnelSpec(null, null, null, null, null, null, 63, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null),
                new Ec2VpnService.TunnelSpec(null, null, null, null, null, null, null, 29, null, null, null, null,
                        null, null, null, null, null, null, null, null, null),
                new Ec2VpnService.TunnelSpec(null, null, null, null, null, null, null, null, "reboot", null, null,
                        null, null, null, null, null, null, null, null, null, null),
                new Ec2VpnService.TunnelSpec(null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, null, "launch", null, null, null, null),
                new Ec2VpnService.TunnelSpec(null, null, null, null, null, null, null, null, null, List.of("DES"),
                        null, null, null, null, null, null, null, null, null, null, null),
                new Ec2VpnService.TunnelSpec(null, null, null, null, null, null, null, null, null, null, null,
                        List.of("MD5"), null, null, null, null, null, null, null, null, null),
                new Ec2VpnService.TunnelSpec(null, null, null, null, null, null, null, null, null, null, null, null,
                        null, List.of(5), null, null, null, null, null, null, null),
                new Ec2VpnService.TunnelSpec(null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, List.of(3), null, null, null, null, null, null),
                new Ec2VpnService.TunnelSpec(null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, List.of("ikev3"), null, null, null, null, null),
                new Ec2VpnService.TunnelSpec(null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null, true, null, null, null),
                new Ec2VpnService.TunnelSpec(null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null, true, "not-an-arn", null, null),
                new Ec2VpnService.TunnelSpec(null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null, true, "arn:aws:logs:us-east-1:0:log-group:x", "xml", null))) {
            assertError("InvalidParameterValue", () -> service.createConnection(REGION,
                    new Ec2VpnService.CreateConnectionRequest("ipsec.1", customerGatewayId, vgw.vpnGatewayId(), null,
                            null, null, options(false, List.of(spec))), List.of()), spec.toString());
        }
        assertEquals(List.of(), service.describeConnections(REGION, List.of(), ANY_CONNECTION));
    }

    @Test
    void aConnectionRefusesThreeTunnelsTheSameInsideCidrTwiceAndOptionsItDoesNotSupport() {
        VpnGateway vgw = gateway();
        assertError("InvalidParameterValue", () -> service.createConnection(REGION,
                new Ec2VpnService.CreateConnectionRequest("ipsec.1", customerGatewayId, vgw.vpnGatewayId(), null,
                        null, null, options(false, List.of(Ec2VpnService.TunnelSpec.NONE, Ec2VpnService.TunnelSpec.NONE,
                        Ec2VpnService.TunnelSpec.NONE))), List.of()));
        assertError("InvalidParameterValue", () -> service.createConnection(REGION,
                new Ec2VpnService.CreateConnectionRequest("ipsec.1", customerGatewayId, vgw.vpnGatewayId(), null,
                        null, null, options(false, List.of(tunnelSpec("169.254.30.0/30", null),
                        tunnelSpec("169.254.30.0/30", null)))), List.of()));
        assertError("InvalidParameterValue", () -> service.createConnection(REGION,
                new Ec2VpnService.CreateConnectionRequest("ipsec.1", customerGatewayId, vgw.vpnGatewayId(), null,
                        null, null, new Ec2VpnService.OptionsSpec(null, true, null, null, null, null, null, false,
                        List.of())), List.of()));
        assertError("UnsupportedOperation", () -> service.createConnection(REGION,
                new Ec2VpnService.CreateConnectionRequest("ipsec.1", customerGatewayId, vgw.vpnGatewayId(), null,
                        null, null, new Ec2VpnService.OptionsSpec(null, null, null, null, "ipv6", null, null, false,
                        List.of())), List.of()));
        assertError("UnsupportedOperation", () -> service.createConnection(REGION,
                new Ec2VpnService.CreateConnectionRequest("ipsec.1", customerGatewayId, vgw.vpnGatewayId(), null,
                        null, "SecretsManager", Ec2VpnService.OptionsSpec.NONE), List.of()));
        assertEquals(List.of(), service.describeConnections(REGION, List.of(), ANY_CONNECTION));
    }

    @Test
    void aRefusedTagLeavesNoConnectionBehind() {
        VpnGateway vgw = gateway();
        List<Tag> tooMany = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            tooMany.add(new Tag("k" + i, "v"));
        }

        assertThrows(AwsException.class, () -> service.createConnection(REGION,
                new Ec2VpnService.CreateConnectionRequest("ipsec.1", customerGatewayId, vgw.vpnGatewayId(), null,
                        null, null, Ec2VpnService.OptionsSpec.NONE), tooMany));

        assertEquals(List.of(), service.describeConnections(REGION, List.of(), ANY_CONNECTION));
    }

    @Test
    void staticRoutesArePendingUntilTheNextReadThenAvailable() {
        VpnConnection created = staticConnection();

        service.createConnectionRoute(REGION, created.vpnConnectionId(), "172.23.1.0/24");
        service.createConnectionRoute(REGION, created.vpnConnectionId(), "172.23.2.9/24");

        VpnConnection first = describe(created);
        assertEquals(List.of("172.23.1.0/24=pending", "172.23.2.0/24=pending"), routes(first));
        VpnConnection second = describe(created);
        assertEquals(List.of("172.23.1.0/24=available", "172.23.2.0/24=available"), routes(second));
    }

    @Test
    void aStaticRouteNeedsAStaticConnectionAndAValidNewDestination() {
        VpnConnection dynamic = connection(gateway().vpnGatewayId());
        assertError("InvalidVpnConnection.InvalidType",
                () -> service.createConnectionRoute(REGION, dynamic.vpnConnectionId(), "172.23.1.0/24"));

        VpnConnection created = staticConnection();
        service.createConnectionRoute(REGION, created.vpnConnectionId(), "172.23.1.0/24");
        assertError("RouteAlreadyExists",
                () -> service.createConnectionRoute(REGION, created.vpnConnectionId(), "172.23.1.0/24"));
        assertError("InvalidParameterValue",
                () -> service.createConnectionRoute(REGION, created.vpnConnectionId(), "not-a-cidr"));
        assertError("InvalidParameterValue",
                () -> service.createConnectionRoute(REGION, created.vpnConnectionId(), "2001:db8::/32"));
        assertError("InvalidVpnConnectionID.NotFound",
                () -> service.createConnectionRoute(REGION, "vpn-0123456789abcdef0", "172.23.1.0/24"));
    }

    @Test
    void aDeletedStaticRouteIsDeletingForOneReadThenGone() {
        VpnConnection created = staticConnection();
        service.createConnectionRoute(REGION, created.vpnConnectionId(), "172.23.1.0/24");
        describe(created);

        service.deleteConnectionRoute(REGION, created.vpnConnectionId(), "172.23.1.0/24");
        assertEquals(List.of("172.23.1.0/24=deleting"), routes(describe(created)));
        assertEquals(List.of(), routes(describe(created)));
        assertError("InvalidRoute.NotFound",
                () -> service.deleteConnectionRoute(REGION, created.vpnConnectionId(), "172.23.1.0/24"));
        service.createConnectionRoute(REGION, created.vpnConnectionId(), "172.23.1.0/24");
    }

    @Test
    void aDeletedConnectionIsDeletingThenDeletedThenForgotten() {
        VpnConnection created = connection(gateway().vpnGatewayId());
        service.deleteConnection(REGION, created.vpnConnectionId());

        assertEquals("deleting", describe(created).state());
        assertEquals("deleted", describe(created).state());
        service.deleteConnection(REGION, created.vpnConnectionId());
        assertEquals("deleted", describe(created).state());
        assertError("InvalidVpnConnectionID.NotFound", () -> service.requireResource(REGION, created.vpnConnectionId()));
        assertError("InvalidVpnConnectionID.NotFound",
                () -> service.createConnectionRoute(REGION, created.vpnConnectionId(), "172.23.1.0/24"));

        clock.advance(Duration.ofMinutes(61));
        assertEquals(List.of(), service.describeConnections(REGION, List.of(), ANY_CONNECTION));
        assertError("InvalidVpnConnectionID.NotFound", () -> describe(created));
    }

    @Test
    void aCustomerGatewayInUseIsNotDeletedUntilItsConnectionsAre() {
        VpnConnection created = connection(gateway().vpnGatewayId());
        assertError("DependencyViolation", () -> customerGateways.delete(REGION, customerGatewayId));

        service.deleteConnection(REGION, created.vpnConnectionId());
        customerGateways.delete(REGION, customerGatewayId);

        assertEquals("deleted", customerGateways.describe(REGION, List.of(customerGatewayId)).getFirst().state());
    }

    @Test
    void connectionsAreFilteredByWhatTheyAreAndWhereTheyGo() {
        VpnGateway vgw = gateway();
        VpnConnection dynamic = connection(vgw.vpnGatewayId());
        VpnConnection fixed = staticConnection();
        service.createConnectionRoute(REGION, fixed.vpnConnectionId(), "172.23.1.0/24");

        assertEquals(List.of(fixed.vpnConnectionId()), ids(connection -> connection.options().staticRoutesOnly()));
        assertEquals(List.of(dynamic.vpnConnectionId()),
                ids(connection -> !connection.options().staticRoutesOnly()));
        assertEquals(List.of(fixed.vpnConnectionId()), ids(connection ->
                connection.routes().stream().anyMatch(route -> route.destinationCidrBlock().equals("172.23.1.0/24"))));
        assertEquals(2, service.describeConnections(REGION, List.of(), ANY_CONNECTION).size());
        assertEquals(List.of(dynamic.vpnConnectionId()), service.describeConnections(REGION,
                List.of(dynamic.vpnConnectionId()), ANY_CONNECTION).stream().map(VpnConnection::vpnConnectionId)
                .toList());
    }

    @Test
    void modifyingTunnelOptionsChangesOnlyTheNamedTunnelAndMembers() {
        VpnConnection created = connection(gateway().vpnGatewayId());
        Tunnel second = created.tunnels().get(1);

        VpnConnection modified = service.modifyTunnelOptions(REGION, created.vpnConnectionId(),
                second.outsideIpAddress(), new Ec2VpnService.TunnelSpec(null, null, null, null, null, null, null,
                null, "none", null, null, List.of("SHA2-512"), null, null, null, null, null, null, null, null, null));

        assertEquals(created.tunnels().get(0), modified.tunnels().get(0));
        Tunnel changed = modified.tunnels().get(1);
        assertEquals("none", changed.dpdTimeoutAction());
        assertEquals(List.of("SHA2-512"), changed.phase1IntegrityAlgorithms());
        assertEquals(second.phase2IntegrityAlgorithms(), changed.phase2IntegrityAlgorithms());
        assertEquals(second.preSharedKey(), changed.preSharedKey());
        assertEquals(second.outsideIpAddress(), changed.outsideIpAddress());
        assertEquals(modified, describe(created));
        assertError("InvalidParameterValue", () -> service.modifyTunnelOptions(REGION, created.vpnConnectionId(),
                "192.0.2.1", Ec2VpnService.TunnelSpec.NONE));
        assertError("InvalidParameterValue", () -> service.modifyTunnelOptions(REGION, created.vpnConnectionId(),
                second.outsideIpAddress(), tunnelSpec(created.tunnels().get(0).insideCidr(), null)));
    }

    @Test
    void modifyingConnectionOptionsAndGateways() {
        VpnGateway vgw = gateway();
        VpnConnection created = connection(vgw.vpnGatewayId());

        VpnConnection modified = service.modifyConnectionOptions(REGION, created.vpnConnectionId(), "10.9.0.0/16",
                null, false, null);
        assertEquals("10.9.0.0/16", modified.options().localIpv4NetworkCidr());
        assertEquals("0.0.0.0/0", modified.options().remoteIpv4NetworkCidr());
        assertError("InvalidParameterValue", () -> service.modifyConnectionOptions(REGION, created.vpnConnectionId(),
                "nonsense", null, false, null));
        assertError("UnsupportedOperation", () -> service.modifyConnectionOptions(REGION, created.vpnConnectionId(),
                null, null, true, null));

        String otherCustomerGateway = customerGateways.create(REGION, new Ec2CustomerGatewayService.CreateRequest(
                "ipsec.1", "203.0.113.50", 65100, null, null, null), List.of()).customerGatewayId();
        VpnGateway otherVgw = gateway();
        VpnConnection moved = service.modifyConnection(REGION, created.vpnConnectionId(), otherCustomerGateway,
                otherVgw.vpnGatewayId(), null);
        assertEquals(otherCustomerGateway, moved.customerGatewayId());
        assertEquals(otherVgw.vpnGatewayId(), moved.vpnGatewayId());
        assertEquals("203.0.113.50", moved.customerGatewayAddress());
        assertEquals(65100L, moved.customerGatewayAsn());
        assertError("UnsupportedOperation", () -> service.modifyConnection(REGION, created.vpnConnectionId(), null,
                null, "tgw-0123456789abcdef0"));
        assertError("InvalidVpnGatewayID.NotFound", () -> service.modifyConnection(REGION, created.vpnConnectionId(),
                null, "vgw-0123456789abcdef0", null));
    }

    @Test
    void aConnectionMayBeMadeWithoutATargetGatewayAndPointedAtOneLater() {
        VpnConnection created = create(customerGatewayId, "ipsec.1", null, null);
        assertNull(created.vpnGatewayId());

        VpnGateway vgw = gateway();
        assertEquals(vgw.vpnGatewayId(), service.modifyConnection(REGION, created.vpnConnectionId(), null,
                vgw.vpnGatewayId(), null).vpnGatewayId());
    }

    @Test
    void gatewaysAndConnectionsAreTaggableUntilDeleted() {
        VpnGateway vgw = gateway();
        VpnConnection connection = connection(vgw.vpnGatewayId());
        assertEquals(Set.of("vgw", "vpn"), service.resourceIdPrefixes());
        service.requireResource(REGION, vgw.vpnGatewayId());
        service.requireResource(REGION, connection.vpnConnectionId());
        assertError("InvalidVpnGatewayID.NotFound", () -> service.requireResource(REGION, "vgw-0123456789abcdef0"));
        assertError("InvalidVpnConnectionID.NotFound", () -> service.requireResource(REGION, "vpn-0123456789abcdef0"));

        service.deleteConnection(REGION, connection.vpnConnectionId());
        assertError("InvalidVpnConnectionID.NotFound", () -> service.requireResource(REGION,
                connection.vpnConnectionId()));
    }

    // ─── Helpers ───────────────────────────────────────────────────────────────

    private VpnGateway gateway() {
        return service.createGateway(REGION, new Ec2VpnService.CreateGatewayRequest("ipsec.1", null, null), List.of());
    }

    private VpnConnection connection(String vpnGatewayId) {
        return create(customerGatewayId, "ipsec.1", vpnGatewayId, null);
    }

    private VpnConnection create(String customer, String type, String vpnGatewayId, String transitGatewayId) {
        return service.createConnection(REGION, new Ec2VpnService.CreateConnectionRequest(type, customer,
                vpnGatewayId, transitGatewayId, null, null, Ec2VpnService.OptionsSpec.NONE), List.of());
    }

    private VpnConnection staticConnection() {
        return service.createConnection(REGION, new Ec2VpnService.CreateConnectionRequest("ipsec.1",
                customerGatewayId, gateway().vpnGatewayId(), null, null, null,
                options(true, List.of())), List.of());
    }

    private static Ec2VpnService.OptionsSpec options(boolean staticRoutesOnly, List<Ec2VpnService.TunnelSpec> tunnels) {
        return new Ec2VpnService.OptionsSpec(staticRoutesOnly, null, staticRoutesOnly ? "172.23.0.0/24" : null,
                staticRoutesOnly ? "10.60.0.0/16" : null, null, null, null, false, tunnels);
    }

    private static Ec2VpnService.TunnelSpec tunnelSpec(String insideCidr, String preSharedKey) {
        return new Ec2VpnService.TunnelSpec(insideCidr, preSharedKey, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null);
    }

    private VpnConnection describe(VpnConnection connection) {
        return service.describeConnections(REGION, List.of(connection.vpnConnectionId()), ANY_CONNECTION).getFirst();
    }

    private List<String> ids(Predicate<VpnConnection> filter) {
        return service.describeConnections(REGION, List.of(), filter).stream()
                .map(VpnConnection::vpnConnectionId).toList();
    }

    private static List<String> routes(VpnConnection connection) {
        return connection.routes().stream()
                .map(route -> route.destinationCidrBlock() + "=" + route.state()).sorted().toList();
    }

    private static void assertError(String code, Executable executable) {
        assertError(code, executable, null);
    }

    private static void assertError(String code, Executable executable, String why) {
        AwsException error = assertThrows(AwsException.class, executable, why);
        assertEquals(code, error.getErrorCode(), error.getMessage());
        assertEquals(400, error.getHttpStatus());
    }
}
