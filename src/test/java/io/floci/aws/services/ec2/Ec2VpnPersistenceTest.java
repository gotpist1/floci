package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.CustomerGateway;
import io.floci.aws.services.ec2.model.VpnConnection;
import io.floci.aws.services.ec2.model.VpnGateway;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.MutableClock;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the VPN stores write to disk must load back: a store that fails to load is moved aside as corrupt. */
class Ec2VpnPersistenceTest {

    private static final String REGION = "us-east-1";

    @Test
    void gatewaysConnectionsAndDeletedRowsSurviveARestart(@TempDir Path dir) {
        Ec2Service ec2 = Ec2ServiceFixtures.mockModeService();
        Ec2CustomerGatewayService customerGateways = new Ec2CustomerGatewayService(
                load(dir, "cgw.json", new TypeReference<Map<String, CustomerGateway>>() {}), ec2);
        Ec2VpnService service = vpn(dir, ec2, customerGateways);
        String customer = customerGateways.create(REGION, new Ec2CustomerGatewayService.CreateRequest("ipsec.1",
                "203.0.113.12", 65000, null, null, null), List.of()).customerGatewayId();
        String deletedCustomer = customerGateways.create(REGION, new Ec2CustomerGatewayService.CreateRequest(
                "ipsec.1", "203.0.113.13", 65000, null, null, null), List.of()).customerGatewayId();
        customerGateways.delete(REGION, deletedCustomer);
        VpnGateway gateway = service.createGateway(REGION,
                new Ec2VpnService.CreateGatewayRequest("ipsec.1", null, null), List.of());
        VpnGateway deletedGateway = service.createGateway(REGION,
                new Ec2VpnService.CreateGatewayRequest("ipsec.1", null, null), List.of());
        service.deleteGateway(REGION, deletedGateway.vpnGatewayId());
        VpnConnection connection = service.createConnection(REGION, new Ec2VpnService.CreateConnectionRequest(
                "ipsec.1", customer, gateway.vpnGatewayId(), null, null, null, new Ec2VpnService.OptionsSpec(true,
                null, null, null, null, null, null, false, List.of())), List.of());
        service.createConnectionRoute(REGION, connection.vpnConnectionId(), "172.23.1.0/24");
        VpnConnection deletedConnection = service.createConnection(REGION, new Ec2VpnService.CreateConnectionRequest(
                "ipsec.1", customer, gateway.vpnGatewayId(), null, null, null, Ec2VpnService.OptionsSpec.NONE),
                List.of());
        service.deleteConnection(REGION, deletedConnection.vpnConnectionId());
        flush(dir);

        Ec2CustomerGatewayService restoredCustomers = new Ec2CustomerGatewayService(
                load(dir, "cgw.json", new TypeReference<Map<String, CustomerGateway>>() {}), ec2);
        Ec2VpnService restored = vpn(dir, ec2, restoredCustomers);

        assertTrue(restoredCustomers.describe(REGION, List.of(deletedCustomer)).getFirst().isDeleted());
        List<VpnGateway> gateways = restored.describeGateways(REGION, List.of(), g -> true);
        assertEquals(List.of(gateway.vpnGatewayId(), deletedGateway.vpnGatewayId()).stream().sorted().toList(),
                gateways.stream().map(VpnGateway::vpnGatewayId).toList());
        assertTrue(gateways.stream().filter(g -> g.vpnGatewayId().equals(deletedGateway.vpnGatewayId()))
                .findFirst().orElseThrow().isDeleted());
        VpnConnection described = restored.describeConnections(REGION, List.of(connection.vpnConnectionId()),
                c -> true).getFirst();
        assertEquals(connection.tunnels(), described.tunnels());
        assertEquals(connection.options(), described.options());
        assertEquals("pending", described.routes().getFirst().state());
        assertEquals("deleting", restored.describeConnections(REGION, List.of(deletedConnection.vpnConnectionId()),
                c -> true).getFirst().state());
        assertFalse(Files.exists(dir.resolve("vgw.json.corrupt")), "the store must not be quarantined");
    }

    private static Ec2VpnService vpn(Path dir, Ec2Service ec2, Ec2CustomerGatewayService customerGateways) {
        return new Ec2VpnService(load(dir, "vgw.json", new TypeReference<Map<String, VpnGateway>>() {}),
                load(dir, "vpn.json", new TypeReference<Map<String, VpnConnection>>() {}), ec2, customerGateways,
                new MutableClock());
    }

    private static <V> StorageBackend<String, V> load(Path dir, String file, TypeReference<Map<String, V>> type) {
        PersistentStorage<String, V> backend = new PersistentStorage<>(dir.resolve(file), type);
        backend.load();
        return backend;
    }

    private static void flush(Path dir) {
        // PersistentStorage writes through on put; this only asserts the files exist before the reload.
        assertTrue(Files.exists(dir.resolve("vgw.json")) && Files.exists(dir.resolve("vpn.json"))
                && Files.exists(dir.resolve("cgw.json")));
    }
}
