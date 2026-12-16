package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.CustomerGateway;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpnConnection;
import io.floci.aws.services.ec2.model.VpnConnection.Options;
import io.floci.aws.services.ec2.model.VpnConnection.StaticRoute;
import io.floci.aws.services.ec2.model.VpnConnection.Tunnel;
import io.floci.aws.services.ec2.model.VpnGateway;
import io.floci.aws.services.ec2.model.VpnGateway.Attachment;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static io.floci.aws.services.ec2.Ec2Ids.randomHex;

/**
 * Site-to-Site VPN: virtual private gateways, the connections between them and a customer gateway, and the static
 * routes of a connection. A configuration registry: no tunnel is established, so a connection's tunnels report
 * {@code DOWN}, as AWS reports a tunnel whose customer gateway device never connected.
 *
 * <p>Gateways and connections are {@code available} from creation. A detached gateway attachment is reported
 * {@code detached} once and then dropped, a deleted gateway or connection is kept in the {@code deleted} state for an
 * hour, as AWS keeps it visible, and a static route is {@code pending} until the next read of its connection, then
 * {@code available}; a deleted route is {@code deleting} for one read, then gone.
 *
 * <p>The reads that EC2 makes while it holds its own locks ({@link #hasVpcDependency}, {@link #requireRoutable})
 * take no lock of this service. A gateway can be attached to a VPC between the check and the write of a route to it;
 * that narrow race is accepted.
 */
