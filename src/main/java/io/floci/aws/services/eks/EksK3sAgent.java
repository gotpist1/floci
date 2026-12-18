package io.floci.aws.services.eks;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The k3s agent that makes an instance a real worker node ({@code floci.services.eks.worker-nodes=k3s-agent}): the
 * commands that start it in the instance's container and tell whether it runs. Only strings are built here; the manager
 * runs them.
 */
final class EksK3sAgent {

    /** Floci registers a Node object for the instance; no kubelet runs behind it. */
    static final String SYNTHETIC = "synthetic";
    /** A k3s agent runs in the instance's container and registers the node itself. */
    static final String K3S_AGENT = "k3s-agent";

    /**
     * Where the cluster node's {@code /bin} is copied to in the instance: the {@code k3s} binary and the userland the
     * official image keeps beside it (containerd, runc, the CNI plugins, the iptables tools in {@code aux}), which
     * k3s finds through {@code PATH}.
     */
    static final String BINARY_DIR = "/opt/k3s";
    static final String BINARY_PATH = BINARY_DIR + "/k3s";
    static final String AUX_DIR = BINARY_DIR + "/aux";
    /** Written once the whole copy is in place: a copy that ended half way leaves the binary without its userland. */
    static final String COPIED_MARKER = BINARY_DIR + "/.copied";
    /** The directory of the cluster node whose contents are copied. */
    static final String SOURCE_DIR = "/bin/.";
    /** Where the cluster node keeps the token an agent joins with. */
    static final String NODE_TOKEN_PATH = "/var/lib/rancher/k3s/server/node-token";
    static final String LOG_PATH = "/var/log/k3s-agent.log";
    /** The prefix of the Docker networks of the VPCs: the instance is on one already; the cluster node's pod network is not. */
    static final String VPC_NETWORK_PREFIX = "floci-aws-vpc-";

    private EksK3sAgent() {
    }

    /** What an agent is started with. */
    record Join(String serverUrl, String token, String nodeName, String nodeIp, String providerId,
                Map<String, String> labels, List<Map<String, String>> taints) {
    }

    /**
     * Under cgroup v2 a cgroup holding processes cannot hand its controllers to a child, and the kubelet needs them for
     * {@code kubepods}: the instance's own processes (its {@code tail}, sshd, the shell running this) move into a child
     * cgroup first and the controllers are enabled, as k3d's entrypoint does. k3s moves itself out, not the others. A
     * list is taken once per pass, since the file changes as processes move. Only where the container has a cgroup
     * namespace of its own (its {@code /proc/self/cgroup} is {@code 0::/}): in the host's, this would move the host's
     * processes.
     */
    static final String CGROUP_V2_SETUP = String.join("\n",
            "cg=/sys/fs/cgroup",
            // only in the container's own cgroup namespace, where / is the container's cgroup: with the host's, / is the host's root
            "if [ -f $cg/cgroup.controllers ] && [ -w $cg/cgroup.procs ] && [ \"$(cat /proc/self/cgroup)\" = '0::/' ]; then",
            "  mkdir -p $cg/init",
            "  for pass in 1 2 3 4 5; do",
            "    for p in $(cat $cg/cgroup.procs); do echo $p > $cg/init/cgroup.procs 2>/dev/null || :; done",
            "    [ -z \"$(cat $cg/cgroup.procs)\" ] && break",
            "  done",
            "  sed -e 's/ / +/g' -e 's/^/+/' < $cg/cgroup.controllers > $cg/cgroup.subtree_control 2>/dev/null || :",
            "fi");

