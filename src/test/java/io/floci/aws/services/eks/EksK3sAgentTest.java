package io.floci.aws.services.eks;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The commands that start a k3s agent in an instance, and tell whether it runs. */
class EksK3sAgentTest {

    private static EksK3sAgent.Join join(Map<String, String> labels, List<Map<String, String>> taints) {
        return new EksK3sAgent.Join("https://172.18.0.5:6443", "K10abc::server:def", "ip-10-0-1-5.ec2.internal",
                "10.0.1.5", "aws:///us-west-2a/i-0123456789abcdef0", labels, taints);
    }

    private static String script(EksK3sAgent.Join join) {
        String[] command = EksK3sAgent.startCommand(join);
        assertEquals("sh", command[0]);
        assertEquals("-c", command[1]);
        return command[2];
    }

    @Test
    void theAgentJoinsTheNodeWithItsTokenNameAddressesLabelsAndTaints() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("node-type", "stateful");
        labels.put("topology.kubernetes.io/zone", "us-west-2a");
        String script = script(join(labels, List.of(Map.of("key", "dedicated", "value", "stateful", "effect", "NoSchedule"))));

        assertTrue(script.contains("K3S_TOKEN='K10abc::server:def' PATH=/opt/k3s:/opt/k3s/aux:\"$PATH\" nohup /opt/k3s/k3s agent"), script);
        assertTrue(script.contains("--snapshotter native"), script);
        assertTrue(script.contains("--server 'https://172.18.0.5:6443'"), script);
        assertTrue(script.contains("--node-name 'ip-10-0-1-5.ec2.internal'"), script);
        assertTrue(script.contains("--node-ip '10.0.1.5'"), script);
        assertTrue(script.contains("--node-label 'node-type=stateful'"), script);
        assertTrue(script.contains("--node-label 'topology.kubernetes.io/zone=us-west-2a'"), script);
        assertTrue(script.contains("'--kubelet-arg=provider-id=aws:///us-west-2a/i-0123456789abcdef0'"), script);
        assertTrue(script.contains("'--kubelet-arg=register-with-taints=dedicated=stateful:NoSchedule'"), script);
        assertTrue(script.contains("> /var/log/k3s-agent.log 2>&1 &"), script);
        assertTrue(script.startsWith("mkdir -p /etc/rancher/k3s /var/log\n"), script);
        // the cgroup v2 setup comes before the agent starts
        assertTrue(script.indexOf("cgroup.subtree_control") < script.indexOf("nohup"), script);
        assertTrue(script.contains("mkdir -p $cg/init"), script);
        // and only in a cgroup namespace of the container's own: with the host's, / is the host's root cgroup
        assertTrue(script.contains("[ \"$(cat /proc/self/cgroup)\" = '0::/' ]"), script);
    }

    @Test
    void aTokenOnlyReachesTheAgentThroughItsEnvironment() {
        String script = script(join(Map.of(), List.of()));

        assertFalse(script.contains("--token"), script);
        assertTrue(script.contains("K3S_TOKEN="), script);
    }

    @Test
    void anAgentWithNoTaintsLabelsOrNodeAddressGetsNoSuchFlags() {
        EksK3sAgent.Join bare = new EksK3sAgent.Join("https://10.0.0.2:6443", "t", "node", null, null, Map.of(), List.of());
        String script = script(bare);

        assertFalse(script.contains("--node-ip"), script);
        assertFalse(script.contains("--node-label"), script);
        assertFalse(script.contains("register-with-taints"), script);
        assertFalse(script.contains("provider-id"), script);
    }

    @Test
    void severalTaintsAreOneCommaSeparatedArgumentWithoutAValueWhenThereIsNone() {
        assertEquals("dedicated=stateful:NoSchedule,gpu:NoExecute", EksK3sAgent.taintsArgument(List.of(
                Map.of("key", "dedicated", "value", "stateful", "effect", "NoSchedule"),
                Map.of("key", "gpu", "value", "", "effect", "NoExecute"))));
        assertEquals("", EksK3sAgent.taintsArgument(List.of()));
    }

    @Test
    void whatUserDataNamesStaysOneArgumentWhateverItHolds() {
        String script = script(join(Map.of("owner", "it's a; rm -rf /"), List.of()));

        assertTrue(script.contains("--node-label 'owner=it'\\''s a; rm -rf /'"), script);
        assertEquals("'a'\\''b'", EksK3sAgent.shellQuote("a'b"));
    }

    @Test
    void theKubeletIsOnlyGivenTheLabelsItAccepts() {
        assertTrue(EksK3sAgent.kubeletMayLabel("node-type"));
        assertTrue(EksK3sAgent.kubeletMayLabel("example.com/team"));
        assertTrue(EksK3sAgent.kubeletMayLabel("node.kubernetes.io/instance-type"));
        assertTrue(EksK3sAgent.kubeletMayLabel("topology.kubernetes.io/zone"));
        assertTrue(EksK3sAgent.kubeletMayLabel("kubernetes.io/hostname"));
        assertTrue(EksK3sAgent.kubeletMayLabel("node.kubernetes.io/exclude-from-external-load-balancers"));
        assertTrue(EksK3sAgent.kubeletMayLabel("kubelet.kubernetes.io/foo"));
        assertFalse(EksK3sAgent.kubeletMayLabel("node-role.kubernetes.io/worker"));
        assertFalse(EksK3sAgent.kubeletMayLabel("kubernetes.io/custom"));
        assertFalse(EksK3sAgent.kubeletMayLabel("foo.k8s.io/bar"));
    }

    @Test
    void theChecksAndPreparationAreSingleShellCommands() {
        assertEquals("test -f /opt/k3s/.copied && test -x /opt/k3s/k3s", EksK3sAgent.binaryPresentCommand()[2]);
        assertEquals("touch /opt/k3s/.copied", EksK3sAgent.markCopiedCommand()[2]);
        assertTrue(EksK3sAgent.runningCommand()[2].contains("'^/opt/k3s/k3s agent'"));
        assertTrue(EksK3sAgent.prepareCommand()[2].startsWith("mkdir -p /opt/k3s"));
        assertEquals("tail -n 20 /var/log/k3s-agent.log 2>&1", EksK3sAgent.logTailCommand()[2]);
    }
}
