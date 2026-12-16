package com.floci.test;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CloudWatchLogOptionsSpecification;
import software.amazon.awssdk.services.ec2.model.DescribeVpnConnectionsRequest;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.GatewayType;
import software.amazon.awssdk.services.ec2.model.IKEVersionsRequestListValue;
import software.amazon.awssdk.services.ec2.model.Route;
import software.amazon.awssdk.services.ec2.model.TunnelOption;
import software.amazon.awssdk.services.ec2.model.VpnConnection;
import software.amazon.awssdk.services.ec2.model.VpnGateway;
import software.amazon.awssdk.services.ec2.model.VpnTunnelOptionsSpecification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Ec2VpnTest {

    private static final String CUSTOMER_NETWORK = "172.22.0.0/24";

    @Test
    @DisplayName("A Site-to-Site VPN: gateways, connection with tunnel options, static routes and a route to the gateway")
    void siteToSiteVpnWithSdk() {
        try (Ec2Client ec2 = TestFixtures.ec2Client()) {
            String vpcId = ec2.createVpc(r -> r.cidrBlock("10.151.0.0/16")).vpc().vpcId();
            String routeTableId = ec2.createRouteTable(r -> r.vpcId(vpcId)).routeTable().routeTableId();
            String customerGatewayId = ec2.createCustomerGateway(r -> r.type(GatewayType.IPSEC_1)
                    .ipAddress("203.0.113.12").bgpAsn(65000)).customerGateway().customerGatewayId();
            String vgwId = ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1)).vpnGateway().vpnGatewayId();
            String vpnId = null;
            boolean attached = false;
            try {
                ec2.attachVpnGateway(r -> r.vpnGatewayId(vgwId).vpcId(vpcId));
                attached = true;
                VpnGateway gateway = ec2.describeVpnGateways(r -> r.vpnGatewayIds(vgwId)).vpnGateways().get(0);
                assertThat(gateway.stateAsString()).isEqualTo("available");
                assertThat(gateway.vpcAttachments()).singleElement().satisfies(attachment -> {
                    assertThat(attachment.vpcId()).isEqualTo(vpcId);
                    assertThat(attachment.stateAsString()).isEqualTo("attached");
                });
                assertThatThrownBy(() -> ec2.deleteVpc(r -> r.vpcId(vpcId))).isInstanceOfSatisfying(Ec2Exception.class,
                        error -> assertThat(error.awsErrorDetails().errorCode()).isEqualTo("DependencyViolation"));

                vpnId = ec2.createVpnConnection(r -> r.type("ipsec.1").customerGatewayId(customerGatewayId)
                        .vpnGatewayId(vgwId).options(o -> o.staticRoutesOnly(true)
                                .localIpv4NetworkCidr(CUSTOMER_NETWORK).remoteIpv4NetworkCidr("10.151.0.0/16")
                                .tunnelOptions(tunnel("ikev2"), tunnel("ikev1"))))
                        .vpnConnection().vpnConnectionId();
                final String connectionId = vpnId;
                VpnConnection connection = ec2.describeVpnConnections(r -> r.vpnConnectionIds(connectionId))
                        .vpnConnections().get(0);
                assertThat(connection.stateAsString()).isEqualTo("available");
                assertThat(connection.vpnGatewayId()).isEqualTo(vgwId);
                assertThat(connection.customerGatewayId()).isEqualTo(customerGatewayId);
                assertThat(connection.options().staticRoutesOnly()).isTrue();
                assertThat(connection.options().tunnelOptions()).hasSize(2);
                TunnelOption first = connection.options().tunnelOptions().get(0);
                TunnelOption second = connection.options().tunnelOptions().get(1);
                assertThat(first.outsideIpAddress()).isNotEqualTo(second.outsideIpAddress());
                assertThat(first.ikeVersions()).extracting(v -> v.value()).containsExactly("ikev2");
                assertThat(second.ikeVersions()).extracting(v -> v.value()).containsExactly("ikev1");
                assertThat(first.dpdTimeoutAction()).isEqualTo("clear");
                assertThat(first.logOptions().cloudWatchLogOptions().logEnabled()).isTrue();
                assertThat(first.preSharedKey()).hasSizeBetween(8, 64);
                assertThat(connection.vgwTelemetry()).hasSize(2)
                        .allSatisfy(telemetry -> assertThat(telemetry.statusAsString()).isEqualTo("DOWN"));
                assertThat(connection.customerGatewayConfiguration()).contains(first.outsideIpAddress());

                ec2.createVpnConnectionRoute(r -> r.vpnConnectionId(connectionId)
                        .destinationCidrBlock("172.22.1.0/24"));
                String routeState = ec2.describeVpnConnections(DescribeVpnConnectionsRequest.builder()
                        .vpnConnectionIds(connectionId).build()).vpnConnections().get(0).routes().get(0)
                        .stateAsString();
                assertThat(routeState).isIn("pending", "available");
                assertThat(ec2.describeVpnConnections(r -> r.vpnConnectionIds(connectionId)).vpnConnections().get(0)
                        .routes()).singleElement().satisfies(route -> {
                    assertThat(route.destinationCidrBlock()).isEqualTo("172.22.1.0/24");
                    assertThat(route.stateAsString()).isEqualTo("available");
                });

                ec2.createRoute(r -> r.routeTableId(routeTableId).destinationCidrBlock(CUSTOMER_NETWORK)
                        .gatewayId(vgwId));
                Route route = ec2.describeRouteTables(r -> r.routeTableIds(routeTableId)).routeTables().get(0)
                        .routes().stream().filter(candidate -> vgwId.equals(candidate.gatewayId())).findFirst()
                        .orElseThrow();
                assertThat(route.stateAsString()).isEqualTo("active");
                ec2.deleteRoute(r -> r.routeTableId(routeTableId).destinationCidrBlock(CUSTOMER_NETWORK));
            } finally {
                if (vpnId != null) {
                    final String connectionId = vpnId;
                    ec2.deleteVpnConnection(r -> r.vpnConnectionId(connectionId));
                }
                if (attached) {
                    ec2.detachVpnGateway(r -> r.vpnGatewayId(vgwId).vpcId(vpcId));
                }
                ec2.deleteVpnGateway(r -> r.vpnGatewayId(vgwId));
                ec2.deleteCustomerGateway(r -> r.customerGatewayId(customerGatewayId));
                ec2.deleteRouteTable(r -> r.routeTableId(routeTableId));
                ec2.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    private static VpnTunnelOptionsSpecification tunnel(String ikeVersion) {
        return VpnTunnelOptionsSpecification.builder()
                .dpdTimeoutAction("clear")
                .startupAction("add")
                .ikeVersions(IKEVersionsRequestListValue.builder().value(ikeVersion).build())
                .logOptions(l -> l.cloudWatchLogOptions(CloudWatchLogOptionsSpecification.builder()
                        .logEnabled(true)
                        .logGroupArn("arn:aws:logs:us-east-1:000000000000:log-group:/aws/vendedlogs/sdk-vpn")
                        .logOutputFormat("json").build()))
                .build();
    }
}
