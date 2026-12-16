package io.floci.aws.services.networkmanager;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.networkmanager.model.NetworkManagerAttachment;
import io.floci.aws.services.ram.RamService;
import io.floci.aws.services.ram.model.SharedResource;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Network Manager's VPC attachments to a Cloud WAN core network. The core network lives in the account that owns it
 * and is not modeled: any well-formed core network id is accepted and the attachment's core network ARN is derived
 * from it.
 */
@ApplicationScoped
public class NetworkManagerService implements TagHandler, StoredResourceArns, Resettable {
    private static final Logger LOG = Logger.getLogger(NetworkManagerService.class);
    static final String SERVICE = "networkmanager";
    static final String SEGMENT_TAG = "segment";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern CORE_NETWORK_ID = Pattern.compile("core-network-[0-9a-f]{8,17}");
    private static final Pattern ATTACHMENT_ID = Pattern.compile("attachment-[0-9a-f]{8,17}");
    private static final Set<String> STATES = Set.of("REJECTED", "PENDING_ATTACHMENT_ACCEPTANCE", "CREATING", "FAILED",
            "AVAILABLE", "UPDATING", "PENDING_NETWORK_UPDATE", "PENDING_TAG_ACCEPTANCE", "DELETING");
    private static final Set<String> TYPES = Set.of("CONNECT", "SITE_TO_SITE_VPN", "VPC", "DIRECT_CONNECT_GATEWAY",
            "TRANSIT_GATEWAY_ROUTE_TABLE");
    private static final int MAX_TAGS = 50;

    private final StorageBackend<String, NetworkManagerAttachment> attachments;
    private final RegionResolver regionResolver;
    private final Ec2Service ec2;
    private final RamService ram;

    @Inject
    public NetworkManagerService(StorageFactory storageFactory, RegionResolver regionResolver, Ec2Service ec2,
                                 RamService ram) {
        this(storageFactory.create(SERVICE, "networkmanager-attachments.json",
                new TypeReference<Map<String, NetworkManagerAttachment>>() {}), regionResolver, ec2, ram);
    }

    NetworkManagerService(StorageBackend<String, NetworkManagerAttachment> attachments, RegionResolver regionResolver,
                          Ec2Service ec2, RamService ram) {
        this.attachments = attachments;
        this.regionResolver = regionResolver;
        this.ec2 = ec2;
        this.ram = ram;
    }

    public synchronized NetworkManagerAttachment createVpcAttachment(String coreNetworkId, String vpcArn,
            List<String> subnetArns, Map<String, Boolean> options, Map<String, String> tags, String clientToken,
            String requestRegion) {
        require(coreNetworkId, "CoreNetworkId");
        require(vpcArn, "VpcArn");
        if (subnetArns == null) {
            throw missing("SubnetArns");
        }
        if (!CORE_NETWORK_ID.matcher(coreNetworkId).matches()) {
            throw validation("CoreNetworkId is invalid.");
        }
        validateTags(tags);
        if (clientToken != null) {
            Optional<NetworkManagerAttachment> repeated = attachments.scan(_ -> true).stream()
                    .filter(a -> clientToken.equals(a.getClientToken())).findFirst();
            if (repeated.isPresent()) {
                return repeated.get();
            }
        }
        AwsArnUtils.Arn vpc = vpcArn(vpcArn);
        String vpcId = vpc.resourceId();
        requireVpcSubnets(vpc, vpcId, subnetArns, true);
        boolean attached = attachments.scan(_ -> true).stream()
                .anyMatch(a -> coreNetworkId.equals(a.getCoreNetworkId()) && vpcArn.equals(a.getResourceArn()));
        if (attached) {
            throw new AwsException("ConflictException", "The VPC is already attached to the core network.", 409,
                    Map.of("ResourceId", vpcArn, "ResourceType", "vpc"));
        }
        String account = regionResolver.getAccountId();
        long now = Instant.now().toEpochMilli();
        NetworkManagerAttachment attachment = new NetworkManagerAttachment();
        attachment.setAttachmentId("attachment-" + randomHex(17));
        attachment.setCoreNetworkId(coreNetworkId);
        attachment.setCoreNetworkArn(coreNetworkArn(coreNetworkId, account, requestRegion, vpc.region()));
        attachment.setOwnerAccountId(account);
        attachment.setState("AVAILABLE");
        attachment.setEdgeLocation(vpc.region());
        attachment.setResourceArn(vpcArn);
        attachment.setSubnetArns(new ArrayList<>(new LinkedHashSet<>(subnetArns)));
        attachment.setClientToken(clientToken);
        applyOptions(attachment, options);
        attachment.setTags(tags);
        attachment.setSegmentName(tags == null ? null : tags.get(SEGMENT_TAG));
        attachment.setCreatedAtMillis(now);
        attachment.setUpdatedAtMillis(now);
        attachments.put(attachment.getAttachmentId(), attachment);
        return attachment;
    }

