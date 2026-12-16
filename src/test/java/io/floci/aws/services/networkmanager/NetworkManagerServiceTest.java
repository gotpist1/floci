package io.floci.aws.services.networkmanager;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.networkmanager.model.NetworkManagerAttachment;
import io.floci.aws.services.ram.RamService;
import io.floci.aws.services.ram.model.SharedResource;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NetworkManagerServiceTest {
    private static final String ACCOUNT = "000000000000";
    private static final String CORE = "core-network-0123456789abcdef0";
    private static final String VPC_ARN = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/vpc-0123456789abcdef0";
    private static final String SUBNET_ARN = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":subnet/subnet-0123456789abcdef0";

    private Ec2Service ec2;
    private RamService ram;
    private NetworkManagerService service;

    @BeforeEach
    void setUp() {
        ec2 = mock(Ec2Service.class);
        ram = mock(RamService.class);
        Vpc vpc = mock(Vpc.class);
        when(vpc.getVpcId()).thenReturn("vpc-0123456789abcdef0");
        Subnet subnet = mock(Subnet.class);
        when(subnet.getSubnetId()).thenReturn("subnet-0123456789abcdef0");
        when(subnet.getVpcId()).thenReturn("vpc-0123456789abcdef0");
        when(ec2.describeVpcs(eq("us-east-1"), eq(List.of("vpc-0123456789abcdef0")), anyMap()))
                .thenReturn(List.of(vpc));
        when(ec2.describeSubnets(eq("us-east-1"), anyList(), anyMap())).thenReturn(List.of(subnet));
        when(ram.listResources(anyString(), anyString(), anyList(), anyString())).thenReturn(List.of());
        service = new NetworkManagerService(new InMemoryStorage<>(), new RegionResolver("us-east-1", ACCOUNT), ec2,
                ram);
    }

    private NetworkManagerAttachment create(Map<String, String> tags) {
        return service.createVpcAttachment(CORE, VPC_ARN, List.of(SUBNET_ARN), null, tags, null, "us-west-2");
    }

    @Test
    void synthesisesTheCoreNetworkArnInTheCallersAccount() {
        NetworkManagerAttachment attachment = create(null);

        assertEquals("arn:aws:networkmanager::" + ACCOUNT + ":core-network/" + CORE, attachment.getCoreNetworkArn());
        assertEquals("AVAILABLE", attachment.getState());
        assertEquals("us-east-1", attachment.getEdgeLocation());
        assertNull(attachment.getSegmentName());
    }

    @Test
    void usesTheAccountOfACoreNetworkSharedThroughRam() {
        String shared = "arn:aws:networkmanager::111122223333:core-network/" + CORE;
        when(ram.listResources(eq(ACCOUNT), eq("OTHER-ACCOUNTS"), anyList(), eq("us-west-2")))
                .thenReturn(List.of(new SharedResource(shared, "networkmanager:core-network", "share", "AVAILABLE")));
        when(ram.isResourceSharedWithAccount(shared, ACCOUNT, "us-west-2")).thenReturn(true);

        assertEquals(shared, create(null).getCoreNetworkArn());
    }

    @Test
    void ignoresAShareThatIsNotYetAccepted() {
        String shared = "arn:aws:networkmanager::111122223333:core-network/" + CORE;
        when(ram.listResources(anyString(), anyString(), anyList(), anyString()))
                .thenReturn(List.of(new SharedResource(shared, "networkmanager:core-network", "share", "AVAILABLE")));
        when(ram.isResourceSharedWithAccount(any(), any(), any())).thenReturn(false);

        assertEquals("arn:aws:networkmanager::" + ACCOUNT + ":core-network/" + CORE,
                create(null).getCoreNetworkArn());
    }

    @Test
    void takesTheSegmentFromTheSegmentTag() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("segment", "prod");

        assertEquals("prod", create(tags).getSegmentName());
    }

    @Test
    void refusesMalformedAndUnknownResources() {
        assertEquals("ValidationException", assertThrows(AwsException.class, () -> service.createVpcAttachment(
                "bad", VPC_ARN, List.of(SUBNET_ARN), null, null, null, "us-west-2")).getErrorCode());
        assertEquals("ValidationException", assertThrows(AwsException.class, () -> service.createVpcAttachment(
                CORE, SUBNET_ARN, List.of(SUBNET_ARN), null, null, null, "us-west-2")).getErrorCode());
        when(ec2.describeVpcs(anyString(), anyList(), anyMap())).thenReturn(List.of());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, () -> create(null))
                .getErrorCode());
    }

    @Test
    void refusesASubnetOfAnotherVpc() {
        Subnet other = mock(Subnet.class);
        when(other.getSubnetId()).thenReturn("subnet-0123456789abcdef0");
        when(other.getVpcId()).thenReturn("vpc-ffffffffffffffff0");
        when(ec2.describeSubnets(anyString(), anyList(), anyMap())).thenReturn(List.of(other));

        assertEquals("ValidationException", assertThrows(AwsException.class, () -> create(null)).getErrorCode());
    }

    @Test
    void aSecondAttachmentOfTheSameVpcConflictsAndARepeatedTokenIsIdempotent() {
        NetworkManagerAttachment first = service.createVpcAttachment(CORE, VPC_ARN, List.of(SUBNET_ARN), null, null,
                "token", "us-west-2");

        assertEquals(first.getAttachmentId(), service.createVpcAttachment(CORE, VPC_ARN, List.of(SUBNET_ARN), null,
                null, "token", "us-west-2").getAttachmentId());
        assertEquals("ConflictException", assertThrows(AwsException.class, () -> create(null)).getErrorCode());
    }

    @Test
    void deleteReturnsDeletingAndForgetsTheAttachment() {
        NetworkManagerAttachment attachment = create(null);

        assertEquals("DELETING", service.deleteAttachment(attachment.getAttachmentId()).getState());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.getVpcAttachment(attachment.getAttachmentId())).getErrorCode());
    }

    @Test
    void tagOperationsMergeAndRemoveByKey() {
        NetworkManagerAttachment attachment = create(Map.of("a", "1"));
        String arn = service.attachmentArn(attachment);

        service.tagResource("us-west-2", arn, Map.of("b", "2"));
        assertEquals(Map.of("a", "1", "b", "2"), service.listTags("us-west-2", arn));
        service.untagResource("us-west-2", arn, List.of("a"));
        assertEquals(Map.of("b", "2"), service.listTags("us-west-2", arn));
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> service.listTags("us-west-2", "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/vpc-1"))
                .getErrorCode());
    }

    @Test
    void updateAddsAndRemovesSubnetsButKeepsOne() {
        NetworkManagerAttachment attachment = create(null);

        assertEquals("ValidationException", assertThrows(AwsException.class, () -> service.updateVpcAttachment(
                attachment.getAttachmentId(), null, List.of(SUBNET_ARN), null)).getErrorCode());
        NetworkManagerAttachment updated = service.updateVpcAttachment(attachment.getAttachmentId(), null, null,
                Map.of("ApplianceModeSupport", true));
        assertTrue(updated.isApplianceModeSupport());
    }

    @Test
    void listFiltersByCoreNetworkAndState() {
        create(null);

        assertEquals(1, service.listAttachments(CORE, "VPC", "us-east-1", "AVAILABLE").size());
        assertEquals(0, service.listAttachments(CORE, null, null, "DELETING").size());
        assertEquals(0, service.listAttachments("core-network-ffffffffffffffff", null, null, null).size());
    }
}
