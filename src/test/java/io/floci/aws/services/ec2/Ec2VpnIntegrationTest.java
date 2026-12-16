package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CloudWatchLogOptionsSpecification;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.GatewayType;
import software.amazon.awssdk.services.ec2.model.IKEVersionsListValue;
import software.amazon.awssdk.services.ec2.model.IKEVersionsRequestListValue;
import software.amazon.awssdk.services.ec2.model.ModifyVpnTunnelOptionsSpecification;
import software.amazon.awssdk.services.ec2.model.Phase1DHGroupNumbersListValue;
import software.amazon.awssdk.services.ec2.model.Phase1DHGroupNumbersRequestListValue;
import software.amazon.awssdk.services.ec2.model.Phase1EncryptionAlgorithmsListValue;
import software.amazon.awssdk.services.ec2.model.Phase1EncryptionAlgorithmsRequestListValue;
import software.amazon.awssdk.services.ec2.model.Phase1IntegrityAlgorithmsListValue;
import software.amazon.awssdk.services.ec2.model.Phase1IntegrityAlgorithmsRequestListValue;
import software.amazon.awssdk.services.ec2.model.Phase2DHGroupNumbersListValue;
import software.amazon.awssdk.services.ec2.model.Phase2DHGroupNumbersRequestListValue;
import software.amazon.awssdk.services.ec2.model.Phase2EncryptionAlgorithmsListValue;
import software.amazon.awssdk.services.ec2.model.Phase2EncryptionAlgorithmsRequestListValue;
import software.amazon.awssdk.services.ec2.model.Phase2IntegrityAlgorithmsListValue;
import software.amazon.awssdk.services.ec2.model.Phase2IntegrityAlgorithmsRequestListValue;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.Route;
import software.amazon.awssdk.services.ec2.model.RouteTable;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagDescription;
import software.amazon.awssdk.services.ec2.model.TunnelOption;
import software.amazon.awssdk.services.ec2.model.VpcAttachment;
import software.amazon.awssdk.services.ec2.model.VpnConnection;
import software.amazon.awssdk.services.ec2.model.VpnGateway;
import software.amazon.awssdk.services.ec2.model.VpnStaticRoute;
import software.amazon.awssdk.services.ec2.model.VpnTunnelOptionsSpecification;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Site-to-Site VPN gateways, connections and routes, driven by the AWS SDK. Each test uses its own account. */
@QuarkusTest
class Ec2VpnIntegrationTest {

    private static final String LOG_GROUP_1 =
            "arn:aws:logs:us-east-1:111100000612:log-group:/aws/vendedlogs/t-vpn-tunnel1-logs";
    private static final String LOG_GROUP_2 =
            "arn:aws:logs:us-east-1:111100000612:log-group:/aws/vendedlogs/t-vpn-tunnel2-logs";

    @Test
    void aGatewayIsCreatedAttachedDetachedAndDeleted() {
        try (Ec2Client ec2 = ec2("111100000601")) {
            String vpc = vpc(ec2, "10.80.0.0/16");
            VpnGateway created = ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1).amazonSideAsn(64513L)
                    .availabilityZone("us-east-1a").tagSpecifications(t -> t.resourceType(ResourceType.VPN_GATEWAY)
                            .tags(Tag.builder().key("Name").value("edge").build()))).vpnGateway();
            String id = created.vpnGatewayId();
            assertTrue(id.matches("vgw-[0-9a-f]{17}"), id);
            assertEquals("available", created.stateAsString());
            assertEquals("ipsec.1", created.typeAsString());
            assertEquals(64513L, created.amazonSideAsn());
            assertEquals("us-east-1a", created.availabilityZone());
            assertEquals(List.of(), created.vpcAttachments());
            assertEquals(List.of("Name=edge"), tags(created.tags()));

            VpcAttachment attachment = ec2.attachVpnGateway(r -> r.vpnGatewayId(id).vpcId(vpc)).vpcAttachment();
            assertEquals(vpc, attachment.vpcId());
            assertEquals("attached", attachment.stateAsString());
            VpnGateway attached = gateway(ec2, id);
            assertEquals(List.of(vpc + "=attached"), attachments(attached));
            assertEquals(List.of("Name=edge"), tags(attached.tags()));
            assertEquals(List.of(id), gatewayIds(ec2, Filter.builder().name("attachment.vpc-id").values(vpc).build()));
            assertEquals(List.of(id), gatewayIds(ec2, Filter.builder().name("attachment.state").values("attached")
                    .build()));

            // The same VPC again changes nothing.
            ec2.attachVpnGateway(r -> r.vpnGatewayId(id).vpcId(vpc));
            assertEquals(List.of(vpc + "=attached"), attachments(gateway(ec2, id)));

            Ec2Exception attachedDelete = assertThrows(Ec2Exception.class,
                    () -> ec2.deleteVpnGateway(r -> r.vpnGatewayId(id)));
            assertEquals("IncorrectState", attachedDelete.awsErrorDetails().errorCode());
            Ec2Exception vpcDelete = assertThrows(Ec2Exception.class, () -> ec2.deleteVpc(r -> r.vpcId(vpc)));
            assertEquals("DependencyViolation", vpcDelete.awsErrorDetails().errorCode());

            ec2.detachVpnGateway(r -> r.vpnGatewayId(id).vpcId(vpc));
            assertEquals(List.of(vpc + "=detached"), attachments(gateway(ec2, id)));
            assertEquals(List.of(), attachments(gateway(ec2, id)));
            Ec2Exception detachedAgain = assertThrows(Ec2Exception.class,
                    () -> ec2.detachVpnGateway(r -> r.vpnGatewayId(id).vpcId(vpc)));
            assertEquals("InvalidVpnGatewayAttachment.NotFound", detachedAgain.awsErrorDetails().errorCode());