    public NetworkManagerAttachment getVpcAttachment(String attachmentId) {
        NetworkManagerAttachment attachment = find(attachmentId);
        if (!"VPC".equals(type(attachment))) {
            throw notFound(attachmentId);
        }
        return attachment;
    }

    public synchronized NetworkManagerAttachment updateVpcAttachment(String attachmentId, List<String> addSubnetArns,
            List<String> removeSubnetArns, Map<String, Boolean> options) {
        NetworkManagerAttachment attachment = getVpcAttachment(attachmentId);
        AwsArnUtils.Arn vpc = AwsArnUtils.parse(attachment.getResourceArn());
        List<String> add = addSubnetArns == null ? List.of() : addSubnetArns;
        List<String> remove = removeSubnetArns == null ? List.of() : removeSubnetArns;
        requireVpcSubnets(vpc, vpc.resourceId(), add, false);
        Set<String> next = new LinkedHashSet<>(attachment.getSubnetArns());
        next.addAll(add);
        next.removeAll(remove);
        if (next.isEmpty()) {
            throw validation("A VPC attachment needs at least one subnet.");
        }
        attachment.setSubnetArns(new ArrayList<>(next));
        applyOptions(attachment, options);
        attachment.setUpdatedAtMillis(Instant.now().toEpochMilli());
        attachments.put(attachment.getAttachmentId(), attachment);
        return attachment;
    }

    public synchronized NetworkManagerAttachment deleteAttachment(String attachmentId) {
        NetworkManagerAttachment attachment = find(attachmentId);
        attachments.delete(attachment.getAttachmentId());
        attachment.setState("DELETING");
        attachment.setUpdatedAtMillis(Instant.now().toEpochMilli());
        return attachment;
    }

    public List<NetworkManagerAttachment> listAttachments(String coreNetworkId, String attachmentType,
                                                          String edgeLocation, String state) {
        if (attachmentType != null && !TYPES.contains(attachmentType)) {
            throw validation("AttachmentType is invalid.");
        }
        if (state != null && !STATES.contains(state)) {
            throw validation("State is invalid.");
        }
        return attachments.scan(_ -> true).stream()
                .filter(a -> coreNetworkId == null || coreNetworkId.equals(a.getCoreNetworkId()))
                .filter(a -> attachmentType == null || attachmentType.equals(type(a)))
                .filter(a -> edgeLocation == null || edgeLocation.equals(a.getEdgeLocation()))
                .filter(a -> state == null || state.equals(a.getState()))
                .sorted(Comparator.comparingLong(NetworkManagerAttachment::getCreatedAtMillis)
                        .thenComparing(NetworkManagerAttachment::getAttachmentId))
                .toList();
    }

    public String attachmentArn(NetworkManagerAttachment attachment) {
        return regionResolver.buildGlobalArn(SERVICE, attachment.getOwnerAccountId(),
                "attachment/" + attachment.getAttachmentId());
    }

    static String type(NetworkManagerAttachment attachment) {
        return "VPC";
    }

