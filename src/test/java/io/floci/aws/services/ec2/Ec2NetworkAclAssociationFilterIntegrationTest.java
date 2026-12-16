package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.NetworkAcl;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** DescribeNetworkAcls finds the ACL of an association by the association's id or by its subnet and ACL. */
@QuarkusTest
class Ec2NetworkAclAssociationFilterIntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();
    private Ec2Client ec2;
    private String vpc;
    private String subnet;
    private String acl;
    private String associationId;

    @BeforeEach
    void createNetwork() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), "210987654323", Region.US_EAST_1);
        cleanup.register(ec2::close);
        vpc = ec2.createVpc(r -> r.cidrBlock("10.61.0.0/16")).vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(r -> r.vpcId(vpc)));
        subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.61.1.0/24")).subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(r -> r.subnetId(subnet)));
        // a second ACL, so the subnet's association moves off the VPC's default one and the VPC has two to tell apart
        acl = ec2.createNetworkAcl(r -> r.vpcId(vpc)).networkAcl().networkAclId();
        String current = ec2.describeNetworkAcls(r -> r.filters(filter("association.subnet-id", subnet)))
                .networkAcls().getFirst().associations().getFirst().networkAclAssociationId();
        associationId = ec2.replaceNetworkAclAssociation(r -> r.associationId(current).networkAclId(acl))
                .newAssociationId();
        cleanup.register(() -> ec2.deleteNetworkAcl(r -> r.networkAclId(acl)));
        // runs before the ACL goes, which refuses to while the subnet is still associated with it
        String defaultAcl = ec2.describeNetworkAcls(r -> r.filters(filter("vpc-id", vpc), filter("default", "true")))
                .networkAcls().getFirst().networkAclId();
        cleanup.register(() -> ec2.replaceNetworkAclAssociation(r -> r.associationId(associationId)
                .networkAclId(defaultAcl)));
    }

    @Test
    void anAssociationIdFindsTheAclItBelongsTo() {
        List<NetworkAcl> found = ec2.describeNetworkAcls(r -> r.filters(filter("association.association-id", associationId)))
                .networkAcls();

        assertEquals(List.of(acl), found.stream().map(NetworkAcl::networkAclId).toList());
    }

    @Test
    void anAclHoldingTwoAssociationsIsFoundOnceByEitherOfThem() {
        String second = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.61.2.0/24")).subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(r -> r.subnetId(second)));
        String defaultAssociation = ec2.describeNetworkAcls(r -> r.filters(filter("association.subnet-id", second)))
                .networkAcls().getFirst().associations().getFirst().networkAclAssociationId();
        String moved = ec2.replaceNetworkAclAssociation(r -> r.associationId(defaultAssociation).networkAclId(acl))
                .newAssociationId();
        String defaultAcl = ec2.describeNetworkAcls(r -> r.filters(filter("vpc-id", vpc), filter("default", "true")))
                .networkAcls().getFirst().networkAclId();
        cleanup.register(() -> ec2.replaceNetworkAclAssociation(r -> r.associationId(moved).networkAclId(defaultAcl)));

        for (String id : List.of(associationId, moved)) {
            List<NetworkAcl> found = ec2.describeNetworkAcls(r -> r.filters(filter("association.association-id", id)))
                    .networkAcls();
            assertEquals(List.of(acl), found.stream().map(NetworkAcl::networkAclId).toList());
        }
    }

    @Test
    void aTagNameFindsTheAclWithThatTag() {
        ec2.createTags(r -> r.resources(acl).tags(t -> t.key("Name").value("filtered-acl")));

        List<NetworkAcl> byValue = ec2.describeNetworkAcls(r -> r.filters(filter("vpc-id", vpc),
                filter("tag:Name", "filtered-acl"))).networkAcls();
        List<NetworkAcl> byKey = ec2.describeNetworkAcls(r -> r.filters(filter("vpc-id", vpc), filter("tag-key", "Name")))
                .networkAcls();
        List<NetworkAcl> other = ec2.describeNetworkAcls(r -> r.filters(filter("vpc-id", vpc),
                filter("tag:Name", "no-such-acl"))).networkAcls();

        assertEquals(List.of(acl), byValue.stream().map(NetworkAcl::networkAclId).toList());
        assertEquals(List.of(acl), byKey.stream().map(NetworkAcl::networkAclId).toList());
        assertEquals(List.of(), other);
    }

    @Test
    void anAssociationIdOfNoAclFindsNone() {
        assertEquals(List.of(), ec2.describeNetworkAcls(r -> r.filters(
                filter("association.association-id", "aclassoc-0123456789abcdef0"))).networkAcls());
    }

    @Test
    void anAclIdFindsTheAclWhoseAssociationItIs() {
        List<NetworkAcl> found = ec2.describeNetworkAcls(r -> r.filters(filter("association.network-acl-id", acl)))
                .networkAcls();

        assertEquals(List.of(acl), found.stream().map(NetworkAcl::networkAclId).toList());
    }

    private static Filter filter(String name, String value) {
        return Filter.builder().name(name).values(value).build();
    }
}
