package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;

/**
 * Refuses to start Floci with an invalid {@code floci.services.eks.endpoint-host}, or, with the VPC pod network on, a
 * {@code floci.services.eks.vpc-pod-prefixes} out of range, or a {@code floci.services.eks.worker-nodes} that is unknown
 * or that the pod network does not allow. Checked once here, before persisted clusters are restored,
 * so a typo stops the boot instead of failing every cluster on restore. Metadata-only EKS (disabled or mock) never uses
 * the settings, so they are not checked there.
 */
@ApplicationScoped
public class EksStartupValidator {

    /** A node needs a prefix for its pods, and sixteen /28 prefixes already fill a /24 subnet. */
    static final int MAX_VPC_POD_PREFIXES = 16;

    private final EmulatorConfig config;

    @Inject
    public EksStartupValidator(EmulatorConfig config) {
        this.config = config;
    }

    void onStart(@Observes @Priority(Interceptor.Priority.PLATFORM_BEFORE) StartupEvent ignored) {
        if (config.services().eks().enabled() && !config.services().eks().mock()) {
            EksClusterManager.endpointHostFrom(config.services().eks().endpointHost());
            requireVpcPodPrefixes(config.services().eks());
            requireWorkerNodes(config.services().eks(), config.services().ec2());
        }
    }

    /** A known way to make a joined instance a node, and, for a k3s agent, the pod network it shares with the node. */
    static void requireWorkerNodes(EmulatorConfig.EksServiceConfig eks, EmulatorConfig.Ec2ServiceConfig ec2) {
        String mode = eks.workerNodes();
        if (!EksK3sAgent.SYNTHETIC.equals(mode) && !EksK3sAgent.K3S_AGENT.equals(mode)) {
            throw new IllegalArgumentException("floci.services.eks.worker-nodes must be " + EksK3sAgent.SYNTHETIC
                    + " or " + EksK3sAgent.K3S_AGENT + ", not " + mode);
        }
        if (EksK3sAgent.K3S_AGENT.equals(mode) && eks.vpcPodNetwork()) {
            throw new IllegalArgumentException("floci.services.eks.worker-nodes=" + EksK3sAgent.K3S_AGENT
                    + " needs floci.services.eks.vpc-pod-network off: a k3s agent uses the pod network of k3s, and the VPC "
                    + "pod network is the cluster node's alone");
        }
        if (EksK3sAgent.K3S_AGENT.equals(mode) && !ec2.allowPrivilegedInstances()) {
            throw new IllegalArgumentException("floci.services.eks.worker-nodes=" + EksK3sAgent.K3S_AGENT
                    + " needs floci.services.ec2.allow-privileged-instances on: a kubelet runs in a privileged container");
        }
    }

    static void requireVpcPodPrefixes(EmulatorConfig.EksServiceConfig eks) {
        int prefixes = eks.vpcPodPrefixes();
        if (eks.vpcPodNetwork() && (prefixes < 1 || prefixes > MAX_VPC_POD_PREFIXES)) {
            throw new IllegalArgumentException("floci.services.eks.vpc-pod-prefixes must be between 1 and "
                    + MAX_VPC_POD_PREFIXES + " with floci.services.eks.vpc-pod-network on, not " + prefixes);
        }
    }
}
