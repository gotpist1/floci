package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Route;
import software.amazon.awssdk.services.networkmanager.NetworkManagerClient;
import software.amazon.awssdk.services.networkmanager.model.Attachment;
import software.amazon.awssdk.services.networkmanager.model.AttachmentState;
import software.amazon.awssdk.services.networkmanager.model.ResourceNotFoundException;
import software.amazon.awssdk.services.networkmanager.model.Tag;
import software.amazon.awssdk.services.networkmanager.model.VpcAttachment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetworkManagerTest {
    private static final String CORE_NETWORK_ID = "core-network-0123456789abcdef0";

    @Test
    void vpcAttachmentAndCoreNetworkRoute() {
        try (NetworkManagerClient client = TestFixtures.networkManagerClient();
             Ec2Client ec2 = TestFixtures.ec2Client()) {
            String region = ec2.serviceClientConfiguration().region().id();
            String vpcId = ec2.createVpc(r -> r.cidrBlock("10.77.0.0/16")).vpc().vpcId();
            String subnetId = ec2.createSubnet(r -> r.vpcId(vpcId).cidrBlock("10.77.1.0/24")).subnet().subnetId();
            String account = ec2.describeVpcs(r -> r.vpcIds(vpcId)).vpcs().get(0).ownerId();
            String vpcArn = "arn:aws:ec2:" + region + ":" + account + ":vpc/" + vpcId;
            String subnetArn = "arn:aws:ec2:" + region + ":" + account + ":subnet/" + subnetId;
            String attachmentId = null;
            try {
                VpcAttachment created = client.createVpcAttachment(r -> r.coreNetworkId(CORE_NETWORK_ID)
                        .vpcArn(vpcArn).subnetArns(subnetArn)
                        .tags(Tag.builder().key("segment").value("sdk").build())).vpcAttachment();
                Attachment attachment = created.attachment();
                attachmentId = attachment.attachmentId();
                assertEquals(AttachmentState.AVAILABLE, attachment.state());
                assertEquals("sdk", attachment.segmentName());
                assertEquals(region, attachment.edgeLocation());
                assertEquals("arn:aws:networkmanager::" + account + ":core-network/" + CORE_NETWORK_ID,
                        attachment.coreNetworkArn());

                String coreNetworkArn = attachment.coreNetworkArn();
                ec2.createRoute(r -> r.routeTableId(
                                ec2.describeRouteTables(f -> f.filters(x -> x.name("vpc-id").values(vpcId)))
                                        .routeTables().get(0).routeTableId())
                        .destinationCidrBlock("0.0.0.0/0").coreNetworkArn(coreNetworkArn));
                Route route = ec2.describeRouteTables(f -> f.filters(x -> x.name("vpc-id").values(vpcId)))
                        .routeTables().get(0).routes().stream()
                        .filter(x -> "0.0.0.0/0".equals(x.destinationCidrBlock())).findFirst().orElseThrow();
                assertEquals(coreNetworkArn, route.coreNetworkArn());
                assertEquals("active", route.stateAsString());

                String id = attachmentId;
                assertTrue(client.listAttachments(r -> r.coreNetworkId(CORE_NETWORK_ID)).attachments().stream()
                        .anyMatch(a -> id.equals(a.attachmentId())));
                client.deleteAttachment(r -> r.attachmentId(id));
                assertThrows(ResourceNotFoundException.class, () -> client.getVpcAttachment(r -> r.attachmentId(id)));
                attachmentId = null;
            } finally {
                if (attachmentId != null) {
                    String id = attachmentId;
                    client.deleteAttachment(r -> r.attachmentId(id));
                }
            }
        }
    }
}
