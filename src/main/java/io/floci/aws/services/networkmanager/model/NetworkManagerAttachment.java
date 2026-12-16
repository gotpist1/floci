package io.floci.aws.services.networkmanager.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
public class NetworkManagerAttachment {
    private String attachmentId;
    private String coreNetworkId;
    private String coreNetworkArn;
    private String ownerAccountId;
    private String state;
    private String edgeLocation;
    private String resourceArn;
    private String segmentName;
    private String clientToken;
    private List<String> subnetArns = new ArrayList<>();
    private boolean ipv6Support;
    private boolean applianceModeSupport;
    private boolean dnsSupport = true;
    private boolean securityGroupReferencingSupport = true;
    private Map<String, String> tags = new LinkedHashMap<>();
    private long createdAtMillis;
    private long updatedAtMillis;

    public NetworkManagerAttachment() {}

    public String getAttachmentId() { return attachmentId; }
    public void setAttachmentId(String attachmentId) { this.attachmentId = attachmentId; }
    public String getCoreNetworkId() { return coreNetworkId; }
    public void setCoreNetworkId(String coreNetworkId) { this.coreNetworkId = coreNetworkId; }
    public String getCoreNetworkArn() { return coreNetworkArn; }
    public void setCoreNetworkArn(String coreNetworkArn) { this.coreNetworkArn = coreNetworkArn; }
    public String getOwnerAccountId() { return ownerAccountId; }
    public void setOwnerAccountId(String ownerAccountId) { this.ownerAccountId = ownerAccountId; }
    public String getState() { return state; }
    public void setState(String state) { this.state = state; }
    public String getEdgeLocation() { return edgeLocation; }
    public void setEdgeLocation(String edgeLocation) { this.edgeLocation = edgeLocation; }
    public String getResourceArn() { return resourceArn; }
    public void setResourceArn(String resourceArn) { this.resourceArn = resourceArn; }
    public String getSegmentName() { return segmentName; }
    public void setSegmentName(String segmentName) { this.segmentName = segmentName; }
    public String getClientToken() { return clientToken; }
    public void setClientToken(String clientToken) { this.clientToken = clientToken; }
    public List<String> getSubnetArns() { return subnetArns; }
    public void setSubnetArns(List<String> subnetArns) {
        this.subnetArns = subnetArns == null ? new ArrayList<>() : new ArrayList<>(subnetArns);
    }
    public boolean isIpv6Support() { return ipv6Support; }
    public void setIpv6Support(boolean ipv6Support) { this.ipv6Support = ipv6Support; }
    public boolean isApplianceModeSupport() { return applianceModeSupport; }
    public void setApplianceModeSupport(boolean applianceModeSupport) { this.applianceModeSupport = applianceModeSupport; }
    public boolean isDnsSupport() { return dnsSupport; }
    public void setDnsSupport(boolean dnsSupport) { this.dnsSupport = dnsSupport; }
    public boolean isSecurityGroupReferencingSupport() { return securityGroupReferencingSupport; }
    public void setSecurityGroupReferencingSupport(boolean value) { this.securityGroupReferencingSupport = value; }
    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) {
        this.tags = tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags);
    }
    public long getCreatedAtMillis() { return createdAtMillis; }
    public void setCreatedAtMillis(long createdAtMillis) { this.createdAtMillis = createdAtMillis; }
    public long getUpdatedAtMillis() { return updatedAtMillis; }
    public void setUpdatedAtMillis(long updatedAtMillis) { this.updatedAtMillis = updatedAtMillis; }
}
