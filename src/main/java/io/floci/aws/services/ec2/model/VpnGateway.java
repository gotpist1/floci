package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/**
 * A Site-to-Site VPN virtual private gateway. {@code state} is {@code available}, or {@code deleted} once
 * DeleteVpnGateway has run: AWS keeps describing a deleted gateway by id for a while, so Floci keeps it for an hour
 * from {@code deletedAt}. A gateway is attached to at most one VPC.
 */
@RegisterForReflection
public record VpnGateway(
        String vpnGatewayId,
        String state,
        String type,
        Long amazonSideAsn,
        String availabilityZone,
        List<Attachment> attachments,
        Instant deletedAt) {

    public static final String AVAILABLE = "available";
    public static final String DELETED = "deleted";

    public static final String ATTACHED = "attached";
    public static final String DETACHED = "detached";

    /** The attachment of the gateway to one VPC; {@code detached} is reported once, then dropped. */
    @RegisterForReflection
    public record Attachment(String vpcId, String state) {
    }

    public VpnGateway {
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
    }

    /** Derived from {@code state}; kept out of the stored form, which Jackson would otherwise write as a property. */
    @JsonIgnore
    public boolean isDeleted() {
        return DELETED.equals(state);
    }

    /** The VPC the gateway is attached to, if any. */
    public String attachedVpcId() {
        return attachments.stream().filter(attachment -> ATTACHED.equals(attachment.state()))
                .map(Attachment::vpcId).findFirst().orElse(null);
    }

    public VpnGateway withAttachments(List<Attachment> newAttachments) {
        return new VpnGateway(vpnGatewayId, state, type, amazonSideAsn, availabilityZone, newAttachments, deletedAt);
    }

    public VpnGateway asDeleted(Instant at) {
        return new VpnGateway(vpnGatewayId, DELETED, type, amazonSideAsn, availabilityZone, List.of(), at);
    }
}
