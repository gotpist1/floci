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
import software.amazon.awssdk.services.ec2.model.Ipam;
import software.amazon.awssdk.services.ec2.model.IpamPoolAllocation;
import software.amazon.awssdk.services.ec2.model.Vpc;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A VPC created from an IPAM pool takes the first free block of the netmask length, and gives it back when deleted. */
@QuarkusTest
class Ec2CreateVpcFromIpamPoolIntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();
    private Ec2Client ec2;
    private String pool;

    @BeforeEach
    void createPool() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), "210987654324", Region.US_EAST_1);
        cleanup.register(ec2::close);
        Ipam ipam = ec2.createIpam(r -> r.operatingRegions(o -> o.regionName("us-east-1"))).ipam();
        cleanup.register(() -> ec2.deleteIpam(r -> r.ipamId(ipam.ipamId())));
        pool = ec2.createIpamPool(r -> r.ipamScopeId(ipam.privateDefaultScopeId()).addressFamily("ipv4")
                .locale("us-east-1")).ipamPool().ipamPoolId();
        cleanup.register(() -> ec2.deleteIpamPool(r -> r.ipamPoolId(pool)));
        ec2.provisionIpamPoolCidr(r -> r.ipamPoolId(pool).cidr("10.70.0.0/22"));
    }

    private Vpc create(int netmask) {
        Vpc vpc = ec2.createVpc(r -> r.ipv4IpamPoolId(pool).ipv4NetmaskLength(netmask)).vpc();
        cleanup.register(() -> {
            try {
                ec2.deleteVpc(r -> r.vpcId(vpc.vpcId()));
            } catch (Ec2Exception e) {
                // a test deleted it already
            }
        });
        return vpc;
    }

    private List<IpamPoolAllocation> allocations() {
        return ec2.getIpamPoolAllocations(r -> r.ipamPoolId(pool)).ipamPoolAllocations();
    }

    @Test
    void theVpcTakesTheFirstFreeBlockAndReportsIt() {
        Vpc first = create(24);
        Vpc second = create(24);

        assertEquals("10.70.0.0/24", first.cidrBlock());
        assertEquals("10.70.1.0/24", second.cidrBlock());
        assertEquals("10.70.0.0/24", ec2.describeVpcs(r -> r.vpcIds(first.vpcId())).vpcs().getFirst().cidrBlock());
        assertEquals(List.of("10.70.0.0/24"), first.cidrBlockAssociationSet().stream()
                .map(a -> a.cidrBlock()).toList());
    }

    @Test
    void thePoolReportsTheVpcAsHoldingTheAllocation() {
        Vpc vpc = create(24);

        IpamPoolAllocation held = allocations().getFirst();
        assertEquals("10.70.0.0/24", held.cidr());
        assertEquals("vpc", held.resourceTypeAsString());
        assertEquals(vpc.vpcId(), held.resourceId());
    }

    @Test
    void deletingTheVpcGivesTheBlockBack() {
        Vpc first = create(24);
        ec2.deleteVpc(r -> r.vpcId(first.vpcId()));

        assertEquals(List.of(), allocations());
        assertEquals("10.70.0.0/24", create(24).cidrBlock());
    }

    @Test
    void aPoolWithNoFreeBlockRefusesAndLeavesNoVpc() {
        create(23);
        create(23);
        int before = ec2.describeVpcs().vpcs().size();

        Ec2Exception failure = assertThrows(Ec2Exception.class,
                () -> ec2.createVpc(r -> r.ipv4IpamPoolId(pool).ipv4NetmaskLength(23)));

        assertEquals("InsufficientCidrBlocks", failure.awsErrorDetails().errorCode());
        assertEquals(before, ec2.describeVpcs().vpcs().size());
        assertEquals(2, allocations().size());
    }

    @Test
    void aPoolWithoutANetmaskLengthIsRefused() {
        Ec2Exception failure = assertThrows(Ec2Exception.class, () -> ec2.createVpc(r -> r.ipv4IpamPoolId(pool)));

        assertEquals("MissingParameter", failure.awsErrorDetails().errorCode());
        assertTrue(allocations().isEmpty());
    }

    @Test
    void anotherVpcDoesNotTakeTheSameBlock() {
        assertNotEquals(create(24).cidrBlock(), create(24).cidrBlock());
    }
}
