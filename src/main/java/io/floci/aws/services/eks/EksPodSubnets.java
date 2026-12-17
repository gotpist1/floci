package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.eks.model.Cluster;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * EKS Auto Mode's pod subnets: a NodeClass with {@code podSubnetSelectorTerms} has its nodes' pods take addresses from
 * those subnets, which the {@code VPC CNI}'s custom networking does with an ENIConfig on other clusters. A node's pods
 * take addresses from the first such subnet in the node's Availability Zone, /28 prefixes of it, as they take the node
 * subnet's with {@code vpc-pod-network}; it applies to the node of a cluster on that network, which
 * is the one Floci runs, and not to the nodes Auto Mode compute launches. Only {@code id} terms are read.
 *
 * <p>A cluster learns its NodeClasses after its node is up, when its add-ons and charts are installed, so this reads
 * them from the cluster and gives the running node the prefixes, as {@link EksClusterManager#applyPodSubnetPrefixes}
 * does: pods started from then on take the new addresses, and those running keep theirs.
 */
@ApplicationScoped
public class EksPodSubnets {

    private static final Logger LOG = Logger.getLogger(EksPodSubnets.class);

    private final EksService eksService;
    private final EksClusterManager clusterManager;
    private final Ec2Service ec2;
    private final EmulatorConfig config;
    private final EksAutoModeKubectl kubectl;
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "eks-pod-subnets"));

    @Inject
    public EksPodSubnets(EksService eksService, EksClusterManager clusterManager, Ec2Service ec2,
                         EmulatorConfig config) {
        this.eksService = eksService;
        this.clusterManager = clusterManager;
        this.ec2 = ec2;
        this.config = config;
        this.kubectl = new EksAutoModeKubectl(clusterManager);
    }

    void onStart(@Observes StartupEvent event) {
        // Observing the startup event creates the bean, which starts the reconciler.
    }

    @PostConstruct
    void start() {
        if (!config.services().eks().mock() && config.services().eks().vpcPodNetwork()) {
            scheduler.scheduleAtFixedRate(this::reconcileAll, 10, 10, TimeUnit.SECONDS);
        }
    }

    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
    }

    void reconcileAll() {
        for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : eksService.runningClusters()) {
            Cluster cluster = entry.value();
            String region = eksService.clusterRegion(cluster);
            try {
                RequestScopes.runAs(entry.accountId(), region, () -> reconcile(entry.accountId(), cluster, region));
            } catch (RuntimeException e) {
                LOG.warnv(e, "The pod subnets of EKS cluster {0} were not reconciled", cluster.getName());
            }
        }
    }

    synchronized void reconcile(String accountId, Cluster cluster, String region) {
        if (!EksClusterManager.computeOn(cluster) || cluster.getNodeSubnetId() == null
                || !clusterManager.runsVpcPodNetwork(cluster)) {
            return;
        }
        String subnetId = podSubnetId(accountId, cluster, region);
        if (subnetId == null) {
            return;
        }
        List<String> prefixes = cluster.getNodePodSubnetPrefixes();
        if (!subnetId.equals(cluster.getNodePodSubnetId()) || prefixes == null || prefixes.isEmpty()) {
            release(accountId, cluster, region);
            prefixes = ec2.allocateSubnetPrefixes(accountId, region, subnetId, config.services().eks().vpcPodPrefixes());
            if (prefixes.isEmpty()) {
                LOG.warnv("EKS cluster {0} keeps its pods on the node subnet: pod subnet {1} has no free /28",
                        cluster.getName(), subnetId);
                return;
            }
            if (!eksService.recordNodePodSubnet(accountId, cluster, subnetId, prefixes)) {
                prefixes.forEach(prefix -> ec2.releaseVpcPrefix(accountId, region, subnetId, prefix));
                return;
            }
            cluster.setNodePodSubnetId(subnetId);
            cluster.setNodePodSubnetPrefixes(new ArrayList<>(prefixes));
            clusterManager.holdPodSubnetLease(cluster, prefixes);
        } else if (!clusterManager.holdsPodSubnetLease(cluster, prefixes)) {
            // After a restart the record holds the prefixes and nothing holds them: take them back, or lease again.
            List<String> reserved = ec2.reserveSubnetPrefixes(accountId, region, subnetId, prefixes);
            if (reserved.size() != prefixes.size()) {
                reserved.forEach(prefix -> ec2.releaseVpcPrefix(accountId, region, subnetId, prefix));
                cluster.setNodePodSubnetId(null);
                cluster.setNodePodSubnetPrefixes(null);
                reconcile(accountId, cluster, region);
                return;
            }
            clusterManager.holdPodSubnetLease(cluster, prefixes);
        }
        if (!clusterManager.podSubnetPrefixesApplied(cluster)) {
            clusterManager.applyPodSubnetPrefixes(cluster);
        }
    }

    private void release(String accountId, Cluster cluster, String region) {
        if (cluster.getNodePodSubnetId() != null && cluster.getNodePodSubnetPrefixes() != null) {
            cluster.getNodePodSubnetPrefixes().forEach(prefix ->
                    ec2.releaseVpcPrefix(accountId, region, cluster.getNodePodSubnetId(), prefix));
        }
        cluster.setNodePodSubnetId(null);
        cluster.setNodePodSubnetPrefixes(null);
        clusterManager.dropPodSubnetLease(cluster);
    }

    /**
     * The pod subnet of the first NodeClass naming one in the node's zone, or {@code null} when there is none, the
     * cluster has no NodeClass yet, or it cannot be read: a cluster without the Auto Mode CRDs answers an error.
     */
    private String podSubnetId(String accountId, Cluster cluster, String region) {
        List<Subnet> nodeSubnet = ec2.subnetMetadata(region, List.of(cluster.getNodeSubnetId()));
        if (nodeSubnet.isEmpty() || nodeSubnet.getFirst().getAvailabilityZone() == null) {
            return null;
        }
        String zone = nodeSubnet.getFirst().getAvailabilityZone();
        JsonNode nodeClasses;
        try {
            nodeClasses = kubectl.list(cluster, "nodeclasses.eks.amazonaws.com");
        } catch (RuntimeException e) {
            LOG.debugv("EKS cluster {0} has no NodeClasses to read: {1}", cluster.getName(), e.getMessage());
            return null;
        }
        for (JsonNode nodeClass : nodeClasses.path("items")) {
            List<String> ids = new ArrayList<>();
            nodeClass.path("spec").path("podSubnetSelectorTerms").forEach(term -> {
                String id = JsonNodes.asText(term.path("id"), "");
                if (!id.isEmpty()) {
                    ids.add(id);
                }
            });
            for (Subnet subnet : ec2.subnetMetadata(region, ids)) {
                if (!zone.equals(subnet.getAvailabilityZone())) {
                    continue;
                }
                if (onVpcNetwork(accountId, region, subnet)) {
                    // Addresses of the VPC's own Docker network are held by its containers, and its peers answer them.
                    LOG.debugv("Pod subnet {0} of EKS cluster {1} is on the VPC network: not used", subnet.getSubnetId(),
                            cluster.getName());
                    continue;
                }
                return subnet.getSubnetId();
            }
        }
        return null;
    }

    /**
     * Whether the subnet's declared addresses are the ones on the VPC's Docker network. A subnet in a secondary CIDR
     * block lies outside it, so Floci gives the subnet's instances a slice of the network instead, and the declared
     * addresses belong to nothing there.
     */
    private boolean onVpcNetwork(String accountId, String region, Subnet subnet) {
        return ec2.effectiveSubnetCidr(accountId, region, subnet.getSubnetId())
                .filter(effective -> effective.equals(subnet.getCidrBlock())).isPresent();
    }
}
