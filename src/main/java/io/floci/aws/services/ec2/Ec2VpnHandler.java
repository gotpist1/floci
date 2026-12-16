package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpnConnection;
import io.floci.aws.services.ec2.model.VpnConnection.Tunnel;
import io.floci.aws.services.ec2.model.VpnGateway;
import io.floci.aws.services.ec2.model.VpnGateway.Attachment;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static io.floci.aws.services.ec2.Ec2QueryProtocol.anyParamStartsWith;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.boolParam;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.booleanResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.endResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getFiltersList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.intParam;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.startResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.tagSetXml;

/**
 * The wire shapes of the Site-to-Site VPN operations, reached through {@link Ec2QueryHandler}: virtual private
 * gateways, VPN connections, their static routes and route propagation.
 */
class Ec2VpnHandler {

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private static final Set<String> GATEWAY_FILTERS = Set.of("amazon-side-asn", "attachment.state",
            "attachment.vpc-id", "availability-zone", "state", "tag-key", "tag-value", "type", "vpn-gateway-id");
    private static final Set<String> CONNECTION_FILTERS = Set.of("bgp-asn", "customer-gateway-configuration",
            "customer-gateway-id", "state", "option.static-routes-only", "route.destination-cidr-block", "tag-key",
            "tag-value", "transit-gateway-id", "type", "vpn-connection-id", "vpn-gateway-id");

    private final Ec2VpnService vpn;
    private final Ec2Service ec2;

    Ec2VpnHandler(Ec2VpnService vpn, Ec2Service ec2) {
        this.vpn = vpn;
        this.ec2 = ec2;
    }

    // ─── Virtual private gateways ──────────────────────────────────────────────

    Response createGateway(MultivaluedMap<String, String> p, String region, List<Tag> tags) {
        Ec2QueryHandler.checkDryRun(p, "Type");
        VpnGateway created = vpn.createGateway(region, new Ec2VpnService.CreateGatewayRequest(
                p.getFirst("Type"), longParam(p, "AmazonSideAsn"), p.getFirst("AvailabilityZone")), tags);
        XmlBuilder xml = startResponse("CreateVpnGateway").start("vpnGateway");
        gateway(xml, created, ec2.resourceTags(region, created.vpnGatewayId()));
        xml.end("vpnGateway");
        return endResponse(xml, "CreateVpnGateway");
    }