    private NetworkManagerAttachment find(String attachmentId) {
        require(attachmentId, "AttachmentId");
        if (!ATTACHMENT_ID.matcher(attachmentId).matches()) {
            throw validation("AttachmentId is invalid.");
        }
        return attachments.get(attachmentId).orElseThrow(() -> notFound(attachmentId));
    }

    private AwsArnUtils.Arn vpcArn(String vpcArn) {
        if (!AwsArnUtils.isArnFor(vpcArn, "ec2", "vpc")) {
            throw validation("VpcArn is not a VPC ARN.");
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(vpcArn);
        if (arn.region().isBlank() || !arn.accountId().equals(regionResolver.getAccountId())) {
            throw validation("VpcArn must name a VPC of the calling account.");
        }
        return arn;
    }

    private void requireVpcSubnets(AwsArnUtils.Arn vpc, String vpcId, List<String> subnetArns, boolean vpcMustExist) {
        List<Vpc> found = ec2.describeVpcs(vpc.region(), List.of(vpcId), Map.of());
        if (vpcMustExist && found.isEmpty()) {
            throw new AwsException("ResourceNotFoundException", "VPC " + vpcId + " not found.", 404,
                    Map.of("ResourceId", vpc.toString(), "ResourceType", "vpc"));
        }
        if (subnetArns.isEmpty() && vpcMustExist) {
            throw validation("SubnetArns must name at least one subnet.");
        }
        List<String> subnetIds = new ArrayList<>();
        for (String subnetArn : subnetArns) {
            if (!AwsArnUtils.isArnFor(subnetArn, "ec2", "subnet")) {
                throw validation("SubnetArns must hold subnet ARNs.");
            }
            AwsArnUtils.Arn subnet = AwsArnUtils.parse(subnetArn);
            if (!subnet.region().equals(vpc.region()) || !subnet.accountId().equals(vpc.accountId())) {
                throw validation("Subnet " + subnetArn + " is not in the VPC's Region and account.");
            }
            subnetIds.add(subnet.resourceId());
        }
        if (subnetIds.isEmpty()) {
            return;
        }
        Map<String, Subnet> byId = new LinkedHashMap<>();
        ec2.describeSubnets(vpc.region(), subnetIds, Map.of()).forEach(s -> byId.put(s.getSubnetId(), s));
        for (String id : new HashSet<>(subnetIds)) {
            Subnet subnet = byId.get(id);
            if (subnet == null) {
                throw new AwsException("ResourceNotFoundException", "Subnet " + id + " not found.", 404,
                        Map.of("ResourceId", id, "ResourceType", "subnet"));
            }
            if (!vpcId.equals(subnet.getVpcId())) {
                throw validation("Subnet " + id + " is not in VPC " + vpcId + ".");
            }
        }
    }

    /**
     * The core network belongs to another account and is visible to the caller only through RAM: a share the caller
     * can use that lists a core network ARN with this id names its account; otherwise the caller's account is used.
     */
    String coreNetworkArn(String coreNetworkId, String callerAccount, String... regions) {
        for (String region : new LinkedHashSet<>(List.of(regions))) {
            for (SharedResource resource : ram.listResources(callerAccount, "OTHER-ACCOUNTS", List.of(), region)) {
                String arn = resource.arn();
                if (AwsArnUtils.isArnFor(arn, SERVICE, "core-network")
                        && coreNetworkId.equals(AwsArnUtils.parse(arn).resourceId())
                        && ram.isResourceSharedWithAccount(arn, callerAccount, region)) {
                    return arn;
                }
            }
        }
        LOG.warnv("No accepted resource share lists core network {0}: its ARN is made with the caller's account",
                coreNetworkId);
        return regionResolver.buildGlobalArn(SERVICE, callerAccount, "core-network/" + coreNetworkId);
    }

    private static void applyOptions(NetworkManagerAttachment attachment, Map<String, Boolean> options) {
        if (options == null) {
            return;
        }
        if (options.get("Ipv6Support") != null) {
            attachment.setIpv6Support(options.get("Ipv6Support"));
        }
        if (options.get("ApplianceModeSupport") != null) {
            attachment.setApplianceModeSupport(options.get("ApplianceModeSupport"));
        }
        if (options.get("DnsSupport") != null) {
            attachment.setDnsSupport(options.get("DnsSupport"));
        }
        if (options.get("SecurityGroupReferencingSupport") != null) {
            attachment.setSecurityGroupReferencingSupport(options.get("SecurityGroupReferencingSupport"));
        }
    }

    private static void validateTags(Map<String, String> tags) {
        if (tags == null) {
            return;
        }
        if (tags.size() > MAX_TAGS) {
            throw new AwsException("ServiceQuotaExceededException", "A resource can have at most 50 tags.", 402);
        }
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            if (tag.getKey() == null || tag.getKey().isEmpty() || tag.getKey().length() > 128
                    || (tag.getValue() != null && tag.getValue().length() > 256)) {
                throw validation("Tag key or value is invalid.");
            }
        }
    }