    /** A POSIX sh command line that starts the agent in the background and returns at once. */
    static String[] startCommand(Join join) {
        // the container's own filesystem is an overlay, which containerd's overlayfs snapshotter cannot sit on
        StringBuilder agent = new StringBuilder("K3S_TOKEN=").append(shellQuote(join.token()))
                .append(" PATH=").append(BINARY_DIR).append(':').append(AUX_DIR).append(":\"$PATH\"")
                .append(" nohup ").append(BINARY_PATH).append(" agent")
                .append(" --server ").append(shellQuote(join.serverUrl()))
                .append(" --node-name ").append(shellQuote(join.nodeName()))
                .append(" --snapshotter native");
        if (notBlank(join.nodeIp())) {
            agent.append(" --node-ip ").append(shellQuote(join.nodeIp()));
        }
        for (Map.Entry<String, String> label : join.labels().entrySet()) {
            agent.append(" --node-label ").append(shellQuote(label.getKey() + "=" + label.getValue()));
        }
        if (notBlank(join.providerId())) {
            agent.append(" ").append(shellQuote("--kubelet-arg=provider-id=" + join.providerId()));
        }
        String taints = taintsArgument(join.taints());
        if (!taints.isEmpty()) {
            agent.append(" ").append(shellQuote("--kubelet-arg=register-with-taints=" + taints));
        }
        agent.append(" > ").append(LOG_PATH).append(" 2>&1 &");
        return new String[]{"sh", "-c", "mkdir -p /etc/rancher/k3s /var/log\n" + CGROUP_V2_SETUP + "\n(" + agent + ")"};
    }

    /** Succeeds when an agent process runs in the container (no {@code pgrep} is needed). */
    static String[] runningCommand() {
        return new String[]{"sh", "-c", "for p in /proc/[0-9]*/cmdline; do "
                + "tr '\\0' ' ' < \"$p\" 2>/dev/null | grep -q '^" + BINARY_PATH + " agent' && exit 0; done; exit 1"};
    }

    /** Succeeds when the whole copy of the node's {@code /bin} is in place. */
    static String[] binaryPresentCommand() {
        return new String[]{"sh", "-c", "test -f " + COPIED_MARKER + " && test -x " + BINARY_PATH};
    }

    static String[] markCopiedCommand() {
        return new String[]{"sh", "-c", "touch " + COPIED_MARKER};
    }

    /**
     * Whether the kubelet accepts {@code key} among its {@code --node-labels}: it refuses the labels of the
     * {@code kubernetes.io} and {@code k8s.io} namespaces except a few it names, and the
     * {@code kubelet.kubernetes.io} and {@code node.kubernetes.io} namespaces.
     */
    static boolean kubeletMayLabel(String key) {
        int slash = key.indexOf('/');
        if (slash < 0) {
            return true;
        }
        String domain = key.substring(0, slash);
        boolean restricted = domain.equals("kubernetes.io") || domain.equals("k8s.io")
                || domain.endsWith(".kubernetes.io") || domain.endsWith(".k8s.io");
        if (!restricted) {
            return true;
        }
        return domain.equals("kubelet.kubernetes.io") || domain.endsWith(".kubelet.kubernetes.io")
                || domain.equals("node.kubernetes.io") || domain.endsWith(".node.kubernetes.io")
                || KUBELET_LABELS.contains(key);
    }

    private static final Set<String> KUBELET_LABELS = Set.of("kubernetes.io/hostname",
            "kubernetes.io/arch", "kubernetes.io/os", "beta.kubernetes.io/arch", "beta.kubernetes.io/os",
            "beta.kubernetes.io/instance-type", "topology.kubernetes.io/zone", "topology.kubernetes.io/region",
            "failure-domain.beta.kubernetes.io/zone", "failure-domain.beta.kubernetes.io/region");

    static String[] prepareCommand() {
        return new String[]{"sh", "-c", "mkdir -p " + BINARY_DIR + " /etc/rancher/k3s /var/log"};
    }

    static String[] logTailCommand() {
        return new String[]{"sh", "-c", "tail -n 20 " + LOG_PATH + " 2>&1"};
    }

    /** The kubelet's {@code register-with-taints} value: {@code key=value:Effect}, comma separated. */
    static String taintsArgument(List<Map<String, String>> taints) {
        return taints.stream().map(taint -> {
            String value = taint.getOrDefault("value", "");
            return taint.get("key") + (value.isEmpty() ? "" : "=" + value) + ":" + taint.get("effect");
        }).collect(Collectors.joining(","));
    }

    /** One word for a POSIX shell: whatever it holds stays one argument. */
    static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