    Response describeGateways(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p);
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        Ec2Service.requireSupportedFilters(filters.stream().map(Map.Entry::getKey).toList(), GATEWAY_FILTERS);
        List<VpnGateway> matching = vpn.describeGateways(region, getList(p, "VpnGatewayId"),
                gateway -> filters.stream().allMatch(filter -> matches(region, gateway, filter.getKey(),
                        filter.getValue())));
        XmlBuilder xml = startResponse("DescribeVpnGateways").start("vpnGatewaySet");
        for (VpnGateway gateway : matching) {
            xml.start("item");
            gateway(xml, gateway, ec2.resourceTags(region, gateway.vpnGatewayId()));
            xml.end("item");
        }
        xml.end("vpnGatewaySet");
        return endResponse(xml, "DescribeVpnGateways");
    }

    Response attachGateway(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpcId", "VpnGatewayId");
        Attachment attachment = vpn.attachGateway(region, required(p, "VpnGatewayId"), required(p, "VpcId"));
        XmlBuilder xml = startResponse("AttachVpnGateway").start("attachment")
                .elem("vpcId", attachment.vpcId()).elem("state", attachment.state()).end("attachment");
        return endResponse(xml, "AttachVpnGateway");
    }

    Response detachGateway(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpcId", "VpnGatewayId");
        vpn.detachGateway(region, required(p, "VpnGatewayId"), required(p, "VpcId"));
        return booleanResponse("DetachVpnGateway");
    }

    Response deleteGateway(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpnGatewayId");
        vpn.deleteGateway(region, required(p, "VpnGatewayId"));
        return booleanResponse("DeleteVpnGateway");
    }

    Response enablePropagation(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "GatewayId", "RouteTableId");
        vpn.setPropagation(region, required(p, "RouteTableId"), required(p, "GatewayId"), true);
        return booleanResponse("EnableVgwRoutePropagation");
    }

    Response disablePropagation(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "GatewayId", "RouteTableId");
        vpn.setPropagation(region, required(p, "RouteTableId"), required(p, "GatewayId"), false);
        return booleanResponse("DisableVgwRoutePropagation");
    }

    // ─── Connections ───────────────────────────────────────────────────────────

    Response createConnection(MultivaluedMap<String, String> p, String region, List<Tag> tags) {
        Ec2QueryHandler.checkDryRun(p, "CustomerGatewayId", "Type");
        requireNoKeyExchangeExtensions(p);
        Ec2VpnService.CreateConnectionRequest request = new Ec2VpnService.CreateConnectionRequest(
                p.getFirst("Type"), p.getFirst("CustomerGatewayId"), p.getFirst("VpnGatewayId"),
                p.getFirst("TransitGatewayId"), p.getFirst("VpnConcentratorId"), p.getFirst("PreSharedKeyStorage"),
                optionsSpec(p));
        VpnConnection created = vpn.createConnection(region, request, tags);
        return connectionResponse("CreateVpnConnection", region, created);
    }

    Response describeConnections(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p);
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        Ec2Service.requireSupportedFilters(filters.stream().map(Map.Entry::getKey).toList(), CONNECTION_FILTERS);
        List<VpnConnection> matching = vpn.describeConnections(region, getList(p, "VpnConnectionId"),
                connection -> filters.stream().allMatch(filter -> matches(region, connection, filter.getKey(),
                        filter.getValue())));
        XmlBuilder xml = startResponse("DescribeVpnConnections").start("vpnConnectionSet");
        for (VpnConnection connection : matching) {
            xml.start("item");
            connection(xml, connection, ec2.resourceTags(region, connection.vpnConnectionId()));
            xml.end("item");
        }
        xml.end("vpnConnectionSet");
        return endResponse(xml, "DescribeVpnConnections");
    }

    Response modifyTunnelOptions(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpnConnectionId", "VpnTunnelOutsideIpAddress");
        requireNoKeyExchangeExtensions(p);
        VpnConnection modified = vpn.modifyTunnelOptions(region, required(p, "VpnConnectionId"),
                required(p, "VpnTunnelOutsideIpAddress"), tunnelSpec(p, "TunnelOptions."));
        return connectionResponse("ModifyVpnTunnelOptions", region, modified);
    }

    Response modifyConnectionOptions(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpnConnectionId");
        boolean ipv6 = p.getFirst("LocalIpv6NetworkCidr") != null || p.getFirst("RemoteIpv6NetworkCidr") != null;
        VpnConnection modified = vpn.modifyConnectionOptions(region, required(p, "VpnConnectionId"),
                p.getFirst("LocalIpv4NetworkCidr"), p.getFirst("RemoteIpv4NetworkCidr"), ipv6,
                p.getFirst("TunnelBandwidth"));
        return connectionResponse("ModifyVpnConnectionOptions", region, modified);
    }

    Response modifyConnection(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpnConnectionId");
        VpnConnection modified = vpn.modifyConnection(region, required(p, "VpnConnectionId"),
                p.getFirst("CustomerGatewayId"), p.getFirst("VpnGatewayId"), p.getFirst("TransitGatewayId"));
        return connectionResponse("ModifyVpnConnection", region, modified);
    }

    Response createConnectionRoute(MultivaluedMap<String, String> p, String region) {
        vpn.createConnectionRoute(region, required(p, "VpnConnectionId"), required(p, "DestinationCidrBlock"));
        return booleanResponse("CreateVpnConnectionRoute");
    }

    Response deleteConnectionRoute(MultivaluedMap<String, String> p, String region) {
        vpn.deleteConnectionRoute(region, required(p, "VpnConnectionId"), required(p, "DestinationCidrBlock"));
        return booleanResponse("DeleteVpnConnectionRoute");
    }

    Response deleteConnection(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpnConnectionId");
        vpn.deleteConnection(region, required(p, "VpnConnectionId"));
        return booleanResponse("DeleteVpnConnection");
    }

    private Response connectionResponse(String action, String region, VpnConnection connection) {
        XmlBuilder xml = startResponse(action).start("vpnConnection");
        connection(xml, connection, ec2.resourceTags(region, connection.vpnConnectionId()));
        xml.end("vpnConnection");
        return endResponse(xml, action);
    }

    // ─── Filters ───────────────────────────────────────────────────────────────

    private boolean matches(String region, VpnGateway gateway, String filter, List<String> values) {
        return switch (filter) {
            case "amazon-side-asn" -> Ec2Service.matchesFilterValue(values, String.valueOf(gateway.amazonSideAsn()));
            case "attachment.state" -> gateway.attachments().stream()
                    .anyMatch(attachment -> Ec2Service.matchesFilterValue(values, attachment.state()));
            case "attachment.vpc-id" -> gateway.attachments().stream()
                    .anyMatch(attachment -> Ec2Service.matchesFilterValue(values, attachment.vpcId()));
            case "availability-zone" -> gateway.availabilityZone() != null
                    && Ec2Service.matchesFilterValue(values, gateway.availabilityZone());
            case "state" -> Ec2Service.matchesFilterValue(values, gateway.state());
            case "type" -> Ec2Service.matchesFilterValue(values, gateway.type());
            case "vpn-gateway-id" -> Ec2Service.matchesFilterValue(values, gateway.vpnGatewayId());
            default -> matchesTags(ec2.resourceTags(region, gateway.vpnGatewayId()), filter, values);
        };
    }

    private boolean matches(String region, VpnConnection connection, String filter, List<String> values) {
        return switch (filter) {
            case "bgp-asn" -> connection.customerGatewayAsn() != null
                    && Ec2Service.matchesFilterValue(values, String.valueOf(connection.customerGatewayAsn()));
            case "customer-gateway-configuration" ->
                    Ec2Service.matchesFilterValue(values, customerGatewayConfiguration(connection));
            case "customer-gateway-id" -> Ec2Service.matchesFilterValue(values, connection.customerGatewayId());
            case "state" -> Ec2Service.matchesFilterValue(values, connection.state());
            case "option.static-routes-only" ->
                    Ec2Service.matchesFilterValue(values, String.valueOf(connection.options().staticRoutesOnly()));
            case "route.destination-cidr-block" -> connection.routes().stream()
                    .anyMatch(route -> Ec2Service.matchesFilterValue(values, route.destinationCidrBlock()));
            case "transit-gateway-id" -> false;
            case "type" -> Ec2Service.matchesFilterValue(values, connection.type());
            case "vpn-connection-id" -> Ec2Service.matchesFilterValue(values, connection.vpnConnectionId());
            case "vpn-gateway-id" -> connection.vpnGatewayId() != null
                    && Ec2Service.matchesFilterValue(values, connection.vpnGatewayId());
            default -> matchesTags(ec2.resourceTags(region, connection.vpnConnectionId()), filter, values);
        };
    }

    private static boolean matchesTags(List<Tag> tags, String filter, List<String> values) {
        if ("tag-value".equals(filter)) {
            return tags.stream().anyMatch(tag -> Ec2Service.matchesFilterValue(values, tag.getValue()));
        }
        return Ec2Service.matchesTagFilter(tags, filter, values, Ec2Service::matchesFilterValue);
    }

    // ─── Request parsing ───────────────────────────────────────────────────────

    private static Ec2VpnService.OptionsSpec optionsSpec(MultivaluedMap<String, String> p) {
        List<Ec2VpnService.TunnelSpec> tunnels = new ArrayList<>();
        // Every position, so a request that names only the second tunnel still reaches it.
        for (int i = 1; i <= Ec2VpnService.MAX_TUNNELS + 1; i++) {
            if (anyParamStartsWith(p, "Options.TunnelOptions." + i + ".")) {
                while (tunnels.size() < i - 1) {
                    tunnels.add(Ec2VpnService.TunnelSpec.NONE);
                }
                tunnels.add(tunnelSpec(p, "Options.TunnelOptions." + i + "."));
            }
        }
        boolean ipv6 = p.getFirst("Options.LocalIpv6NetworkCidr") != null
                || p.getFirst("Options.RemoteIpv6NetworkCidr") != null
                || p.keySet().stream().anyMatch(name -> name.contains(".TunnelInsideIpv6Cidr"));
        return new Ec2VpnService.OptionsSpec(boolParam(p, "Options.StaticRoutesOnly"),
                boolParam(p, "Options.EnableAcceleration"), p.getFirst("Options.LocalIpv4NetworkCidr"),
                p.getFirst("Options.RemoteIpv4NetworkCidr"), p.getFirst("Options.TunnelInsideIpVersion"),
                p.getFirst("Options.OutsideIpAddressType"), p.getFirst("Options.TunnelBandwidth"), ipv6, tunnels);
    }

    private static Ec2VpnService.TunnelSpec tunnelSpec(MultivaluedMap<String, String> p, String prefix) {
        return new Ec2VpnService.TunnelSpec(p.getFirst(prefix + "TunnelInsideCidr"),
                p.getFirst(prefix + "PreSharedKey"), intParam(p, prefix + "Phase1LifetimeSeconds"),
                intParam(p, prefix + "Phase2LifetimeSeconds"), intParam(p, prefix + "RekeyMarginTimeSeconds"),
                intParam(p, prefix + "RekeyFuzzPercentage"), intParam(p, prefix + "ReplayWindowSize"),
                intParam(p, prefix + "DPDTimeoutSeconds"), p.getFirst(prefix + "DPDTimeoutAction"),
                values(p, prefix + "Phase1EncryptionAlgorithm", Function.identity()),
                values(p, prefix + "Phase2EncryptionAlgorithm", Function.identity()),
                values(p, prefix + "Phase1IntegrityAlgorithm", Function.identity()),
                values(p, prefix + "Phase2IntegrityAlgorithm", Function.identity()),
                values(p, prefix + "Phase1DHGroupNumber", Ec2VpnHandler::number),
                values(p, prefix + "Phase2DHGroupNumber", Ec2VpnHandler::number),
                values(p, prefix + "IKEVersion", Function.identity()), p.getFirst(prefix + "StartupAction"),
                boolParam(p, prefix + "LogOptions.CloudWatchLogOptions.LogEnabled"),
                p.getFirst(prefix + "LogOptions.CloudWatchLogOptions.LogGroupArn"),
                p.getFirst(prefix + "LogOptions.CloudWatchLogOptions.LogOutputFormat"),
                boolParam(p, prefix + "EnableTunnelLifecycleControl"));
    }

    /** The {@code name.N.Value} entries, or null when the request gives none: an absent list keeps what the tunnel has. */
    private static <T> List<T> values(MultivaluedMap<String, String> p, String name, Function<String, T> convert) {
        List<T> result = new ArrayList<>();
        for (int i = 1; p.getFirst(name + "." + i + ".Value") != null; i++) {
            result.add(convert.apply(p.getFirst(name + "." + i + ".Value")));
        }
        return result.isEmpty() ? null : result;
    }

    private static Integer number(String value) {
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", "Value (" + value + ") is not a valid integer.", 400);
        }
    }

    private static void requireNoKeyExchangeExtensions(MultivaluedMap<String, String> p) {
        if (p.keySet().stream().anyMatch(name -> name.contains("AdditionalKeyExchange"))) {
            throw new AwsException("UnsupportedOperation",
                    "Additional key exchanges (post-quantum) are not supported.", 400);
        }
    }

    private static String required(MultivaluedMap<String, String> p, String name) {
        String value = p.getFirst(name);
        if (value == null || value.isBlank()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter " + name, 400);
        }
        return value;
    }

    private static Long longParam(MultivaluedMap<String, String> p, String name) {
        String value = p.getFirst(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", name + " is not a valid integer.", 400);
        }
    }

    // ─── Response shapes ───────────────────────────────────────────────────────

    private static void gateway(XmlBuilder xml, VpnGateway gateway, List<Tag> tags) {
        xml.elem("vpnGatewayId", gateway.vpnGatewayId())
                .elem("state", gateway.state())
                .elem("type", gateway.type())
                .elem("availabilityZone", gateway.availabilityZone())
                .start("attachments");
        for (Attachment attachment : gateway.attachments()) {
            xml.start("item").elem("vpcId", attachment.vpcId()).elem("state", attachment.state()).end("item");
        }
        xml.end("attachments")
                .elem("amazonSideAsn", String.valueOf(gateway.amazonSideAsn()))
                .raw(tagSetXml(tags));
    }

    private static void connection(XmlBuilder xml, VpnConnection connection, List<Tag> tags) {
        xml.elem("vpnConnectionId", connection.vpnConnectionId())
                .elem("state", connection.state())
                .elem("customerGatewayConfiguration", customerGatewayConfiguration(connection))
                .elem("type", connection.type())
                .elem("customerGatewayId", connection.customerGatewayId())
                .elem("vpnGatewayId", connection.vpnGatewayId())
                .elem("category", "VPN")
                .start("vgwTelemetry");
        for (Tunnel tunnel : connection.tunnels()) {
            xml.start("item")
                    .elem("outsideIpAddress", tunnel.outsideIpAddress())
                    .elem("status", "DOWN")
                    .elem("lastStatusChange", TIME.format(connection.createdAt()))
                    .elem("statusMessage", "IPSEC IS DOWN")
                    .elem("acceptedRouteCount", 0)
                    .end("item");
        }
        xml.end("vgwTelemetry")
                .start("options")
                .elem("enableAcceleration", connection.options().enableAcceleration())
                .elem("staticRoutesOnly", connection.options().staticRoutesOnly())
                .elem("localIpv4NetworkCidr", connection.options().localIpv4NetworkCidr())
                .elem("remoteIpv4NetworkCidr", connection.options().remoteIpv4NetworkCidr())
                .elem("outsideIpAddressType", connection.options().outsideIpAddressType())
                .elem("tunnelInsideIpVersion", connection.options().tunnelInsideIpVersion())
                .start("tunnelOptionSet");
        for (Tunnel tunnel : connection.tunnels()) {
            xml.start("item");
            tunnel(xml, tunnel);
            xml.end("item");
        }
        xml.end("tunnelOptionSet")
                .elem("tunnelBandwidth", connection.options().tunnelBandwidth())
                .end("options")
                .start("routes");
        for (VpnConnection.StaticRoute route : connection.routes()) {
            xml.start("item")
                    .elem("destinationCidrBlock", route.destinationCidrBlock())
                    .elem("source", "Static")
                    .elem("state", route.state())
                    .end("item");
        }
        xml.end("routes").raw(tagSetXml(tags));
    }

    private static void tunnel(XmlBuilder xml, Tunnel tunnel) {
        xml.elem("outsideIpAddress", tunnel.outsideIpAddress())
                .elem("tunnelInsideCidr", tunnel.insideCidr())
                .elem("preSharedKey", tunnel.preSharedKey())
                .elem("phase1LifetimeSeconds", tunnel.phase1LifetimeSeconds())
                .elem("phase2LifetimeSeconds", tunnel.phase2LifetimeSeconds())
                .elem("rekeyMarginTimeSeconds", tunnel.rekeyMarginTimeSeconds())
                .elem("rekeyFuzzPercentage", tunnel.rekeyFuzzPercentage())
                .elem("replayWindowSize", tunnel.replayWindowSize())
                .elem("dpdTimeoutSeconds", tunnel.dpdTimeoutSeconds())
                .elem("dpdTimeoutAction", tunnel.dpdTimeoutAction());
        valueSet(xml, "phase1EncryptionAlgorithmSet", tunnel.phase1EncryptionAlgorithms());
        valueSet(xml, "phase2EncryptionAlgorithmSet", tunnel.phase2EncryptionAlgorithms());
        valueSet(xml, "phase1IntegrityAlgorithmSet", tunnel.phase1IntegrityAlgorithms());
        valueSet(xml, "phase2IntegrityAlgorithmSet", tunnel.phase2IntegrityAlgorithms());
        valueSet(xml, "phase1DHGroupNumberSet", tunnel.phase1DhGroupNumbers());
        valueSet(xml, "phase2DHGroupNumberSet", tunnel.phase2DhGroupNumbers());
        valueSet(xml, "ikeVersionSet", tunnel.ikeVersions());
        xml.elem("startupAction", tunnel.startupAction())
                .start("logOptions").start("cloudWatchLogOptions")
                .elem("logEnabled", tunnel.logEnabled())
                .elem("logGroupArn", tunnel.logGroupArn())
                .elem("logOutputFormat", tunnel.logOutputFormat())
                .end("cloudWatchLogOptions").end("logOptions")
                .elem("enableTunnelLifecycleControl", tunnel.enableTunnelLifecycleControl());
    }

    private static void valueSet(XmlBuilder xml, String name, List<?> values) {
        xml.start(name);
        for (Object value : values) {
            xml.start("item").elem("value", String.valueOf(value)).end("item");
        }
        xml.end(name);
    }

    /**
     * What AWS gives the customer to configure the device: both tunnels' addresses, inside addresses, pre-shared
     * keys and the first policy each permits, in the {@code vpn_connection} document the Terraform provider and the
     * console's configuration download read. Minimal: the IKE and IPsec parameters are the strongest policy the
     * tunnel permits, with the device settings AWS prints (DPD, MSS) at their usual values.
     */
    static String customerGatewayConfiguration(VpnConnection connection) {
        // XmlBuilder opens an element without attributes, and the root carries the connection id.
        StringBuilder document = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .append("<vpn_connection id=\"").append(connection.vpnConnectionId()).append("\">")
                .append(new XmlBuilder()
                        .elem("customer_gateway_id", connection.customerGatewayId())
                        .elem("vpn_gateway_id", connection.vpnGatewayId())
                        .elem("vpn_connection_type", connection.type())
                        .build());
        for (Tunnel tunnel : connection.tunnels()) {
            document.append(tunnelConfiguration(connection, tunnel));
        }
        return document.append("</vpn_connection>").toString();
    }

    private static String tunnelConfiguration(VpnConnection connection, Tunnel tunnel) {
        long base = Ec2VpnService.ipv4(tunnel.insideCidr().substring(0, tunnel.insideCidr().indexOf('/')));
        String awsInside = Ec2VpnService.ipv4String(base + 1);
        String customerInside = Ec2VpnService.ipv4String(base + 2);
        long amazonAsn = connection.amazonSideAsn() == null ? Ec2VpnService.DEFAULT_AMAZON_SIDE_ASN
                : connection.amazonSideAsn();
        XmlBuilder xml = new XmlBuilder().start("ipsec_tunnel").start("customer_gateway")
                .start("tunnel_outside_address").elem("ip_address", connection.customerGatewayAddress())
                .end("tunnel_outside_address");
        insideAddress(xml, customerInside);
        bgp(xml, connection.customerGatewayAsn());
        xml.end("customer_gateway").start("vpn_gateway")
                .start("tunnel_outside_address").elem("ip_address", tunnel.outsideIpAddress())
                .end("tunnel_outside_address");
        insideAddress(xml, awsInside);
        bgp(xml, amazonAsn);
        xml.end("vpn_gateway");

        String integrity = ikeIntegrity(tunnel.phase1IntegrityAlgorithms().getFirst());
        xml.start("ike")
                .elem("authentication_protocol", integrity)
                .elem("encryption_protocol", encryption(tunnel.phase1EncryptionAlgorithms().getFirst()))
                .elem("lifetime", tunnel.phase1LifetimeSeconds())
                .elem("perfect_forward_secrecy", "group" + tunnel.phase1DhGroupNumbers().getFirst())
                .elem("mode", "main")
                .elem("pre_shared_key", tunnel.preSharedKey())
                .end("ike");
        xml.start("ipsec")
                .elem("protocol", "esp")
                .elem("authentication_protocol", ipsecIntegrity(tunnel.phase2IntegrityAlgorithms().getFirst()))
                .elem("encryption_protocol", encryption(tunnel.phase2EncryptionAlgorithms().getFirst()))
                .elem("lifetime", tunnel.phase2LifetimeSeconds())
                .elem("perfect_forward_secrecy", "group" + tunnel.phase2DhGroupNumbers().getFirst())
                .elem("mode", "tunnel")
                .elem("clear_df_bit", true)
                .elem("fragmentation_before_encryption", true)
                .elem("tcp_mss_adjustment", 1379)
                .start("dead_peer_detection")
                .elem("interval", 10)
                .elem("retries", 3)
                .end("dead_peer_detection")
                .end("ipsec");
        return xml.end("ipsec_tunnel").build();
    }

    private static void insideAddress(XmlBuilder xml, String address) {
        xml.start("tunnel_inside_address")
                .elem("ip_address", address)
                .elem("network_mask", "255.255.255.252")
                .elem("network_cidr", 30)
                .end("tunnel_inside_address");
    }

    private static void bgp(XmlBuilder xml, Long asn) {
        if (asn != null) {
            xml.start("bgp").elem("asn", asn).elem("hold_time", 30).end("bgp");
        }
    }

    private static String encryption(String algorithm) {
        return switch (algorithm) {
            case "AES128" -> "aes-128-cbc";
            case "AES256" -> "aes-256-cbc";
            case "AES128-GCM-16" -> "aes-128-gcm-16";
            default -> "aes-256-gcm-16";
        };
    }

    private static String ikeIntegrity(String algorithm) {
        return "SHA1".equals(algorithm) ? "sha1" : algorithm.toLowerCase(Locale.ROOT);
    }

    private static String ipsecIntegrity(String algorithm) {
        return switch (algorithm) {
            case "SHA1" -> "hmac-sha1-96";
            case "SHA2-256" -> "hmac-sha2-256-128";
            case "SHA2-384" -> "hmac-sha2-384-192";
            default -> "hmac-sha2-512-256";
        };
    }
}