    private static String randomHex(int digits) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < digits; i++) {
            out.append(Character.forDigit(RANDOM.nextInt(16), 16));
        }
        return out.toString();
    }

    public static String encodeToken(int offset) {
        return Base64Url.encode(String.valueOf(offset));
    }

    public static int decodeToken(String token) {
        if (token == null || token.isBlank()) {
            return 0;
        }
        try {
            int offset = Integer.parseInt(Base64Url.decode(token));
            if (offset < 0) {
                throw new NumberFormatException();
            }
            return offset;
        } catch (IllegalArgumentException e) {
            throw validation("NextToken is invalid.");
        }
    }

    private static void require(String value, String field) {
        if (value == null || value.isBlank()) {
            throw missing(field);
        }
    }

    private static AwsException missing(String field) {
        return validation("Missing required parameter: " + field);
    }

    static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static AwsException notFound(String id) {
        return new AwsException("ResourceNotFoundException", "Attachment " + id + " not found.", 404,
                Map.of("ResourceId", String.valueOf(id), "ResourceType", "attachment"));
    }

    @Override
    public String serviceKey() {
        return SERVICE;
    }

    @Override
    public String tagsBodyKey() {
        return "Tags";
    }

    @Override
    public String listTagsResponseKey() {
        return "TagList";
    }

    @Override
    public boolean tagsBodyIsList() {
        return true;
    }

    @Override
    public int tagResourceSuccessStatus() {
        return 200;
    }

    @Override
    public int untagResourceSuccessStatus() {
        return 200;
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        return new LinkedHashMap<>(taggable(arn).getTags());
    }

    @Override
    public synchronized void tagResource(String region, String arn, Map<String, String> tags) {
        NetworkManagerAttachment attachment = taggable(arn);
        Map<String, String> next = new LinkedHashMap<>(attachment.getTags());
        next.putAll(tags);
        validateTags(next);
        attachment.setTags(next);
        attachment.setUpdatedAtMillis(Instant.now().toEpochMilli());
        attachments.put(attachment.getAttachmentId(), attachment);
    }

    @Override
    public synchronized void untagResource(String region, String arn, List<String> tagKeys) {
        NetworkManagerAttachment attachment = taggable(arn);
        Map<String, String> next = new LinkedHashMap<>(attachment.getTags());
        tagKeys.forEach(next::remove);
        attachment.setTags(next);
        attachment.setUpdatedAtMillis(Instant.now().toEpochMilli());
        attachments.put(attachment.getAttachmentId(), attachment);
    }

    private NetworkManagerAttachment taggable(String arn) {
        if (!AwsArnUtils.isArnFor(arn, SERVICE, "attachment")) {
            throw validation("The ARN does not identify a taggable Network Manager resource.");
        }
        return find(AwsArnUtils.parse(arn).resourceId());
    }

    @Override
    public String namespace() {
        return SERVICE;
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, SERVICE, "attachment")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        Map<String, String> held = new LinkedHashMap<>();
        AccountAwareStorageBackend.readInAccount(attachments, parsed.accountId(), parsed.resourceId())
                .ifPresent(a -> held.putAll(a.getTags()));
        return held;
    }

    @Override
    public void clear() {
        attachments.clear();
    }
}