            ec2.deleteVpc(r -> r.vpcId(vpc));
            ec2.deleteVpnGateway(r -> r.vpnGatewayId(id));
            VpnGateway deleted = gateway(ec2, id);
            assertEquals("deleted", deleted.stateAsString());
            assertEquals(List.of(), deleted.tags());
            assertEquals(List.of(id), gatewayIds(ec2, Filter.builder().name("state").values("deleted").build()));
            assertEquals(List.of(), gatewayIds(ec2, Filter.builder().name("state").values("available").build()));
            ec2.deleteVpnGateway(r -> r.vpnGatewayId(id));
        }
    }

    @Test
    void gatewayErrorsAndFilters() {
        try (Ec2Client ec2 = ec2("111100000602")) {
            String vpc = vpc(ec2, "10.81.0.0/16");
            String other = vpc(ec2, "10.82.0.0/16");
            String first = ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1)
                    .tagSpecifications(t -> t.resourceType(ResourceType.VPN_GATEWAY)
                            .tags(Tag.builder().key("site").value("north").build()))).vpnGateway().vpnGatewayId();
            String second = ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1).amazonSideAsn(4_200_000_001L))
                    .vpnGateway().vpnGatewayId();
            assertEquals(64512L, gateway(ec2, first).amazonSideAsn());

            assertEquals(List.of(first), gatewayIds(ec2, Filter.builder().name("tag:site").values("north").build()));
            assertEquals(List.of(first), gatewayIds(ec2, Filter.builder().name("tag-key").values("site").build()));
            assertEquals(List.of(first), gatewayIds(ec2, Filter.builder().name("tag-value").values("north").build()));
            assertEquals(List.of(second),
                    gatewayIds(ec2, Filter.builder().name("amazon-side-asn").values("4200000001").build()));
            assertEquals(List.of(first), gatewayIds(ec2, Filter.builder().name("vpn-gateway-id").values(first)
                    .build()));
            assertEquals(2, gatewayIds(ec2, Filter.builder().name("type").values("ipsec.1").build()).size());
            assertEquals(List.of(), gatewayIds(ec2, Filter.builder().name("availability-zone").values("us-east-1c")
                    .build()));
            Ec2Exception unknownFilter = assertThrows(Ec2Exception.class,
                    () -> gatewayIds(ec2, Filter.builder().name("vpc-id").values("x").build()));
            assertEquals("InvalidParameterValue", unknownFilter.awsErrorDetails().errorCode());

            ec2.attachVpnGateway(r -> r.vpnGatewayId(first).vpcId(vpc));
            assertEquals("VpnGatewayAttachmentLimitExceeded", error(() ->
                    ec2.attachVpnGateway(r -> r.vpnGatewayId(first).vpcId(other))));
            assertEquals("InvalidVpcState", error(() -> ec2.attachVpnGateway(r -> r.vpnGatewayId(second).vpcId(vpc))));
            assertEquals("InvalidVpcID.NotFound", error(() ->
                    ec2.attachVpnGateway(r -> r.vpnGatewayId(second).vpcId("vpc-0123456789abcdef0"))));
            assertEquals("InvalidVpnGatewayID.NotFound", error(() ->
                    ec2.attachVpnGateway(r -> r.vpnGatewayId("vgw-0123456789abcdef0").vpcId(other))));
            assertEquals("InvalidVpnGatewayID.NotFound", error(() ->
                    ec2.describeVpnGateways(r -> r.vpnGatewayIds("vgw-0123456789abcdef0"))));
            assertEquals("InvalidVpnGatewayID.NotFound", error(() ->
                    ec2.deleteVpnGateway(r -> r.vpnGatewayId("vgw-0123456789abcdef0"))));
            assertEquals("InvalidParameterValue", error(() -> ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1)
                    .amazonSideAsn(64000L))));
            assertEquals("InvalidParameterValue", error(() -> ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1)
                    .tagSpecifications(t -> t.resourceType(ResourceType.INSTANCE)
                            .tags(Tag.builder().key("a").value("b").build())))));
            assertEquals("DryRunOperation", error(() -> ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1)
                    .dryRun(true))));
        }
    }

    @Test
    void aConnectionTakesAwsDefaultsAndReportsDownTunnels() {
        try (Ec2Client ec2 = ec2("111100000603")) {
            String customer = customerGateway(ec2, "203.0.113.12", 65000);
            String vgw = ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1)).vpnGateway().vpnGatewayId();

            VpnConnection created = ec2.createVpnConnection(r -> r.type("ipsec.1").customerGatewayId(customer)
                    .vpnGatewayId(vgw).tagSpecifications(t -> t.resourceType(ResourceType.VPN_CONNECTION)
                            .tags(Tag.builder().key("Name").value("t").build()))).vpnConnection();
            assertTrue(created.vpnConnectionId().matches("vpn-[0-9a-f]{17}"), created.vpnConnectionId());
            VpnConnection described = connection(ec2, created.vpnConnectionId());
            assertEquals(created, described);

            assertEquals("available", described.stateAsString());
            assertEquals("ipsec.1", described.typeAsString());
            assertEquals(customer, described.customerGatewayId());
            assertEquals(vgw, described.vpnGatewayId());
            assertEquals("VPN", described.category());
            assertEquals(List.of("Name=t"), tags(described.tags()));
            assertFalse(described.options().staticRoutesOnly());
            assertFalse(described.options().enableAcceleration());
            assertEquals("0.0.0.0/0", described.options().localIpv4NetworkCidr());
            assertEquals("0.0.0.0/0", described.options().remoteIpv4NetworkCidr());
            assertEquals("ipv4", described.options().tunnelInsideIpVersionAsString());
            assertEquals(List.of(), described.routes());

            assertEquals(2, described.options().tunnelOptions().size());
            for (TunnelOption tunnel : described.options().tunnelOptions()) {
                assertEquals("clear", tunnel.dpdTimeoutAction());
                assertEquals("add", tunnel.startupAction());
                assertEquals(40, tunnel.dpdTimeoutSeconds());
                assertEquals(28800, tunnel.phase1LifetimeSeconds());
                assertEquals(3600, tunnel.phase2LifetimeSeconds());
                assertEquals(270, tunnel.rekeyMarginTimeSeconds());
                assertEquals(100, tunnel.rekeyFuzzPercentage());
                assertEquals(1024, tunnel.replayWindowSize());
                assertEquals(List.of("ikev1", "ikev2"), tunnel.ikeVersions().stream()
                        .map(IKEVersionsListValue::value).toList());
                assertEquals(List.of(2, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24),
                        tunnel.phase1DHGroupNumbers().stream().map(Phase1DHGroupNumbersListValue::value).toList());
                assertEquals(List.of(2, 5, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24),
                        tunnel.phase2DHGroupNumbers().stream().map(Phase2DHGroupNumbersListValue::value).toList());
                assertEquals(List.of("AES128", "AES256", "AES128-GCM-16", "AES256-GCM-16"),
                        tunnel.phase1EncryptionAlgorithms().stream()
                                .map(Phase1EncryptionAlgorithmsListValue::value).toList());
                assertEquals(List.of("SHA1", "SHA2-256", "SHA2-384", "SHA2-512"),
                        tunnel.phase2IntegrityAlgorithms().stream()
                                .map(Phase2IntegrityAlgorithmsListValue::value).toList());
                assertFalse(tunnel.logOptions().cloudWatchLogOptions().logEnabled());
                assertTrue(tunnel.preSharedKey().matches("[A-Za-z0-9._]{8,64}"), tunnel.preSharedKey());
                assertTrue(tunnel.tunnelInsideCidr().matches("169\\.254\\.\\d+\\.\\d+/30"), tunnel.tunnelInsideCidr());
            }
            TunnelOption first = described.options().tunnelOptions().get(0);
            TunnelOption second = described.options().tunnelOptions().get(1);
            assertNotEquals(first.outsideIpAddress(), second.outsideIpAddress());
            assertNotEquals(first.tunnelInsideCidr(), second.tunnelInsideCidr());
            assertNotEquals(first.preSharedKey(), second.preSharedKey());

            assertEquals(2, described.vgwTelemetry().size());
            assertEquals(List.of(first.outsideIpAddress(), second.outsideIpAddress()),
                    described.vgwTelemetry().stream().map(t -> t.outsideIpAddress()).toList());
            described.vgwTelemetry().forEach(telemetry -> {
                assertEquals("DOWN", telemetry.statusAsString());
                assertEquals(0, telemetry.acceptedRouteCount());
                assertNotNull(telemetry.lastStatusChange());
            });

            String configuration = described.customerGatewayConfiguration();
            assertTrue(configuration.startsWith("<?xml"), configuration);
            assertTrue(configuration.contains("<vpn_connection id=\"" + described.vpnConnectionId() + "\">"));
            for (TunnelOption tunnel : described.options().tunnelOptions()) {
                assertTrue(configuration.contains("<ip_address>" + tunnel.outsideIpAddress() + "</ip_address>"));
                assertTrue(configuration.contains("<pre_shared_key>" + tunnel.preSharedKey() + "</pre_shared_key>"));
            }
            assertTrue(configuration.contains("<ip_address>203.0.113.12</ip_address>"));
            assertTrue(configuration.contains("<asn>65000</asn>"));
            assertTrue(configuration.contains("<asn>64512</asn>"));
        }
    }

    @Test
    void everyTunnelOptionTheTerraformModuleSetsRoundTrips() {
        try (Ec2Client ec2 = ec2("111100000612")) {
            String customer = customerGateway(ec2, "203.0.113.12", 65000);
            String vgw = ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1)).vpnGateway().vpnGatewayId();

            VpnConnection created = ec2.createVpnConnection(r -> r.type("ipsec.1").customerGatewayId(customer)
                    .vpnGatewayId(vgw).options(o -> o.staticRoutesOnly(true).localIpv4NetworkCidr("172.23.0.0/24")
                            .remoteIpv4NetworkCidr("10.80.0.0/16").tunnelOptions(
                                    moduleTunnel(List.of("SHA2-512"), List.of("ikev2"), LOG_GROUP_1),
                                    moduleTunnel(List.of("SHA2-256", "SHA2-384"), List.of("ikev1", "ikev2"),
                                            LOG_GROUP_2)))).vpnConnection();
            VpnConnection described = connection(ec2, created.vpnConnectionId());

            assertTrue(described.options().staticRoutesOnly());
            assertEquals("172.23.0.0/24", described.options().localIpv4NetworkCidr());
            assertEquals("10.80.0.0/16", described.options().remoteIpv4NetworkCidr());
            TunnelOption one = described.options().tunnelOptions().get(0);
            TunnelOption two = described.options().tunnelOptions().get(1);
            assertModuleTunnel(one, List.of("SHA2-512"), List.of("ikev2"), LOG_GROUP_1);
            assertModuleTunnel(two, List.of("SHA2-256", "SHA2-384"), List.of("ikev1", "ikev2"), LOG_GROUP_2);
            assertTrue(described.customerGatewayConfiguration().contains(one.outsideIpAddress()));
        }
    }

    @Test
    void staticRoutesArePendingThenAvailableAndNeedAStaticConnection() {
        try (Ec2Client ec2 = ec2("111100000604")) {
            String customer = customerGateway(ec2, "203.0.113.13", 65000);
            String vgw = ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1)).vpnGateway().vpnGatewayId();
            String bgp = ec2.createVpnConnection(r -> r.type("ipsec.1").customerGatewayId(customer)
                    .vpnGatewayId(vgw)).vpnConnection().vpnConnectionId();
            String fixed = ec2.createVpnConnection(r -> r.type("ipsec.1").customerGatewayId(customer)
                    .vpnGatewayId(vgw).options(o -> o.staticRoutesOnly(true))).vpnConnection().vpnConnectionId();

            assertEquals("InvalidVpnConnection.InvalidType", error(() -> ec2.createVpnConnectionRoute(
                    r -> r.vpnConnectionId(bgp).destinationCidrBlock("172.23.1.0/24"))));

            ec2.createVpnConnectionRoute(r -> r.vpnConnectionId(fixed).destinationCidrBlock("172.23.1.0/24"));
            ec2.createVpnConnectionRoute(r -> r.vpnConnectionId(fixed).destinationCidrBlock("172.23.2.0/24"));
            assertEquals(List.of("172.23.1.0/24=pending", "172.23.2.0/24=pending"),
                    routes(connection(ec2, fixed)));
            assertEquals(List.of("172.23.1.0/24=available", "172.23.2.0/24=available"),
                    routes(connection(ec2, fixed)));
            connection(ec2, fixed).routes().forEach(route -> assertEquals("Static", route.sourceAsString()));

            assertEquals("RouteAlreadyExists", error(() -> ec2.createVpnConnectionRoute(
                    r -> r.vpnConnectionId(fixed).destinationCidrBlock("172.23.1.0/24"))));
            assertEquals("InvalidParameterValue", error(() -> ec2.createVpnConnectionRoute(
                    r -> r.vpnConnectionId(fixed).destinationCidrBlock("bogus"))));
            assertEquals("InvalidVpnConnectionID.NotFound", error(() -> ec2.createVpnConnectionRoute(
                    r -> r.vpnConnectionId("vpn-0123456789abcdef0").destinationCidrBlock("172.23.1.0/24"))));

            ec2.deleteVpnConnectionRoute(r -> r.vpnConnectionId(fixed).destinationCidrBlock("172.23.1.0/24"));
            assertEquals(List.of("172.23.1.0/24=deleting", "172.23.2.0/24=available"), routes(connection(ec2, fixed)));
            assertEquals(List.of("172.23.2.0/24=available"), routes(connection(ec2, fixed)));
            assertEquals("InvalidRoute.NotFound", error(() -> ec2.deleteVpnConnectionRoute(
                    r -> r.vpnConnectionId(fixed).destinationCidrBlock("172.23.1.0/24"))));
        }
    }

    @Test
    void connectionsAreFilteredAndRefusedAsAwsRefusesThem() {
        try (Ec2Client ec2 = ec2("111100000605")) {
            String customer = customerGateway(ec2, "203.0.113.14", 65010);
            String vgw = ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1)).vpnGateway().vpnGatewayId();
            String dynamic = ec2.createVpnConnection(r -> r.type("ipsec.1").customerGatewayId(customer)
                    .vpnGatewayId(vgw)).vpnConnection().vpnConnectionId();
            String fixed = ec2.createVpnConnection(r -> r.type("ipsec.1").customerGatewayId(customer)
                    .vpnGatewayId(vgw).options(o -> o.staticRoutesOnly(true))
                    .tagSpecifications(t -> t.resourceType(ResourceType.VPN_CONNECTION)
                            .tags(Tag.builder().key("site").value("north").build()))).vpnConnection()
                    .vpnConnectionId();
            ec2.createVpnConnectionRoute(r -> r.vpnConnectionId(fixed).destinationCidrBlock("172.23.1.0/24"));

            assertEquals(List.of(fixed), connectionIds(ec2, filter("option.static-routes-only", "true")));
            assertEquals(List.of(dynamic), connectionIds(ec2, filter("option.static-routes-only", "false")));
            assertEquals(List.of(fixed), connectionIds(ec2, filter("route.destination-cidr-block", "172.23.1.0/24")));
            assertEquals(2, connectionIds(ec2, filter("customer-gateway-id", customer)).size());
            assertEquals(2, connectionIds(ec2, filter("vpn-gateway-id", vgw)).size());
            assertEquals(2, connectionIds(ec2, filter("state", "available")).size());
            assertEquals(2, connectionIds(ec2, filter("type", "ipsec.1")).size());
            assertEquals(2, connectionIds(ec2, filter("bgp-asn", "65010")).size());
            assertEquals(List.of(fixed), connectionIds(ec2, filter("tag:site", "north")));
            assertEquals(List.of(fixed), connectionIds(ec2, filter("tag-key", "site")));
            assertEquals(List.of(dynamic), connectionIds(ec2, filter("vpn-connection-id", dynamic)));
            assertEquals(List.of(), connectionIds(ec2, filter("state", "deleted")));
            assertEquals("InvalidParameterValue", error(() -> connectionIds(ec2, filter("vpc-id", "x"))));

            assertEquals("MissingParameter", error(() -> ec2.createVpnConnection(r -> r.type("ipsec.1")
                    .vpnGatewayId(vgw))));
            assertEquals("InvalidCustomerGatewayID.NotFound", error(() -> ec2.createVpnConnection(r -> r
                    .type("ipsec.1").customerGatewayId("cgw-0123456789abcdef0").vpnGatewayId(vgw))));
            assertEquals("InvalidVpnGatewayID.NotFound", error(() -> ec2.createVpnConnection(r -> r
                    .type("ipsec.1").customerGatewayId(customer).vpnGatewayId("vgw-0123456789abcdef0"))));
            Ec2Exception transit = assertThrows(Ec2Exception.class, () -> ec2.createVpnConnection(r -> r
                    .type("ipsec.1").customerGatewayId(customer).transitGatewayId("tgw-0123456789abcdef0")));
            assertEquals("UnsupportedOperation", transit.awsErrorDetails().errorCode());
            assertTrue(transit.awsErrorDetails().errorMessage().contains("transit gateway"));
            assertEquals("InvalidParameterValue", error(() -> ec2.createVpnConnection(r -> r.type("ipsec.1")
                    .customerGatewayId(customer).vpnGatewayId(vgw).options(o -> o.tunnelOptions(
                            VpnTunnelOptionsSpecification.builder().preSharedKey("short").build())))));
            assertEquals("InvalidParameterValue", error(() -> ec2.createVpnConnection(r -> r.type("ipsec.1")
                    .customerGatewayId(customer).vpnGatewayId(vgw).options(o -> o.tunnelOptions(
                            VpnTunnelOptionsSpecification.builder().phase1IntegrityAlgorithms(
                                    Phase1IntegrityAlgorithmsRequestListValue.builder().value("MD5").build())
                                    .build())))));
            assertEquals("DryRunOperation", error(() -> ec2.createVpnConnection(r -> r.type("ipsec.1")
                    .customerGatewayId(customer).vpnGatewayId(vgw).dryRun(true))));
            assertEquals(2, connectionIds(ec2, filter("state", "available")).size());
        }
    }

    @Test
    void deletingConnectionsAndGatewaysIsOrdered() {
        try (Ec2Client ec2 = ec2("111100000606")) {
            String customer = customerGateway(ec2, "203.0.113.15", 65000);
            String vgw = ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1)).vpnGateway().vpnGatewayId();
            String vpn = ec2.createVpnConnection(r -> r.type("ipsec.1").customerGatewayId(customer)
                    .vpnGatewayId(vgw).tagSpecifications(t -> t.resourceType(ResourceType.VPN_CONNECTION)
                            .tags(Tag.builder().key("Name").value("t").build()))).vpnConnection().vpnConnectionId();

            assertEquals("DependencyViolation", error(() -> ec2.deleteVpnGateway(r -> r.vpnGatewayId(vgw))));
            assertEquals("DependencyViolation", error(() ->
                    ec2.deleteCustomerGateway(r -> r.customerGatewayId(customer))));

            ec2.deleteVpnConnection(r -> r.vpnConnectionId(vpn));
            assertEquals("deleting", connection(ec2, vpn).stateAsString());
            VpnConnection deleted = connection(ec2, vpn);
            assertEquals("deleted", deleted.stateAsString());
            assertEquals(List.of(), deleted.tags());
            assertEquals(List.of(vpn), connectionIds(ec2, filter("state", "deleted")));
            assertEquals("InvalidVpnConnectionID.NotFound", error(() -> ec2.createTags(r -> r.resources(vpn)
                    .tags(Tag.builder().key("a").value("b").build()))));
            ec2.deleteVpnConnection(r -> r.vpnConnectionId(vpn));
            assertEquals("InvalidVpnConnectionID.NotFound", error(() ->
                    ec2.deleteVpnConnection(r -> r.vpnConnectionId("vpn-0123456789abcdef0"))));

            ec2.deleteVpnGateway(r -> r.vpnGatewayId(vgw));
            ec2.deleteCustomerGateway(r -> r.customerGatewayId(customer));
        }
    }

    @Test
    void modifyingTunnelAndConnectionOptions() {
        try (Ec2Client ec2 = ec2("111100000607")) {
            String customer = customerGateway(ec2, "203.0.113.16", 65000);
            String vgw = ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1)).vpnGateway().vpnGatewayId();
            VpnConnection created = ec2.createVpnConnection(r -> r.type("ipsec.1").customerGatewayId(customer)
                    .vpnGatewayId(vgw).options(o -> o.staticRoutesOnly(true))).vpnConnection();
            TunnelOption first = created.options().tunnelOptions().get(0);
            TunnelOption second = created.options().tunnelOptions().get(1);

            VpnConnection modified = ec2.modifyVpnTunnelOptions(r -> r.vpnConnectionId(created.vpnConnectionId())
                    .vpnTunnelOutsideIpAddress(second.outsideIpAddress()).tunnelOptions(
                            ModifyVpnTunnelOptionsSpecification.builder().dpdTimeoutAction("restart")
                                    .startupAction("start").phase1DHGroupNumbers(
                                            Phase1DHGroupNumbersRequestListValue.builder().value(20).build())
                                    .logOptions(l -> l.cloudWatchLogOptions(CloudWatchLogOptionsSpecification.builder()
                                            .logEnabled(true).logGroupArn(LOG_GROUP_2).logOutputFormat("text")
                                            .build())).build())).vpnConnection();
            assertEquals(first, modified.options().tunnelOptions().get(0));
            TunnelOption changed = modified.options().tunnelOptions().get(1);
            assertEquals("restart", changed.dpdTimeoutAction());
            assertEquals("start", changed.startupAction());
            assertEquals(List.of(20), changed.phase1DHGroupNumbers().stream()
                    .map(Phase1DHGroupNumbersListValue::value).toList());
            assertEquals(second.preSharedKey(), changed.preSharedKey());
            assertEquals(second.tunnelInsideCidr(), changed.tunnelInsideCidr());
            assertEquals("text", changed.logOptions().cloudWatchLogOptions().logOutputFormat());
            assertEquals(modified, connection(ec2, created.vpnConnectionId()));

            VpnConnection renetworked = ec2.modifyVpnConnectionOptions(r -> r
                    .vpnConnectionId(created.vpnConnectionId()).localIpv4NetworkCidr("172.30.0.0/16")
                    .remoteIpv4NetworkCidr("10.80.0.0/16")).vpnConnection();
            assertEquals("172.30.0.0/16", renetworked.options().localIpv4NetworkCidr());
            assertEquals("10.80.0.0/16", renetworked.options().remoteIpv4NetworkCidr());
            assertTrue(renetworked.options().staticRoutesOnly());

            String otherCustomer = customerGateway(ec2, "203.0.113.17", 65020);
            VpnConnection moved = ec2.modifyVpnConnection(r -> r.vpnConnectionId(created.vpnConnectionId())
                    .customerGatewayId(otherCustomer)).vpnConnection();
            assertEquals(otherCustomer, moved.customerGatewayId());
            assertTrue(moved.customerGatewayConfiguration().contains("<ip_address>203.0.113.17</ip_address>"));

            assertEquals("InvalidParameterValue", error(() -> ec2.modifyVpnTunnelOptions(r -> r
                    .vpnConnectionId(created.vpnConnectionId()).vpnTunnelOutsideIpAddress("192.0.2.1")
                    .tunnelOptions(ModifyVpnTunnelOptionsSpecification.builder().startupAction("add").build()))));
            assertEquals("InvalidVpnConnectionID.NotFound", error(() -> ec2.modifyVpnConnectionOptions(r -> r
                    .vpnConnectionId("vpn-0123456789abcdef0").localIpv4NetworkCidr("10.0.0.0/8"))));
        }
    }

    @Test
    void aRouteMayTargetAnAttachedGatewayAndPropagationIsRecorded() {
        try (Ec2Client ec2 = ec2("111100000608")) {
            String vpc = vpc(ec2, "10.83.0.0/16");
            String other = vpc(ec2, "10.84.0.0/16");
            String vgw = ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1)).vpnGateway().vpnGatewayId();
            String table = ec2.createRouteTable(r -> r.vpcId(vpc)).routeTable().routeTableId();
            String otherTable = ec2.createRouteTable(r -> r.vpcId(other)).routeTable().routeTableId();

            assertEquals("InvalidParameterValue", error(() -> ec2.createRoute(r -> r.routeTableId(table)
                    .destinationCidrBlock("172.22.0.0/24").gatewayId(vgw))));
            assertEquals("InvalidGatewayID.NotFound", error(() -> ec2.createRoute(r -> r.routeTableId(table)
                    .destinationCidrBlock("172.22.0.0/24").gatewayId("vgw-0123456789abcdef0"))));
            assertEquals("Gateway.NotAttached", error(() -> ec2.enableVgwRoutePropagation(r -> r.gatewayId(vgw)
                    .routeTableId(table))));

            ec2.attachVpnGateway(r -> r.vpnGatewayId(vgw).vpcId(vpc));
            ec2.createRoute(r -> r.routeTableId(table).destinationCidrBlock("172.22.0.0/24").gatewayId(vgw));
            Route route = route(ec2, table, "172.22.0.0/24");
            assertEquals(vgw, route.gatewayId());
            assertEquals("active", route.stateAsString());
            assertEquals("CreateRoute", route.originAsString());
            assertEquals("InvalidParameterValue", error(() -> ec2.createRoute(r -> r.routeTableId(otherTable)
                    .destinationCidrBlock("172.22.0.0/24").gatewayId(vgw))));
            assertEquals("RouteAlreadyExists", error(() -> ec2.createRoute(r -> r.routeTableId(table)
                    .destinationCidrBlock("172.22.0.0/24").gatewayId(vgw))));

            ec2.createRoute(r -> r.routeTableId(table).destinationCidrBlock("172.22.1.0/24")
                    .gatewayId(ec2.createInternetGateway().internetGateway().internetGatewayId()));
            ec2.replaceRoute(r -> r.routeTableId(table).destinationCidrBlock("172.22.1.0/24").gatewayId(vgw));
            assertEquals(vgw, route(ec2, table, "172.22.1.0/24").gatewayId());
            assertEquals("InvalidGatewayID.NotFound", error(() -> ec2.replaceRoute(r -> r.routeTableId(table)
                    .destinationCidrBlock("172.22.1.0/24").gatewayId("vgw-0123456789abcdef0"))));

            ec2.enableVgwRoutePropagation(r -> r.gatewayId(vgw).routeTableId(table));
            ec2.enableVgwRoutePropagation(r -> r.gatewayId(vgw).routeTableId(table));
            assertEquals(List.of(vgw), propagating(ec2, table));
            assertEquals("InvalidRouteTableID.NotFound", error(() -> ec2.enableVgwRoutePropagation(r -> r
                    .gatewayId(vgw).routeTableId("rtb-0123456789abcdef0"))));
            ec2.disableVgwRoutePropagation(r -> r.gatewayId(vgw).routeTableId(table));
            assertEquals(List.of(), propagating(ec2, table));
            ec2.enableVgwRoutePropagation(r -> r.gatewayId(vgw).routeTableId(table));

            // Leaving the VPC blackholes the routes to the gateway and stops its propagation.
            ec2.detachVpnGateway(r -> r.vpnGatewayId(vgw).vpcId(vpc));
            assertEquals("blackhole", route(ec2, table, "172.22.0.0/24").stateAsString());
            assertEquals(List.of(), propagating(ec2, table));
            ec2.attachVpnGateway(r -> r.vpnGatewayId(vgw).vpcId(vpc));
            assertEquals("active", route(ec2, table, "172.22.0.0/24").stateAsString());
        }
    }

    @Test
    void gatewaysAndConnectionsTakeTagsAndShowInDescribeTags() {
        try (Ec2Client ec2 = ec2("111100000609")) {
            String customer = customerGateway(ec2, "203.0.113.18", 65000);
            String vgw = ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1)).vpnGateway().vpnGatewayId();
            String vpn = ec2.createVpnConnection(r -> r.type("ipsec.1").customerGatewayId(customer)
                    .vpnGatewayId(vgw)).vpnConnection().vpnConnectionId();
            Tag tag = Tag.builder().key("team").value("net").build();

            ec2.createTags(r -> r.resources(vgw, vpn).tags(tag));
            assertEquals(List.of("team=net"), tags(gateway(ec2, vgw).tags()));
            assertEquals(List.of("team=net"), tags(connection(ec2, vpn).tags()));
            assertEquals(ResourceType.VPN_GATEWAY, describeTag(ec2, vgw).resourceType());
            assertEquals(ResourceType.VPN_CONNECTION, describeTag(ec2, vpn).resourceType());

            ec2.deleteTags(r -> r.resources(vgw, vpn).tags(tag));
            assertEquals(List.of(), gateway(ec2, vgw).tags());
            assertEquals(List.of(), connection(ec2, vpn).tags());
            assertEquals("InvalidVpnGatewayID.NotFound", error(() -> ec2.createTags(r -> r
                    .resources("vgw-0123456789abcdef0").tags(tag))));
            assertEquals("InvalidVpnConnectionID.NotFound", error(() -> ec2.createTags(r -> r
                    .resources("vpn-0123456789abcdef0").tags(tag))));
        }
    }

    @Test
    void gatewaysAndConnectionsBelongToTheirRegionAndAccount() {
        try (Ec2Client ec2 = ec2("111100000610"); Ec2Client other = ec2("111100000611");
             Ec2Client elsewhere = AwsTestClients.create(Ec2Client.builder(), "111100000610", Region.EU_WEST_1)) {
            String customer = customerGateway(ec2, "203.0.113.19", 65000);
            String vgw = ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1)).vpnGateway().vpnGatewayId();
            String vpn = ec2.createVpnConnection(r -> r.type("ipsec.1").customerGatewayId(customer)
                    .vpnGatewayId(vgw)).vpnConnection().vpnConnectionId();

            assertEquals(List.of(), gatewayIds(other));
            assertEquals(List.of(), gatewayIds(elsewhere));
            assertEquals(List.of(), connectionIds(other));
            assertEquals(List.of(), connectionIds(elsewhere));
            assertEquals("InvalidVpnGatewayID.NotFound", error(() ->
                    other.describeVpnGateways(r -> r.vpnGatewayIds(vgw))));
            assertEquals("InvalidVpnConnectionID.NotFound", error(() ->
                    elsewhere.describeVpnConnections(r -> r.vpnConnectionIds(vpn))));
            assertEquals(List.of(vgw), gatewayIds(ec2));
            assertEquals(List.of(vpn), connectionIds(ec2));
        }
    }

    @Test
    void aRequestNamingOnlyTheSecondTunnelStillAppliesIt() {
        String auth = EnforcementFixtures.auth("111100000613", "ec2");
        String customer = given().header("Authorization", auth).formParam("Action", "CreateCustomerGateway")
                .formParam("Version", "2016-11-15").formParam("Type", "ipsec.1")
                .formParam("IpAddress", "203.0.113.20").formParam("BgpAsn", "65000")
            .when().post("/")
            .then().statusCode(200)
                .extract().path("CreateCustomerGatewayResponse.customerGateway.customerGatewayId");
        given().header("Authorization", auth).formParam("Action", "CreateVpnConnection")
                .formParam("Version", "2016-11-15").formParam("Type", "ipsec.1")
                .formParam("CustomerGatewayId", customer)
                .formParam("Options.TunnelOptions.2.StartupAction", "start")
                .formParam("Options.TunnelOptions.2.DPDTimeoutAction", "restart")
            .when().post("/")
            .then().statusCode(200)
                .body("CreateVpnConnectionResponse.vpnConnection.options.tunnelOptionSet.item[0].startupAction",
                        equalTo("add"))
                .body("CreateVpnConnectionResponse.vpnConnection.options.tunnelOptionSet.item[1].startupAction",
                        equalTo("start"))
                .body("CreateVpnConnectionResponse.vpnConnection.options.tunnelOptionSet.item[1].dpdTimeoutAction",
                        equalTo("restart"));
    }

    // ─── Helpers ───────────────────────────────────────────────────────────────

    private static VpnTunnelOptionsSpecification moduleTunnel(List<String> integrity, List<String> ikeVersions,
                                                              String logGroupArn) {
        return VpnTunnelOptionsSpecification.builder()
                .dpdTimeoutAction("clear").startupAction("add")
                .ikeVersions(ikeVersions.stream().map(v -> IKEVersionsRequestListValue.builder().value(v).build())
                        .toList())
                .phase1DHGroupNumbers(List.of(2, 14, 24).stream()
                        .map(v -> Phase1DHGroupNumbersRequestListValue.builder().value(v).build()).toList())
                .phase2DHGroupNumbers(List.of(2, 5, 14, 24).stream()
                        .map(v -> Phase2DHGroupNumbersRequestListValue.builder().value(v).build()).toList())
                .phase1EncryptionAlgorithms(List.of("AES128", "AES256-GCM-16").stream()
                        .map(v -> Phase1EncryptionAlgorithmsRequestListValue.builder().value(v).build()).toList())
                .phase2EncryptionAlgorithms(List.of("AES128", "AES256-GCM-16").stream()
                        .map(v -> Phase2EncryptionAlgorithmsRequestListValue.builder().value(v).build()).toList())
                .phase1IntegrityAlgorithms(integrity.stream()
                        .map(v -> Phase1IntegrityAlgorithmsRequestListValue.builder().value(v).build()).toList())
                .phase2IntegrityAlgorithms(integrity.stream()
                        .map(v -> Phase2IntegrityAlgorithmsRequestListValue.builder().value(v).build()).toList())
                .logOptions(l -> l.cloudWatchLogOptions(CloudWatchLogOptionsSpecification.builder().logEnabled(true)
                        .logGroupArn(logGroupArn).logOutputFormat("json").build()))
                .build();
    }

    private static void assertModuleTunnel(TunnelOption tunnel, List<String> integrity, List<String> ikeVersions,
                                           String logGroupArn) {
        assertEquals("clear", tunnel.dpdTimeoutAction());
        assertEquals("add", tunnel.startupAction());
        assertEquals(ikeVersions, tunnel.ikeVersions().stream().map(IKEVersionsListValue::value).toList());
        assertEquals(List.of(2, 14, 24), tunnel.phase1DHGroupNumbers().stream()
                .map(Phase1DHGroupNumbersListValue::value).toList());
        assertEquals(List.of(2, 5, 14, 24), tunnel.phase2DHGroupNumbers().stream()
                .map(Phase2DHGroupNumbersListValue::value).toList());
        assertEquals(List.of("AES128", "AES256-GCM-16"), tunnel.phase1EncryptionAlgorithms().stream()
                .map(Phase1EncryptionAlgorithmsListValue::value).toList());
        assertEquals(List.of("AES128", "AES256-GCM-16"), tunnel.phase2EncryptionAlgorithms().stream()
                .map(Phase2EncryptionAlgorithmsListValue::value).toList());
        assertEquals(integrity, tunnel.phase1IntegrityAlgorithms().stream()
                .map(Phase1IntegrityAlgorithmsListValue::value).toList());
        assertEquals(integrity, tunnel.phase2IntegrityAlgorithms().stream()
                .map(Phase2IntegrityAlgorithmsListValue::value).toList());
        assertTrue(tunnel.logOptions().cloudWatchLogOptions().logEnabled());
        assertEquals(logGroupArn, tunnel.logOptions().cloudWatchLogOptions().logGroupArn());
        assertEquals("json", tunnel.logOptions().cloudWatchLogOptions().logOutputFormat());
    }

    private static String vpc(Ec2Client ec2, String cidr) {
        return ec2.createVpc(r -> r.cidrBlock(cidr)).vpc().vpcId();
    }

    private static String customerGateway(Ec2Client ec2, String address, int asn) {
        return ec2.createCustomerGateway(r -> r.type(GatewayType.IPSEC_1).ipAddress(address).bgpAsn(asn))
                .customerGateway().customerGatewayId();
    }

    private static VpnGateway gateway(Ec2Client ec2, String id) {
        return ec2.describeVpnGateways(r -> r.vpnGatewayIds(id)).vpnGateways().get(0);
    }

    private static VpnConnection connection(Ec2Client ec2, String id) {
        return ec2.describeVpnConnections(r -> r.vpnConnectionIds(id)).vpnConnections().get(0);
    }

    private static List<String> gatewayIds(Ec2Client ec2, Filter... filters) {
        return ec2.describeVpnGateways(r -> r.filters(filters)).vpnGateways().stream()
                .map(VpnGateway::vpnGatewayId).toList();
    }

    private static List<String> connectionIds(Ec2Client ec2, Filter... filters) {
        return ec2.describeVpnConnections(r -> r.filters(filters)).vpnConnections().stream()
                .map(VpnConnection::vpnConnectionId).toList();
    }

    private static Filter filter(String name, String value) {
        return Filter.builder().name(name).values(value).build();
    }

    private static List<String> attachments(VpnGateway gateway) {
        return gateway.vpcAttachments().stream()
                .map(attachment -> attachment.vpcId() + "=" + attachment.stateAsString()).toList();
    }

    private static List<String> routes(VpnConnection connection) {
        return connection.routes().stream()
                .map(route -> route.destinationCidrBlock() + "=" + route.stateAsString()).sorted().toList();
    }

    private static List<String> tags(List<Tag> tags) {
        return tags.stream().map(tag -> tag.key() + "=" + tag.value()).toList();
    }

    private static RouteTable table(Ec2Client ec2, String id) {
        return ec2.describeRouteTables(r -> r.routeTableIds(id)).routeTables().get(0);
    }

    private static Route route(Ec2Client ec2, String tableId, String destination) {
        return table(ec2, tableId).routes().stream()
                .filter(route -> destination.equals(route.destinationCidrBlock())).findFirst().orElseThrow();
    }

    private static List<String> propagating(Ec2Client ec2, String tableId) {
        return table(ec2, tableId).propagatingVgws().stream().map(vgw -> vgw.gatewayId()).toList();
    }

    private static TagDescription describeTag(Ec2Client ec2, String id) {
        return ec2.describeTags(r -> r.filters(Filter.builder().name("resource-id").values(id).build()))
                .tags().get(0);
    }

    private static String error(Executable call) {
        return assertThrows(Ec2Exception.class, call).awsErrorDetails().errorCode();
    }

    private static Ec2Client ec2(String account) {
        return AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
    }
}
