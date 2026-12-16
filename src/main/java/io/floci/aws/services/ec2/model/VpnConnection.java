package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/**
 * A Site-to-Site VPN connection between a customer gateway and a virtual private gateway. {@code state} is
 * {@code available}, {@code deleting} after DeleteVpnConnection until the next read, then {@code deleted}, which Floci
 * keeps for an hour from {@code deletedAt}, as AWS keeps a deleted connection visible for a while. The customer
 * gateway's address and ASN and the virtual private gateway's ASN are copied when the connection is made or its
 * gateways change, as they are what the customer gateway configuration reports.
 */
@RegisterForReflection
public record VpnConnection(
        String vpnConnectionId,
        String state,
        String type,
        String customerGatewayId,
        String vpnGatewayId,
        Options options,
        List<Tunnel> tunnels,
        List<StaticRoute> routes,
        String customerGatewayAddress,
        Long customerGatewayAsn,
        Long amazonSideAsn,
        Instant createdAt,
        Instant deletedAt) {

    public static final String AVAILABLE = "available";
    public static final String DELETING = "deleting";
    public static final String DELETED = "deleted";
    public static final String ROUTE_PENDING = "pending";
    public static final String ROUTE_AVAILABLE = "available";
    public static final String ROUTE_DELETING = "deleting";

    /** The connection-wide options; the bandwidth and the outside address type are reported as AWS does. */
    @RegisterForReflection
    public record Options(
            boolean staticRoutesOnly,
            boolean enableAcceleration,
            String localIpv4NetworkCidr,
            String remoteIpv4NetworkCidr,
            String tunnelInsideIpVersion,
            String outsideIpAddressType,
            String tunnelBandwidth) {
    }

    /** One tunnel: its addresses, its pre-shared key and the IKE and IPsec policy it permits. */
    @RegisterForReflection
    public record Tunnel(
            String outsideIpAddress,
            String insideCidr,
            String preSharedKey,
            Integer phase1LifetimeSeconds,
            Integer phase2LifetimeSeconds,
            Integer rekeyMarginTimeSeconds,
            Integer rekeyFuzzPercentage,
            Integer replayWindowSize,
            Integer dpdTimeoutSeconds,
            String dpdTimeoutAction,
            List<String> phase1EncryptionAlgorithms,
            List<String> phase2EncryptionAlgorithms,
            List<String> phase1IntegrityAlgorithms,
            List<String> phase2IntegrityAlgorithms,
            List<Integer> phase1DhGroupNumbers,
            List<Integer> phase2DhGroupNumbers,
            List<String> ikeVersions,
            String startupAction,
            boolean logEnabled,
            String logGroupArn,
            String logOutputFormat,
            boolean enableTunnelLifecycleControl) {
    }

    /** A static route of the connection; the source is always {@code Static}. */
    @RegisterForReflection
    public record StaticRoute(String destinationCidrBlock, String state) {
    }

    public VpnConnection {
        tunnels = tunnels == null ? List.of() : List.copyOf(tunnels);
        routes = routes == null ? List.of() : List.copyOf(routes);
    }

    /** Derived from {@code state}; kept out of the stored form, which Jackson would otherwise write as a property. */
    @JsonIgnore
    public boolean isDeleted() {
        return DELETED.equals(state);
    }

    public VpnConnection withState(String newState, Instant newDeletedAt) {
        return new VpnConnection(vpnConnectionId, newState, type, customerGatewayId, vpnGatewayId, options, tunnels,
                routes, customerGatewayAddress, customerGatewayAsn, amazonSideAsn, createdAt, newDeletedAt);
    }

    public VpnConnection withRoutes(List<StaticRoute> newRoutes) {
        return new VpnConnection(vpnConnectionId, state, type, customerGatewayId, vpnGatewayId, options, tunnels,
                newRoutes, customerGatewayAddress, customerGatewayAsn, amazonSideAsn, createdAt, deletedAt);
    }

    public VpnConnection withTunnels(List<Tunnel> newTunnels) {
        return new VpnConnection(vpnConnectionId, state, type, customerGatewayId, vpnGatewayId, options, newTunnels,
                routes, customerGatewayAddress, customerGatewayAsn, amazonSideAsn, createdAt, deletedAt);
    }

    public VpnConnection withOptions(Options newOptions) {
        return new VpnConnection(vpnConnectionId, state, type, customerGatewayId, vpnGatewayId, newOptions, tunnels,
                routes, customerGatewayAddress, customerGatewayAsn, amazonSideAsn, createdAt, deletedAt);
    }

    public VpnConnection withGateways(String newCustomerGatewayId, String newVpnGatewayId, String newAddress,
                                      Long newCustomerAsn, Long newAmazonSideAsn) {
        return new VpnConnection(vpnConnectionId, state, type, newCustomerGatewayId, newVpnGatewayId, options, tunnels,
                routes, newAddress, newCustomerAsn, newAmazonSideAsn, createdAt, deletedAt);
    }
}