@ApplicationScoped
public class Ec2VpnService implements Ec2TaggableResourceProvider, VpcDependencyProvider, Ec2RouteTargetProvider,
        Ec2CustomerGatewayUsage {

    static final String TYPE_IPSEC_1 = "ipsec.1";
    static final String GATEWAY_PREFIX = "vgw";
    static final String CONNECTION_PREFIX = "vpn";
    static final long DEFAULT_AMAZON_SIDE_ASN = 64512L;
    static final Duration DELETED_RETENTION = Duration.ofHours(1);
    static final int MAX_TUNNELS = 2;

    private static final long MIN_ASN_16 = 64512L;
    private static final long MAX_ASN_16 = 65534L;
    private static final long MIN_ASN_32 = 4_200_000_000L;
    private static final long MAX_ASN_32 = 4_294_967_294L;

    /** AWS's defaults for what a tunnel option leaves out. */
    static final List<String> DEFAULT_ENCRYPTION = List.of("AES128", "AES256", "AES128-GCM-16", "AES256-GCM-16");
    static final List<String> DEFAULT_INTEGRITY = List.of("SHA1", "SHA2-256", "SHA2-384", "SHA2-512");
    static final List<Integer> DEFAULT_PHASE1_DH = List.of(2, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24);
    static final List<Integer> DEFAULT_PHASE2_DH = List.of(2, 5, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24);
    static final List<String> DEFAULT_IKE_VERSIONS = List.of("ikev1", "ikev2");
    private static final Set<String> ENCRYPTION = Set.copyOf(DEFAULT_ENCRYPTION);
    private static final Set<String> INTEGRITY = Set.copyOf(DEFAULT_INTEGRITY);
    /** What the model allows, which is more than the defaults: groups 35 to 37 are permitted, not default. */
    private static final Set<Integer> PHASE1_DH = Set.of(2, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 35);
    private static final Set<Integer> PHASE2_DH = Set.of(2, 5, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 35, 36, 37);
    private static final Set<String> IKE_VERSIONS = Set.copyOf(DEFAULT_IKE_VERSIONS);
    private static final Set<String> DPD_ACTIONS = Set.of("clear", "none", "restart");
    private static final Set<String> STARTUP_ACTIONS = Set.of("add", "start");
    private static final Set<String> LOG_FORMATS = Set.of("json", "text");
    private static final Pattern PRE_SHARED_KEY = Pattern.compile("[A-Za-z0-9._]{8,64}");
    private static final String PSK_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._";
    private static final int GENERATED_PSK_LENGTH = 32;

    /** The addresses AWS answers a connection's tunnels with: documentation ranges, one per tunnel number. */
    private static final String[] OUTSIDE_PREFIXES = {"192.0.2.", "198.51.100."};
    private static final int OUTSIDE_FIRST_HOST = 100;
    private static final int OUTSIDE_LAST_HOST = 254;
    /** AWS reserves 169.254.0.0 to 169.254.5.255 and 169.254.169.252/30 for itself. */
    private static final long INSIDE_FIRST_FREE = ipv4("169.254.6.0");
    private static final long INSIDE_RESERVED_AWS_DNS = ipv4("169.254.169.252");
    private static final long INSIDE_END = ipv4("169.254.255.252");

    private final StorageBackend<String, VpnGateway> gateways;
    private final StorageBackend<String, VpnConnection> connections;
    private final Ec2Service ec2;
    private final Ec2CustomerGatewayService customerGateways;
    private final Clock clock;

    @Inject
    public Ec2VpnService(StorageFactory storageFactory, Ec2Service ec2, Ec2CustomerGatewayService customerGateways,
                         Clock clock) {
        this(storageFactory.create("ec2", "ec2-vpn-gateways.json",
                        new TypeReference<Map<String, VpnGateway>>() {}),
                storageFactory.create("ec2", "ec2-vpn-connections.json",
                        new TypeReference<Map<String, VpnConnection>>() {}),
                ec2, customerGateways, clock);
    }

    Ec2VpnService(StorageBackend<String, VpnGateway> gateways, StorageBackend<String, VpnConnection> connections,
                  Ec2Service ec2, Ec2CustomerGatewayService customerGateways, Clock clock) {
        this.gateways = gateways;
        this.connections = connections;
        this.ec2 = ec2;
        this.customerGateways = customerGateways;
        this.clock = clock;
    }

    // ─── Requests ──────────────────────────────────────────────────────────────

    /** What CreateVpnGateway takes. */
    public record CreateGatewayRequest(String type, Long amazonSideAsn, String availabilityZone) {
    }

    /** What CreateVpnConnection takes; {@code tunnelOptions} holds one specification per tunnel the request gives. */
    public record CreateConnectionRequest(String type, String customerGatewayId, String vpnGatewayId,
                                          String transitGatewayId, String vpnConcentratorId,
                                          String preSharedKeyStorage, OptionsSpec options) {
    }

    /** The members of {@code Options} a request gives; a null member is absent. */
    public record OptionsSpec(Boolean staticRoutesOnly, Boolean enableAcceleration, String localIpv4NetworkCidr,
                              String remoteIpv4NetworkCidr, String tunnelInsideIpVersion,
                              String outsideIpAddressType, String tunnelBandwidth, boolean ipv6,
                              List<TunnelSpec> tunnelOptions) {
        static final OptionsSpec NONE = new OptionsSpec(null, null, null, null, null, null, null, false, List.of());
    }

    /** The members of one tunnel's options a request gives; a null member is absent and keeps its default or value. */
    public record TunnelSpec(String tunnelInsideCidr, String preSharedKey, Integer phase1LifetimeSeconds,
                             Integer phase2LifetimeSeconds, Integer rekeyMarginTimeSeconds,
                             Integer rekeyFuzzPercentage, Integer replayWindowSize, Integer dpdTimeoutSeconds,
                             String dpdTimeoutAction, List<String> phase1EncryptionAlgorithms,
                             List<String> phase2EncryptionAlgorithms, List<String> phase1IntegrityAlgorithms,
                             List<String> phase2IntegrityAlgorithms, List<Integer> phase1DhGroupNumbers,
                             List<Integer> phase2DhGroupNumbers, List<String> ikeVersions, String startupAction,
                             Boolean logEnabled, String logGroupArn, String logOutputFormat,
                             Boolean enableTunnelLifecycleControl) {
        static final TunnelSpec NONE = new TunnelSpec(null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null);
    }

    // ─── Virtual private gateways ──────────────────────────────────────────────

    public synchronized VpnGateway createGateway(String region, CreateGatewayRequest request, List<Tag> tags) {
        if (request.type() == null || request.type().isBlank()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter Type", 400);
        }
        if (!TYPE_IPSEC_1.equals(request.type())) {
            throw invalid("Value (" + request.type() + ") for parameter type is invalid. Valid value: "
                    + TYPE_IPSEC_1);
        }
        long asn = request.amazonSideAsn() == null ? DEFAULT_AMAZON_SIDE_ASN : request.amazonSideAsn();
        if (!(asn >= MIN_ASN_16 && asn <= MAX_ASN_16 || asn >= MIN_ASN_32 && asn <= MAX_ASN_32)) {
            throw invalid("Value (" + asn + ") for parameter AmazonSideAsn is invalid. Valid values: "
                    + MIN_ASN_16 + " to " + MAX_ASN_16 + " or " + MIN_ASN_32 + " to " + MAX_ASN_32);
        }
        String zone = request.availabilityZone() == null || request.availabilityZone().isBlank()
                ? null : request.availabilityZone();
        if (zone != null && !zone.startsWith(region)) {
            throw invalid("Value (" + zone + ") for parameter availabilityZone is invalid. "
                    + "Availability zone '" + zone + "' is not in region '" + region + "'.");
        }

        VpnGateway created = new VpnGateway("vgw-" + randomHex(17), VpnGateway.AVAILABLE, TYPE_IPSEC_1, asn, zone,
                List.of(), null);
        // Stored before it is tagged, because CreateTags requires the gateway; a refused tag removes it again.
        String storeKey = key(region, created.vpnGatewayId());
        gateways.put(storeKey, created);
        tagOrRollback(region, created.vpnGatewayId(), tags, () -> gateways.delete(storeKey));
        return created;
    }

    /**
     * The region's gateways that satisfy {@code filter}, or the named ones; an id that names nothing fails the call. A
     * detached attachment is reported here once and dropped from the gateway afterwards.
     */
    public synchronized List<VpnGateway> describeGateways(String region, List<String> ids,
                                                         Predicate<VpnGateway> filter) {
        List<VpnGateway> candidates = ids.isEmpty() ? allGateways(region)
                : ids.stream().distinct().map(id -> requireGateway(region, id)).toList();
        List<VpnGateway> matching = candidates.stream().filter(filter).toList();
        for (VpnGateway gateway : matching) {
            List<Attachment> kept = gateway.attachments().stream()
                    .filter(attachment -> !VpnGateway.DETACHED.equals(attachment.state())).toList();
            if (kept.size() != gateway.attachments().size()) {
                gateways.put(key(region, gateway.vpnGatewayId()), gateway.withAttachments(kept));
            }
        }
        return matching;
    }

    public synchronized Attachment attachGateway(String region, String vpnGatewayId, String vpcId) {
        VpnGateway gateway = requireGateway(region, vpnGatewayId);
        ec2.requireVpc(region, vpcId);
        // Under EC2's topology lock, which DeleteVpc holds while it asks whether a gateway is attached.
        return ec2.supplyWithSubnetReferencesHeld(region, () -> {
            String attachedTo = gateway.attachedVpcId();
            if (vpcId.equals(attachedTo)) {
                return new Attachment(vpcId, VpnGateway.ATTACHED);
            }
            if (attachedTo != null) {
                throw new AwsException("VpnGatewayAttachmentLimitExceeded", "The virtual private gateway "
                        + vpnGatewayId + " is already attached to VPC " + attachedTo + ".", 400);
            }
            boolean vpcHasGateway = allGateways(region).stream()
                    .anyMatch(other -> !other.vpnGatewayId().equals(vpnGatewayId)
                            && vpcId.equals(other.attachedVpcId()));
            if (vpcHasGateway) {
                throw new AwsException("InvalidVpcState",
                        "The VPC " + vpcId + " already has a virtual private gateway attached to it.", 400);
            }
            Attachment attachment = new Attachment(vpcId, VpnGateway.ATTACHED);
            gateways.put(key(region, vpnGatewayId), gateway.withAttachments(List.of(attachment)));
            ec2.setVgwAttachment(region, vpcId, vpnGatewayId, true);
            return attachment;
        });
    }

    public synchronized void detachGateway(String region, String vpnGatewayId, String vpcId) {
        VpnGateway gateway = requireGateway(region, vpnGatewayId);
        ec2.runWithSubnetReferencesHeld(region, () -> {
            if (!vpcId.equals(gateway.attachedVpcId())) {
                throw new AwsException("InvalidVpnGatewayAttachment.NotFound", "The attachment with vpn gateway ID '"
                        + vpnGatewayId + "' and vpc ID '" + vpcId + "' does not exist", 400);
            }
            gateways.put(key(region, vpnGatewayId),
                    gateway.withAttachments(List.of(new Attachment(vpcId, VpnGateway.DETACHED))));
            ec2.setVgwAttachment(region, vpcId, vpnGatewayId, false);
        });
    }

    /**
     * Marks the gateway deleted and drops its tags; deleting a deleted gateway again succeeds and changes nothing. A
     * gateway still attached to a VPC is refused with {@code IncorrectState}, one a connection still uses with
     * {@code DependencyViolation}.
     */
    public synchronized void deleteGateway(String region, String vpnGatewayId) {
        VpnGateway gateway = require(gateways, region, vpnGatewayId, Ec2VpnService::gatewayNotFound);
        if (gateway.isDeleted()) {
            return;
        }
        if (gateway.attachedVpcId() != null) {
            throw new AwsException("IncorrectState", "The virtual private gateway " + vpnGatewayId
                    + " is attached to VPC " + gateway.attachedVpcId() + " and must be detached first.", 400);
        }
        boolean used = allConnections(region).stream().anyMatch(connection ->
                vpnGatewayId.equals(connection.vpnGatewayId()) && isLive(connection));
        if (used) {
            throw new AwsException("DependencyViolation", "The vpnGateway '" + vpnGatewayId
                    + "' is used by a VPN connection and cannot be deleted.", 400);
        }
        ec2.deleteTags(region, List.of(vpnGatewayId), List.of());
        gateways.put(key(region, vpnGatewayId), gateway.asDeleted(clock.instant()));
    }

    public void setPropagation(String region, String routeTableId, String vpnGatewayId, boolean enabled) {
        // The table and its VPC first, as AWS looks them up before the gateway.
        Consumer<String> check = vpcId -> {
            VpnGateway gateway = requireGateway(region, vpnGatewayId);
            if (!vpcId.equals(gateway.attachedVpcId())) {
                throw new AwsException("Gateway.NotAttached", "The gateway " + vpnGatewayId
                        + " is not attached to the VPC " + vpcId + " of route table " + routeTableId + ".", 400);
            }
        };
        ec2.setVgwRoutePropagation(region, routeTableId, vpnGatewayId, enabled, check);
    }

    // ─── Connections ───────────────────────────────────────────────────────────

    public synchronized VpnConnection createConnection(String region, CreateConnectionRequest request,
                                                       List<Tag> tags) {
        if (request.type() == null || request.type().isBlank()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter Type", 400);
        }
        if (!TYPE_IPSEC_1.equals(request.type())) {
            throw invalid("Value (" + request.type() + ") for parameter type is invalid. Valid value: "
                    + TYPE_IPSEC_1);
        }
        if (request.customerGatewayId() == null || request.customerGatewayId().isBlank()) {
            throw new AwsException("MissingParameter",
                    "The request must contain the parameter CustomerGatewayId", 400);
        }
        if (request.transitGatewayId() != null || request.vpnConcentratorId() != null) {
            throw new AwsException("UnsupportedOperation", "A VPN connection to a "
                    + (request.transitGatewayId() != null ? "transit gateway" : "VPN concentrator")
                    + " is not supported; use a virtual private gateway.", 400);
        }
        if (request.preSharedKeyStorage() != null && !"Standard".equals(request.preSharedKeyStorage())) {
            throw new AwsException("UnsupportedOperation", "PreSharedKeyStorage "
                    + request.preSharedKeyStorage() + " is not supported; pre-shared keys are stored with the "
                    + "connection.", 400);
        }
        OptionsSpec spec = request.options() == null ? OptionsSpec.NONE : request.options();
        requireIpv4Only(spec.ipv6(), spec.tunnelInsideIpVersion(), spec.outsideIpAddressType());
        CustomerGateway customerGateway = requireCustomerGateway(region, request.customerGatewayId());
        VpnGateway vpnGateway = request.vpnGatewayId() == null || request.vpnGatewayId().isBlank() ? null
                : requireGateway(region, request.vpnGatewayId());
        if (spec.tunnelOptions().size() > MAX_TUNNELS) {
            throw invalid("A VPN connection has at most " + MAX_TUNNELS + " tunnels, but "
                    + spec.tunnelOptions().size() + " tunnel options were given.");
        }

        Options options = new Options(Boolean.TRUE.equals(spec.staticRoutesOnly()),
                Boolean.TRUE.equals(spec.enableAcceleration()), cidrOrDefault(spec.localIpv4NetworkCidr(),
                        "LocalIpv4NetworkCidr"), cidrOrDefault(spec.remoteIpv4NetworkCidr(), "RemoteIpv4NetworkCidr"),
                "ipv4", "PublicIpv4", bandwidthOrDefault(spec.tunnelBandwidth()));
        if (options.enableAcceleration()) {
            throw invalid("EnableAcceleration is only supported for a VPN connection to a transit gateway.");
        }

        List<VpnConnection> existing = allConnections(region);
        Set<String> insideInUse = insideCidrsOf(existing, null);
        Set<String> outsideInUse = outsideAddressesOf(existing);
        List<Tunnel> tunnels = new ArrayList<>();
        for (int number = 0; number < MAX_TUNNELS; number++) {
            TunnelSpec tunnelSpec = number < spec.tunnelOptions().size() ? spec.tunnelOptions().get(number)
                    : TunnelSpec.NONE;
            Tunnel base = defaultTunnel(outsideAddress(number, outsideInUse), generateInsideCidr(insideInUse));
            Tunnel tunnel = withSpec(base, tunnelSpec, insideInUse, number + 1);
            insideInUse.add(tunnel.insideCidr());
            tunnels.add(tunnel);
        }

        VpnConnection created = new VpnConnection("vpn-" + randomHex(17), VpnConnection.AVAILABLE, TYPE_IPSEC_1,
                customerGateway.customerGatewayId(), vpnGateway == null ? null : vpnGateway.vpnGatewayId(), options,
                tunnels, List.of(), customerGateway.ipAddress(), asnOf(customerGateway),
                vpnGateway == null ? null : vpnGateway.amazonSideAsn(), clock.instant(), null);
        String storeKey = key(region, created.vpnConnectionId());
        connections.put(storeKey, created);
        tagOrRollback(region, created.vpnConnectionId(), tags, () -> connections.delete(storeKey));
        return created;
    }

    /**
     * The region's connections that satisfy {@code filter}, or the named ones; an id that names nothing fails the
     * call. What a read settles is reported in its transitional state once: a pending route becomes available, a
     * deleting route is dropped, and a deleting connection becomes deleted.
     */
    public synchronized List<VpnConnection> describeConnections(String region, List<String> ids,
                                                               Predicate<VpnConnection> filter) {
        List<VpnConnection> candidates = ids.isEmpty() ? allConnections(region)
                : ids.stream().distinct().map(id -> requireConnection(region, id)).toList();
        List<VpnConnection> matching = candidates.stream().filter(filter).toList();
        for (VpnConnection connection : matching) {
            VpnConnection settled = settle(connection);
            if (!settled.equals(connection)) {
                connections.put(key(region, connection.vpnConnectionId()), settled);
            }
        }
        return matching;
    }

    public synchronized VpnConnection modifyTunnelOptions(String region, String vpnConnectionId,
                                                          String outsideIpAddress, TunnelSpec spec) {
        VpnConnection connection = requireLiveConnection(region, vpnConnectionId);
        int index = -1;
        for (int i = 0; i < connection.tunnels().size(); i++) {
            if (connection.tunnels().get(i).outsideIpAddress().equals(outsideIpAddress)) {
                index = i;
            }
        }
        if (index < 0) {
            throw invalid("The tunnel with outside IP address " + outsideIpAddress
                    + " does not exist on VPN connection " + vpnConnectionId + ".");
        }
        Set<String> insideInUse = insideCidrsOf(allConnections(region), vpnConnectionId);
        for (int i = 0; i < connection.tunnels().size(); i++) {
            if (i != index) {
                insideInUse.add(connection.tunnels().get(i).insideCidr());
            }
        }
        List<Tunnel> tunnels = new ArrayList<>(connection.tunnels());
        tunnels.set(index, withSpec(tunnels.get(index), spec, insideInUse, index + 1));
        VpnConnection modified = connection.withTunnels(tunnels);
        connections.put(key(region, vpnConnectionId), modified);
        return modified;
    }

    public synchronized VpnConnection modifyConnectionOptions(String region, String vpnConnectionId, String localIpv4,
                                                              String remoteIpv4, boolean ipv6,
                                                              String tunnelBandwidth) {
        VpnConnection connection = requireLiveConnection(region, vpnConnectionId);
        requireIpv4Only(ipv6, null, null);
        Options current = connection.options();
        Options modified = new Options(current.staticRoutesOnly(), current.enableAcceleration(),
                localIpv4 == null ? current.localIpv4NetworkCidr() : cidrOrDefault(localIpv4, "LocalIpv4NetworkCidr"),
                remoteIpv4 == null ? current.remoteIpv4NetworkCidr()
                        : cidrOrDefault(remoteIpv4, "RemoteIpv4NetworkCidr"),
                current.tunnelInsideIpVersion(), current.outsideIpAddressType(),
                tunnelBandwidth == null ? current.tunnelBandwidth() : bandwidthOrDefault(tunnelBandwidth));
        VpnConnection result = connection.withOptions(modified);
        connections.put(key(region, vpnConnectionId), result);
        return result;
    }

    /** ModifyVpnConnection: points the connection at another customer gateway or virtual private gateway. */
    public synchronized VpnConnection modifyConnection(String region, String vpnConnectionId,
                                                       String customerGatewayId, String vpnGatewayId,
                                                       String transitGatewayId) {
        VpnConnection connection = requireLiveConnection(region, vpnConnectionId);
        if (transitGatewayId != null) {
            throw new AwsException("UnsupportedOperation",
                    "A VPN connection to a transit gateway is not supported; use a virtual private gateway.", 400);
        }
        String newCustomerGatewayId = connection.customerGatewayId();
        String newAddress = connection.customerGatewayAddress();
        Long newCustomerAsn = connection.customerGatewayAsn();
        if (customerGatewayId != null) {
            CustomerGateway customerGateway = requireCustomerGateway(region, customerGatewayId);
            newCustomerGatewayId = customerGateway.customerGatewayId();
            newAddress = customerGateway.ipAddress();
            newCustomerAsn = asnOf(customerGateway);
        }
        String newVpnGatewayId = connection.vpnGatewayId();
        Long newAmazonSideAsn = connection.amazonSideAsn();
        if (vpnGatewayId != null) {
            VpnGateway vpnGateway = requireGateway(region, vpnGatewayId);
            newVpnGatewayId = vpnGateway.vpnGatewayId();
            newAmazonSideAsn = vpnGateway.amazonSideAsn();
        }
        VpnConnection modified = connection.withGateways(newCustomerGatewayId, newVpnGatewayId, newAddress,
                newCustomerAsn, newAmazonSideAsn);
        connections.put(key(region, vpnConnectionId), modified);
        return modified;
    }

    /** Adds a static route, {@code pending} until the connection is next read. */
    public synchronized void createConnectionRoute(String region, String vpnConnectionId, String destinationCidr) {
        VpnConnection connection = requireLiveConnection(region, vpnConnectionId);
        String destination = ipv4Cidr(destinationCidr, "DestinationCidrBlock");
        if (!connection.options().staticRoutesOnly()) {
            throw new AwsException("InvalidVpnConnection.InvalidType", "The VPN connection " + vpnConnectionId
                    + " uses dynamic routing and takes no static routes.", 400);
        }
        if (connection.routes().stream().anyMatch(route -> route.destinationCidrBlock().equals(destination)
                && !VpnConnection.ROUTE_DELETING.equals(route.state()))) {
            throw new AwsException("RouteAlreadyExists",
                    "The route identified by " + destination + " already exists", 400);
        }
        List<StaticRoute> routes = new ArrayList<>(connection.routes().stream()
                .filter(route -> !route.destinationCidrBlock().equals(destination)).toList());
        routes.add(new StaticRoute(destination, VpnConnection.ROUTE_PENDING));
        connections.put(key(region, vpnConnectionId), connection.withRoutes(routes));
    }

    /** Marks a static route {@code deleting}; it is dropped when the connection is next read. */
    public synchronized void deleteConnectionRoute(String region, String vpnConnectionId, String destinationCidr) {
        VpnConnection connection = requireLiveConnection(region, vpnConnectionId);
        String destination = ipv4Cidr(destinationCidr, "DestinationCidrBlock");
        boolean present = connection.routes().stream().anyMatch(route ->
                route.destinationCidrBlock().equals(destination)
                        && !VpnConnection.ROUTE_DELETING.equals(route.state()));
        if (!present) {
            throw new AwsException("InvalidRoute.NotFound",
                    "The route identified by " + destination + " does not exist", 400);
        }
        List<StaticRoute> routes = connection.routes().stream()
                .map(route -> route.destinationCidrBlock().equals(destination)
                        ? new StaticRoute(destination, VpnConnection.ROUTE_DELETING) : route)
                .toList();
        connections.put(key(region, vpnConnectionId), connection.withRoutes(routes));
    }

    /**
     * Marks the connection {@code deleting}, with its routes, and drops its tags; the next read reports it
     * {@code deleted}. Deleting a connection that is no longer live succeeds and changes nothing.
     */
    public synchronized void deleteConnection(String region, String vpnConnectionId) {
        VpnConnection connection = requireConnection(region, vpnConnectionId);
        if (!isLive(connection)) {
            return;
        }
        ec2.deleteTags(region, List.of(vpnConnectionId), List.of());
        // Expiry counts from this request, whether or not the connection is ever described again.
        connections.put(key(region, vpnConnectionId),
                connection.withState(VpnConnection.DELETING, clock.instant()));
    }

    // ─── Providers for EC2 ─────────────────────────────────────────────────────

    @Override
    public String resourceIdPrefix() {
        return GATEWAY_PREFIX;
    }

    @Override
    public Set<String> resourceIdPrefixes() {
        return Set.of(GATEWAY_PREFIX, CONNECTION_PREFIX);
    }

    /** A deleted gateway or connection is not found here, as Floci's other deleted EC2 resources are not taggable. */
    @Override
    public void requireResource(String region, String resourceId) {
        if (resourceId.startsWith(GATEWAY_PREFIX + "-")) {
            if (requireGateway(region, resourceId).isDeleted()) {
                throw gatewayNotFound(resourceId);
            }
        } else {
            requireLiveConnection(region, resourceId);
        }
    }

    /** A VPC a gateway is attached to cannot be deleted. A plain read: EC2 holds its own locks while it asks. */
    @Override
    public boolean hasVpcDependency(String region, String vpcId) {
        return allGateways(region).stream().anyMatch(gateway -> vpcId.equals(gateway.attachedVpcId()));
    }

    @Override
    public boolean hasSubnetDependency(String region, String subnetId) {
        return false;
    }

    @Override
    public boolean handlesGateway(String gatewayId) {
        return gatewayId.startsWith(GATEWAY_PREFIX + "-");
    }

    /** A plain read: EC2 holds the route table's lock while it asks. */
    @Override
    public void requireRoutable(String region, String vpcId, String routeTableId, String gatewayId) {
        VpnGateway gateway = gateways.get(key(region, gatewayId)).filter(found -> !found.isDeleted())
                .orElseThrow(() -> new AwsException("InvalidGatewayID.NotFound",
                        "The gateway ID '" + gatewayId + "' does not exist", 400));
        if (!vpcId.equals(gateway.attachedVpcId())) {
            throw invalid("route table " + routeTableId + " and network gateway " + gatewayId
                    + " belong to different networks");
        }
    }

    @Override
    public boolean usesCustomerGateway(String region, String customerGatewayId) {
        return allConnections(region).stream().anyMatch(connection ->
                customerGatewayId.equals(connection.customerGatewayId()) && isLive(connection));
    }

    // ─── Tunnels ───────────────────────────────────────────────────────────────

    private Tunnel defaultTunnel(String outsideAddress, String insideCidr) {
        return new Tunnel(outsideAddress, insideCidr, generatePreSharedKey(), 28800, 3600, 270, 100, 1024, 40, "clear",
                DEFAULT_ENCRYPTION, DEFAULT_ENCRYPTION, DEFAULT_INTEGRITY, DEFAULT_INTEGRITY, DEFAULT_PHASE1_DH,
                DEFAULT_PHASE2_DH, DEFAULT_IKE_VERSIONS, "add", false, null, null, false);
    }

    /** The tunnel with the members {@code spec} gives replaced; the result is checked as a whole. */
    private Tunnel withSpec(Tunnel base, TunnelSpec spec, Set<String> insideInUse, int tunnelNumber) {
        String insideCidr = base.insideCidr();
        if (spec.tunnelInsideCidr() != null) {
            insideCidr = requireInsideCidr(spec.tunnelInsideCidr(), insideInUse, tunnelNumber);
        }
        String preSharedKey = base.preSharedKey();
        if (spec.preSharedKey() != null) {
            if (!PRE_SHARED_KEY.matcher(spec.preSharedKey()).matches() || spec.preSharedKey().startsWith("0")) {
                throw invalid("The pre-shared key of tunnel " + tunnelNumber + " is invalid: it must be 8 to 64 "
                        + "characters of letters, digits, periods and underscores, and must not start with 0.");
            }
            preSharedKey = spec.preSharedKey();
        }
        boolean logEnabled = spec.logEnabled() != null ? spec.logEnabled() : base.logEnabled();
        String logGroupArn = spec.logGroupArn() != null ? spec.logGroupArn() : base.logGroupArn();
        String logOutputFormat = spec.logOutputFormat() != null ? spec.logOutputFormat() : base.logOutputFormat();
        if (logEnabled) {
            if (logGroupArn == null || logGroupArn.isBlank()) {
                throw invalid("LogGroupArn is required when logging of tunnel " + tunnelNumber + " is enabled.");
            }
            if (!AwsArnUtils.looksLikeArn(logGroupArn)) {
                throw invalid("Value (" + logGroupArn + ") for parameter LogGroupArn is invalid. Invalid ARN.");
            }
            logOutputFormat = logOutputFormat == null ? "json" : logOutputFormat;
        }
        Tunnel tunnel = new Tunnel(base.outsideIpAddress(), insideCidr, preSharedKey,
                pick(spec.phase1LifetimeSeconds(), base.phase1LifetimeSeconds()),
                pick(spec.phase2LifetimeSeconds(), base.phase2LifetimeSeconds()),
                pick(spec.rekeyMarginTimeSeconds(), base.rekeyMarginTimeSeconds()),
                pick(spec.rekeyFuzzPercentage(), base.rekeyFuzzPercentage()),
                pick(spec.replayWindowSize(), base.replayWindowSize()),
                pick(spec.dpdTimeoutSeconds(), base.dpdTimeoutSeconds()),
                pick(spec.dpdTimeoutAction(), base.dpdTimeoutAction()),
                pick(spec.phase1EncryptionAlgorithms(), base.phase1EncryptionAlgorithms()),
                pick(spec.phase2EncryptionAlgorithms(), base.phase2EncryptionAlgorithms()),
                pick(spec.phase1IntegrityAlgorithms(), base.phase1IntegrityAlgorithms()),
                pick(spec.phase2IntegrityAlgorithms(), base.phase2IntegrityAlgorithms()),
                pick(spec.phase1DhGroupNumbers(), base.phase1DhGroupNumbers()),
                pick(spec.phase2DhGroupNumbers(), base.phase2DhGroupNumbers()),
                pick(spec.ikeVersions(), base.ikeVersions()),
                pick(spec.startupAction(), base.startupAction()),
                logEnabled, logEnabled ? logGroupArn : null, logEnabled ? logOutputFormat : null,
                spec.enableTunnelLifecycleControl() != null ? spec.enableTunnelLifecycleControl()
                        : base.enableTunnelLifecycleControl());
        requireValid(tunnel, tunnelNumber);
        return tunnel;
    }

    private static void requireValid(Tunnel tunnel, int number) {
        String prefix = "tunnel " + number + ": ";
        requireRange(tunnel.phase1LifetimeSeconds(), 900, 28800, "Phase1LifetimeSeconds", prefix);
        requireRange(tunnel.phase2LifetimeSeconds(), 900, 3600, "Phase2LifetimeSeconds", prefix);
        if (tunnel.phase2LifetimeSeconds() >= tunnel.phase1LifetimeSeconds()) {
            throw invalid(prefix + "Value (" + tunnel.phase2LifetimeSeconds() + ") for parameter "
                    + "Phase2LifetimeSeconds is invalid. The value must be less than the value for "
                    + "Phase1LifetimeSeconds (" + tunnel.phase1LifetimeSeconds() + ").");
        }
        requireRange(tunnel.rekeyMarginTimeSeconds(), 60, tunnel.phase2LifetimeSeconds() / 2,
                "RekeyMarginTimeSeconds", prefix);
        requireRange(tunnel.rekeyFuzzPercentage(), 0, 100, "RekeyFuzzPercentage", prefix);
        requireRange(tunnel.replayWindowSize(), 64, 2048, "ReplayWindowSize", prefix);
        requireRange(tunnel.dpdTimeoutSeconds(), 30, Integer.MAX_VALUE, "DPDTimeoutSeconds", prefix);
        requireOneOf(tunnel.dpdTimeoutAction(), DPD_ACTIONS, "DPDTimeoutAction", prefix);
        requireOneOf(tunnel.startupAction(), STARTUP_ACTIONS, "StartupAction", prefix);
        requireAll(tunnel.phase1EncryptionAlgorithms(), ENCRYPTION, "Phase1EncryptionAlgorithm", prefix);
        requireAll(tunnel.phase2EncryptionAlgorithms(), ENCRYPTION, "Phase2EncryptionAlgorithm", prefix);
        requireAll(tunnel.phase1IntegrityAlgorithms(), INTEGRITY, "Phase1IntegrityAlgorithm", prefix);
        requireAll(tunnel.phase2IntegrityAlgorithms(), INTEGRITY, "Phase2IntegrityAlgorithm", prefix);
        requireAll(tunnel.phase1DhGroupNumbers(), PHASE1_DH, "Phase1DHGroupNumber", prefix);
        requireAll(tunnel.phase2DhGroupNumbers(), PHASE2_DH, "Phase2DHGroupNumber", prefix);
        requireAll(tunnel.ikeVersions(), IKE_VERSIONS, "IKEVersion", prefix);
        if (tunnel.logEnabled()) {
            requireOneOf(tunnel.logOutputFormat(), LOG_FORMATS, "LogOutputFormat", prefix);
        }
    }

    private static void requireRange(int value, int min, int max, String name, String prefix) {
        if (value < min || value > max) {
            throw invalid(prefix + "Value (" + value + ") for parameter " + name + " is invalid. Valid values: "
                    + min + " to " + (max == Integer.MAX_VALUE ? "no upper limit" : String.valueOf(max)));
        }
    }

    private static void requireOneOf(String value, Set<String> allowed, String name, String prefix) {
        if (!allowed.contains(value)) {
            throw invalid(prefix + "Value (" + value + ") for parameter " + name + " is invalid. Valid values: "
                    + String.join(", ", allowed.stream().sorted().toList()));
        }
    }

    private static <T> void requireAll(List<T> values, Set<T> allowed, String name, String prefix) {
        if (values.isEmpty()) {
            throw invalid(prefix + "At least one " + name + " is required.");
        }
        for (T value : values) {
            if (!allowed.contains(value)) {
                throw invalid(prefix + "Value (" + value + ") for parameter " + name + " is invalid. Valid values: "
                        + String.join(", ", allowed.stream().map(Object::toString).sorted().toList()));
            }
        }
    }

    private static <T> T pick(T requested, T current) {
        return requested != null ? requested : current;
    }

    private static String generatePreSharedKey() {
        SecureRandom random = new SecureRandom();
        StringBuilder key = new StringBuilder(GENERATED_PSK_LENGTH);
        // A key must not start with 0, and a letter first keeps it from reading as a number.
        key.append(PSK_ALPHABET.charAt(random.nextInt(52)));
        while (key.length() < GENERATED_PSK_LENGTH) {
            key.append(PSK_ALPHABET.charAt(random.nextInt(PSK_ALPHABET.length())));
        }
        return key.toString();
    }

    /** An address from a documentation range, in the one of tunnel {@code number} (tunnel 1 sorts before tunnel 2). */
    private static String outsideAddress(int number, Set<String> inUse) {
        String prefix = OUTSIDE_PREFIXES[number];
        int span = OUTSIDE_LAST_HOST - OUTSIDE_FIRST_HOST + 1;
        int start = ThreadLocalRandom.current().nextInt(span);
        String candidate = null;
        for (int offset = 0; offset < span; offset++) {
            candidate = prefix + (OUTSIDE_FIRST_HOST + (start + offset) % span);
            if (!inUse.contains(candidate)) {
                return candidate;
            }
        }
        // Every address of the range is taken: reuse one rather than refuse the connection.
        return candidate;
    }

    private static String generateInsideCidr(Set<String> inUse) {
        long slots = (INSIDE_END - INSIDE_FIRST_FREE) / 4 + 1;
        long start = ThreadLocalRandom.current().nextLong(slots);
        for (long offset = 0; offset < slots; offset++) {
            long base = INSIDE_FIRST_FREE + 4 * ((start + offset) % slots);
            String candidate = ipv4String(base) + "/30";
            if (base != INSIDE_RESERVED_AWS_DNS && !inUse.contains(candidate)) {
                return candidate;
            }
        }
        throw new AwsException("VpnConnectionLimitExceeded", "No tunnel inside CIDR block is left.", 400);
    }

    private static String requireInsideCidr(String cidr, Set<String> inUse, int tunnelNumber) {
        String canonical = CidrCanonicalizer.canonicalize(cidr).orElse(null);
        long address = canonical == null || canonical.contains(":") ? -1
                : ipv4(canonical.substring(0, canonical.indexOf('/')));
        boolean wellFormed = canonical != null && canonical.endsWith("/30") && address >= INSIDE_FIRST_FREE
                && address <= INSIDE_END && address != INSIDE_RESERVED_AWS_DNS;
        if (!wellFormed || !canonical.equals(cidr)) {
            throw invalid("Value (" + cidr + ") for parameter TunnelInsideCidr of tunnel " + tunnelNumber
                    + " is invalid. It must be a /30 block in 169.254.0.0/16 that AWS does not reserve "
                    + "(169.254.0.0/30 to 169.254.5.0/30 and 169.254.169.252/30).");
        }
        if (inUse.contains(canonical)) {
            throw invalid("The tunnel inside CIDR " + canonical + " is already used by another tunnel.");
        }
        return canonical;
    }

    // ─── Reading and settling ──────────────────────────────────────────────────

    /** What reading {@code connection} makes of its transitional states. */
    private VpnConnection settle(VpnConnection connection) {
        VpnConnection settled = connection;
        if (connection.routes().stream().anyMatch(route -> !VpnConnection.ROUTE_AVAILABLE.equals(route.state()))) {
            settled = settled.withRoutes(connection.routes().stream()
                    .filter(route -> !VpnConnection.ROUTE_DELETING.equals(route.state()))
                    .map(route -> new StaticRoute(route.destinationCidrBlock(), VpnConnection.ROUTE_AVAILABLE))
                    .toList());
        }
        if (VpnConnection.DELETING.equals(connection.state())) {
            settled = settled.withState(VpnConnection.DELETED, connection.deletedAt());
        }
        return settled;
    }

    private static boolean isLive(VpnConnection connection) {
        return VpnConnection.AVAILABLE.equals(connection.state());
    }

    private VpnGateway requireGateway(String region, String vpnGatewayId) {
        return require(gateways, region, vpnGatewayId, Ec2VpnService::gatewayNotFound);
    }

    private VpnConnection requireConnection(String region, String vpnConnectionId) {
        return require(connections, region, vpnConnectionId, Ec2VpnService::connectionNotFound);
    }

    /** A connection that has not been deleted; one that is deleting or deleted is not found. */
    private VpnConnection requireLiveConnection(String region, String vpnConnectionId) {
        VpnConnection connection = requireConnection(region, vpnConnectionId);
        if (!isLive(connection)) {
            throw connectionNotFound(vpnConnectionId);
        }
        return connection;
    }

    private CustomerGateway requireCustomerGateway(String region, String customerGatewayId) {
        CustomerGateway found = customerGateways.describe(region, List.of(customerGatewayId)).getFirst();
        if (found.isDeleted()) {
            throw new AwsException("InvalidCustomerGatewayID.NotFound",
                    "The customerGateway ID '" + customerGatewayId + "' does not exist", 400);
        }
        return found;
    }

    private <T> T require(StorageBackend<String, T> store, String region, String id,
                          Function<String, AwsException> notFound) {
        T found = store.get(key(region, id)).orElseThrow(() -> notFound.apply(id));
        if (found instanceof VpnGateway gateway && expired(gateway.deletedAt())
                || found instanceof VpnConnection connection && expired(connection.deletedAt())) {
            store.delete(key(region, id));
            throw notFound.apply(id);
        }
        return found;
    }

    private boolean expired(Instant deletedAt) {
        return deletedAt != null && clock.instant().isAfter(deletedAt.plus(DELETED_RETENTION));
    }

    /** The region's gateways, oldest id first; rows deleted more than an hour ago are purged as the scan finds them. */
    private List<VpnGateway> allGateways(String region) {
        String prefix = key(region, "");
        List<VpnGateway> live = new ArrayList<>();
        for (VpnGateway gateway : gateways.scan(storeKey -> storeKey.startsWith(prefix))) {
            if (expired(gateway.deletedAt())) {
                gateways.delete(key(region, gateway.vpnGatewayId()));
            } else {
                live.add(gateway);
            }
        }
        live.sort(Comparator.comparing(VpnGateway::vpnGatewayId));
        return live;
    }

    /** As {@link #allGateways}, for connections, which expire an hour after the delete request. */
    private List<VpnConnection> allConnections(String region) {
        String prefix = key(region, "");
        List<VpnConnection> live = new ArrayList<>();
        for (VpnConnection connection : connections.scan(storeKey -> storeKey.startsWith(prefix))) {
            if (expired(connection.deletedAt())) {
                connections.delete(key(region, connection.vpnConnectionId()));
            } else {
                live.add(connection);
            }
        }
        live.sort(Comparator.comparing(VpnConnection::vpnConnectionId));
        return live;
    }

    private static Set<String> insideCidrsOf(List<VpnConnection> all, String exceptConnectionId) {
        Set<String> used = new HashSet<>();
        for (VpnConnection connection : all) {
            if (!connection.isDeleted() && !Objects.equals(connection.vpnConnectionId(), exceptConnectionId)) {
                connection.tunnels().forEach(tunnel -> used.add(tunnel.insideCidr()));
            }
        }
        return used;
    }

    private static Set<String> outsideAddressesOf(List<VpnConnection> all) {
        Set<String> used = new LinkedHashSet<>();
        all.forEach(connection -> connection.tunnels().forEach(tunnel -> used.add(tunnel.outsideIpAddress())));
        return used;
    }

    /** Tags the new resource, or runs {@code rollback} when a tag is refused, so the failed request leaves nothing. */
    private void tagOrRollback(String region, String id, List<Tag> tags, Runnable rollback) {
        if (tags.isEmpty()) {
            return;
        }
        try {
            ec2.createTags(region, List.of(id), tags);
        } catch (RuntimeException refused) {
            rollback.run();
            throw refused;
        }
    }

    // ─── Validation helpers ────────────────────────────────────────────────────

    private static void requireIpv4Only(boolean ipv6, String tunnelInsideIpVersion, String outsideIpAddressType) {
        if (ipv6 || tunnelInsideIpVersion != null && !"ipv4".equals(tunnelInsideIpVersion)
                || outsideIpAddressType != null && !"PublicIpv4".equals(outsideIpAddressType)) {
            throw new AwsException("UnsupportedOperation", "Only IPv4 tunnels over public IPv4 addresses are "
                    + "supported: IPv6 network CIDRs, TunnelInsideIpVersion ipv6 and an OutsideIpAddressType other "
                    + "than PublicIpv4 are not.", 400);
        }
    }

    private static String bandwidthOrDefault(String bandwidth) {
        if (bandwidth == null || "standard".equals(bandwidth)) {
            return "standard";
        }
        if ("large".equals(bandwidth)) {
            throw invalid("TunnelBandwidth large is only supported for a VPN connection to a transit gateway.");
        }
        throw invalid("Value (" + bandwidth + ") for parameter TunnelBandwidth is invalid. "
                + "Valid values: standard, large");
    }

    private static String cidrOrDefault(String cidr, String parameter) {
        return cidr == null ? "0.0.0.0/0" : ipv4Cidr(cidr, parameter);
    }

    private static String ipv4Cidr(String cidr, String parameter) {
        String canonical = cidr == null || cidr.contains(":") ? null
                : CidrCanonicalizer.canonicalize(cidr).orElse(null);
        if (canonical == null) {
            throw invalid("Value (" + cidr + ") for parameter " + parameter + " is invalid. This is not a valid "
                    + "IPv4 CIDR block.");
        }
        return canonical;
    }

    private static Long asnOf(CustomerGateway gateway) {
        return gateway.bgpAsn() != null ? Long.valueOf(gateway.bgpAsn()) : gateway.bgpAsnExtended();
    }

    private static AwsException gatewayNotFound(String id) {
        return new AwsException("InvalidVpnGatewayID.NotFound", "The vpnGateway ID '" + id + "' does not exist", 400);
    }

    private static AwsException connectionNotFound(String id) {
        return new AwsException("InvalidVpnConnectionID.NotFound",
                "The vpnConnection ID '" + id + "' does not exist", 400);
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }

    private static String key(String region, String id) {
        return region + "::" + id;
    }

    static long ipv4(String address) {
        String[] parts = address.split("\\.");
        long value = 0;
        for (String part : parts) {
            value = value << 8 | Integer.parseInt(part);
        }
        return value;
    }

    static String ipv4String(long address) {
        return (address >> 24 & 255) + "." + (address >> 16 & 255) + "." + (address >> 8 & 255) + "." + (address & 255);
    }
}
