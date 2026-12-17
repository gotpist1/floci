package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ComputeConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EksPodSubnetsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-west-2";
    private static final String NODE_SUBNET = "subnet-node-a";
    private static final String POD_SUBNET_A = "subnet-pod-a";
    private static final String POD_SUBNET_B = "subnet-pod-b";
    private static final List<String> PREFIXES = List.of("100.64.0.224/28", "100.64.0.208/28");

    private final EksService eksService = mock(EksService.class);
    private final EksClusterManager clusterManager = mock(EksClusterManager.class);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private EksPodSubnets podSubnets;
    private String nodeClasses;
    /** What the manager holds a lease of, and what the node was given, as the real manager keeps them. */
    private final Map<String, List<String>> leases = new HashMap<>();
    private final AtomicReference<List<String>> onNode = new AtomicReference<>();
    private boolean applyWorks = true;

    @BeforeEach
    void setUp() {
        when(config.services().eks().vpcPodPrefixes()).thenReturn(2);
        podSubnets = new EksPodSubnets(eksService, clusterManager, ec2, config);
        nodeClasses = nodeClasses(POD_SUBNET_B, POD_SUBNET_A);
        when(clusterManager.runsVpcPodNetwork(any())).thenReturn(true);
        when(clusterManager.applyPodSubnetPrefixes(any())).thenAnswer(call -> {
            if (applyWorks) {
                onNode.set(List.copyOf(((Cluster) call.getArgument(0)).getNodePodSubnetPrefixes()));
            }
            return applyWorks;
        });
        when(clusterManager.podSubnetPrefixesApplied(any())).thenAnswer(call ->
                ((Cluster) call.getArgument(0)).getNodePodSubnetPrefixes().equals(onNode.get()));
        when(clusterManager.holdsPodSubnetLease(any(), anyList())).thenAnswer(call ->
                call.getArgument(1).equals(leases.get("prod")));
        doAnswer(call -> leases.put("prod", call.getArgument(1))).when(clusterManager).holdPodSubnetLease(any(), anyList());
        doAnswer(call -> leases.remove("prod")).when(clusterManager).dropPodSubnetLease(any());
        when(eksService.recordNodePodSubnet(eq(ACCOUNT), any(), anyString(), anyList())).thenReturn(true);
        when(clusterManager.execInContainerForResult(eq("k3s-prod"), any(), anyInt()))
                .thenAnswer(call -> new ContainerExec.Result(0, nodeClasses, "", false));
        when(ec2.subnetMetadata(REGION, List.of(NODE_SUBNET))).thenReturn(List.of(subnet(NODE_SUBNET, "us-west-2a")));
        when(ec2.subnetMetadata(REGION, List.of(POD_SUBNET_B, POD_SUBNET_A)))
                .thenReturn(List.of(subnet(POD_SUBNET_B, "us-west-2b"), subnet(POD_SUBNET_A, "us-west-2a")));
        when(ec2.allocateSubnetPrefixes(ACCOUNT, REGION, POD_SUBNET_A, 2)).thenReturn(PREFIXES);
    }

    @Test
    void aNodeTakesItsPodAddressesFromTheNodeClassPodSubnetInItsZone() {
        Cluster cluster = cluster();

        podSubnets.reconcile(ACCOUNT, cluster, REGION);

        assertEquals(POD_SUBNET_A, cluster.getNodePodSubnetId());
        assertEquals(PREFIXES, cluster.getNodePodSubnetPrefixes());
        verify(eksService).recordNodePodSubnet(ACCOUNT, cluster, POD_SUBNET_A, PREFIXES);
        verify(clusterManager).applyPodSubnetPrefixes(cluster);
    }

    @Test
    void aClusterThatWasDeletedOrReplacedMeanwhileGetsNothingWrittenAndItsLeaseBack() {
        when(eksService.recordNodePodSubnet(eq(ACCOUNT), any(), anyString(), anyList())).thenReturn(false);
        Cluster cluster = cluster();

        podSubnets.reconcile(ACCOUNT, cluster, REGION);

        PREFIXES.forEach(prefix -> verify(ec2).releaseVpcPrefix(ACCOUNT, REGION, POD_SUBNET_A, prefix));
        assertNull(cluster.getNodePodSubnetId());
        verify(clusterManager, never()).applyPodSubnetPrefixes(any());
    }

    @Test
    void aNodeWhoseContainerWasRestartedInPlaceGetsItsPrefixesAgain() {
        Cluster cluster = cluster();
        podSubnets.reconcile(ACCOUNT, cluster, REGION);
        onNode.set(null);

        podSubnets.reconcile(ACCOUNT, cluster, REGION);

        verify(clusterManager, times(2)).applyPodSubnetPrefixes(cluster);
        verify(ec2, times(1)).allocateSubnetPrefixes(eq(ACCOUNT), eq(REGION), anyString(), anyInt());
    }

    @Test
    void aPodSubnetOnTheVpcDockerNetworkIsNotUsed() {
        when(ec2.effectiveSubnetCidr(ACCOUNT, REGION, POD_SUBNET_A)).thenReturn(Optional.of("100.64.0.0/24"));
        Cluster cluster = cluster();

        podSubnets.reconcile(ACCOUNT, cluster, REGION);

        assertNull(cluster.getNodePodSubnetId());
        verify(ec2, never()).allocateSubnetPrefixes(any(), any(), any(), anyInt());
    }

    @Test
    void aPodSubnetInASecondaryBlockIsUsedEvenThoughFlociGivesItsInstancesASliceOfTheNetwork() {
        when(ec2.effectiveSubnetCidr(ACCOUNT, REGION, POD_SUBNET_A)).thenReturn(Optional.of("10.0.5.0/24"));
        Cluster cluster = cluster();

        podSubnets.reconcile(ACCOUNT, cluster, REGION);

        assertEquals(POD_SUBNET_A, cluster.getNodePodSubnetId());
    }

    @Test
    void aClusterWithoutAutoModeComputeIsNotLookedAt() {
        Cluster cluster = cluster();
        cluster.setComputeConfig(new ComputeConfig(false, List.of(), null));

        podSubnets.reconcile(ACCOUNT, cluster, REGION);

        verify(clusterManager, never()).execInContainerForResult(anyString(), any(), anyInt());
    }

    @Test
    void thePrefixesAreAppliedOnceNotOnEveryPass() {
        Cluster cluster = cluster();

        podSubnets.reconcile(ACCOUNT, cluster, REGION);
        podSubnets.reconcile(ACCOUNT, cluster, REGION);

        verify(clusterManager, times(1)).applyPodSubnetPrefixes(cluster);
        verify(ec2, times(1)).allocateSubnetPrefixes(eq(ACCOUNT), eq(REGION), anyString(), anyInt());
    }

    @Test
    void aFailedApplyIsTriedAgainOnTheNextPass() {
        Cluster cluster = cluster();
        applyWorks = false;

        podSubnets.reconcile(ACCOUNT, cluster, REGION);
        applyWorks = true;
        podSubnets.reconcile(ACCOUNT, cluster, REGION);

        verify(clusterManager, times(2)).applyPodSubnetPrefixes(cluster);
        verify(ec2, times(1)).allocateSubnetPrefixes(eq(ACCOUNT), eq(REGION), anyString(), anyInt());
    }

    @Test
    void aClusterWithoutNodeClassPodSubnetsKeepsItsPodsOnTheNodeSubnet() {
        nodeClasses = "{\"items\": [{\"metadata\": {\"name\": \"default\"}, \"spec\": {\"subnetSelectorTerms\": []}}]}";
        Cluster cluster = cluster();

        podSubnets.reconcile(ACCOUNT, cluster, REGION);

        assertNull(cluster.getNodePodSubnetId());
        verify(ec2, never()).allocateSubnetPrefixes(any(), any(), any(), anyInt());
        verify(clusterManager, never()).applyPodSubnetPrefixes(any());
    }

    @Test
    void aClusterWhoseNodeClassesCannotBeReadIsLeftAsItIs() {
        when(clusterManager.execInContainerForResult(eq("k3s-prod"), any(), anyInt()))
                .thenReturn(new ContainerExec.Result(1, "", "the server doesn't have a resource type", false));
        Cluster cluster = cluster();

        podSubnets.reconcile(ACCOUNT, cluster, REGION);

        assertNull(cluster.getNodePodSubnetId());
        verify(clusterManager, never()).applyPodSubnetPrefixes(any());
    }

    @Test
    void aNodeNotOnTheVpcPodNetworkIsNotLookedAt() {
        when(clusterManager.runsVpcPodNetwork(any())).thenReturn(false);

        podSubnets.reconcile(ACCOUNT, cluster(), REGION);

        verify(clusterManager, never()).execInContainerForResult(anyString(), any(), anyInt());
    }

    @Test
    void aPodSubnetNoNodeClassNamesAnyMoreIsReplacedAndItsPrefixesGivenBack() {
        Cluster cluster = cluster();
        podSubnets.reconcile(ACCOUNT, cluster, REGION);
        String other = "subnet-pod-c";
        nodeClasses = nodeClasses(other);
        when(ec2.subnetMetadata(REGION, List.of(other))).thenReturn(List.of(subnet(other, "us-west-2a")));
        List<String> otherPrefixes = List.of("100.64.1.224/28", "100.64.1.208/28");
        when(ec2.allocateSubnetPrefixes(ACCOUNT, REGION, other, 2)).thenReturn(otherPrefixes);

        podSubnets.reconcile(ACCOUNT, cluster, REGION);

        PREFIXES.forEach(prefix -> verify(ec2).releaseVpcPrefix(ACCOUNT, REGION, POD_SUBNET_A, prefix));
        assertEquals(other, cluster.getNodePodSubnetId());
        assertEquals(otherPrefixes, cluster.getNodePodSubnetPrefixes());
        verify(clusterManager, times(2)).applyPodSubnetPrefixes(cluster);
    }

    @Test
    void afterARestartTheRecordedPrefixesAreReservedAgainNotLeasedAnew() {
        Cluster cluster = cluster();
        cluster.setNodePodSubnetId(POD_SUBNET_A);
        cluster.setNodePodSubnetPrefixes(new ArrayList<>(PREFIXES));
        when(ec2.reserveSubnetPrefixes(ACCOUNT, REGION, POD_SUBNET_A, PREFIXES)).thenReturn(PREFIXES);

        podSubnets.reconcile(ACCOUNT, cluster, REGION);

        assertEquals(PREFIXES, cluster.getNodePodSubnetPrefixes());
        verify(ec2, never()).allocateSubnetPrefixes(any(), any(), any(), anyInt());
        verify(clusterManager).applyPodSubnetPrefixes(cluster);
    }

    @Test
    void prefixesAnotherHolderTookDuringTheRestartAreGivenUpForNewOnes() {
        Cluster cluster = cluster();
        cluster.setNodePodSubnetId(POD_SUBNET_A);
        cluster.setNodePodSubnetPrefixes(new ArrayList<>(PREFIXES));
        when(ec2.reserveSubnetPrefixes(ACCOUNT, REGION, POD_SUBNET_A, PREFIXES)).thenReturn(List.of(PREFIXES.get(0)));

        podSubnets.reconcile(ACCOUNT, cluster, REGION);

        verify(ec2).releaseVpcPrefix(ACCOUNT, REGION, POD_SUBNET_A, PREFIXES.get(0));
        verify(ec2).allocateSubnetPrefixes(ACCOUNT, REGION, POD_SUBNET_A, 2);
        assertEquals(PREFIXES, cluster.getNodePodSubnetPrefixes());
    }

    @Test
    void aSubnetWithNoFreePrefixLeavesThePodsOnTheNodeSubnet() {
        when(ec2.allocateSubnetPrefixes(ACCOUNT, REGION, POD_SUBNET_A, 2)).thenReturn(List.of());
        Cluster cluster = cluster();

        podSubnets.reconcile(ACCOUNT, cluster, REGION);

        assertNull(cluster.getNodePodSubnetId());
        verify(clusterManager, never()).applyPodSubnetPrefixes(any());
    }

    private static Cluster cluster() {
        Cluster cluster = new Cluster();
        cluster.setName("prod");
        cluster.setArn("arn:aws:eks:us-west-2:000000000000:cluster/prod");
        cluster.setContainerId("k3s-prod");
        cluster.setNodeSubnetId(NODE_SUBNET);
        cluster.setNodePrivateIp("10.0.1.10");
        cluster.setComputeConfig(new ComputeConfig(true, List.of("general-purpose"), null));
        return cluster;
    }

    private static Subnet subnet(String id, String zone) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId(id);
        subnet.setAvailabilityZone(zone);
        subnet.setCidrBlock("100.64.0.0/24");
        return subnet;
    }

    private static String nodeClasses(String... podSubnets) {
        StringBuilder terms = new StringBuilder();
        for (String id : podSubnets) {
            terms.append(terms.isEmpty() ? "" : ",").append("{\"id\": \"").append(id).append("\"}");
        }
        return "{\"items\": [{\"metadata\": {\"name\": \"default\"}, \"spec\": {\"podSubnetSelectorTerms\": ["
                + terms + "]}}]}";
    }
}
