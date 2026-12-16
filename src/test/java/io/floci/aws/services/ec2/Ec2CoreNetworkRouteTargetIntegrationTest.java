package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Route;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A VPC route whose target is a Cloud WAN core network: the ARN is stored as given, the core network belonging to
 * another account, and the route is active.
 */
@QuarkusTest
class Ec2CoreNetworkRouteTargetIntegrationTest {

    private static final String ACCOUNT = "210987654323";
    private static final String DESTINATION = "0.0.0.0/0";
    private static final String CORE_NETWORK_ARN =
            "arn:aws:networkmanager::111122223333:core-network/core-network-0123456789abcdef0";
    private static final String OTHER_CORE_NETWORK_ARN =
            "arn:aws:networkmanager::111122223333:core-network/core-network-0fedcba987654321";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();
    private Ec2Client client;
    private String table;

    @BeforeEach
    void createNetwork() {
        client = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.register(client::close);
        String vpc = client.createVpc(request -> request.cidrBlock("10.61.0.0/16")).vpc().vpcId();
        cleanup.register(() -> client.deleteVpc(request -> request.vpcId(vpc)));
        table = client.createRouteTable(request -> request.vpcId(vpc)).routeTable().routeTableId();
        cleanup.register(() -> client.deleteRouteTable(request -> request.routeTableId(table)));
    }

    @Test
    void aRouteToACoreNetworkIsActiveAndReportsItsArn() {
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock(DESTINATION)
                .coreNetworkArn(CORE_NETWORK_ARN));

        Route route = route();
        assertEquals(CORE_NETWORK_ARN, route.coreNetworkArn());
        assertEquals("active", route.stateAsString());
        assertEquals("CreateRoute", route.originAsString());
        assertNull(route.gatewayId());
        assertNull(route.transitGatewayId());
    }

    @Test
    void replaceRouteRepointsARouteToACoreNetworkAndBack() {
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock(DESTINATION)
                .coreNetworkArn(CORE_NETWORK_ARN));

        client.replaceRoute(request -> request.routeTableId(table).destinationCidrBlock(DESTINATION)
                .coreNetworkArn(OTHER_CORE_NETWORK_ARN));
        assertEquals(OTHER_CORE_NETWORK_ARN, route().coreNetworkArn());

        client.replaceRoute(request -> request.routeTableId(table).destinationCidrBlock(DESTINATION)
                .localTarget(true));
        assertNull(route().coreNetworkArn());
    }

    @Test
    void aCoreNetworkIsCountedAsTheRoutesOneTarget() {
        String gateway = client.createInternetGateway(request -> {}).internetGateway().internetGatewayId();
        cleanup.register(() -> client.deleteInternetGateway(request -> request.internetGatewayId(gateway)));

        Ec2Exception both = assertThrows(Ec2Exception.class, () -> client.createRoute(request -> request
                .routeTableId(table).destinationCidrBlock(DESTINATION).coreNetworkArn(CORE_NETWORK_ARN)
                .gatewayId(gateway)));
        Ec2Exception malformed = assertThrows(Ec2Exception.class, () -> client.createRoute(request -> request
                .routeTableId(table).destinationCidrBlock(DESTINATION).coreNetworkArn("core-network-1")));

        assertEquals("InvalidParameterCombination", both.awsErrorDetails().errorCode());
        assertEquals("InvalidParameterValue", malformed.awsErrorDetails().errorCode());
    }

    private Route route() {
        return client.describeRouteTables(request -> request.routeTableIds(table)).routeTables().get(0).routes()
                .stream().filter(route -> DESTINATION.equals(route.destinationCidrBlock())).findFirst().orElseThrow();
    }
}
