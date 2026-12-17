package io.floci.aws.services.eks;

import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.eks.model.Cluster;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EksArgoCdEmulationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** A clock the test moves, so the secret cache and the install deadline need no sleeping. */
    private static final class MovableClock extends Clock {
        private Instant now = Instant.parse("2026-12-01T00:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static final class FakeKubectl implements EksArgoCdEmulation.Kubectl {
        final List<List<String>> commands = new ArrayList<>();
        final MovableClock clock;
        Function<List<String>, ContainerExec.Result> answer = command -> ok("");

        FakeKubectl(MovableClock clock) {
            this.clock = clock;
        }

        @Override
        public ContainerExec.Result run(Cluster cluster, String[] command, int timeoutSeconds) {
            commands.add(List.of(command));
            return answer.apply(List.of(command));
        }
    }

    private static ContainerExec.Result ok(String stdout) {
        return new ContainerExec.Result(0, stdout, "", false);
    }

    private static ContainerExec.Result failed(String stderr) {
        return new ContainerExec.Result(1, "", stderr, false);
    }

    private static Cluster cluster() {
        Cluster cluster = new Cluster();
        cluster.setName("test-cluster");
        cluster.setArn("arn:aws:eks:us-east-1:123456789012:cluster/test-cluster");
        cluster.setContainerId("container-1");
        return cluster;
    }

    private static EksArgoCdEmulation emulation(FakeKubectl kubectl) {
        // The retry interval is not slept: a failing install moves the clock instead, through the fake.
        return new EksArgoCdEmulation(kubectl, kubectl.clock, Duration.ofSeconds(30), Duration.ZERO);
    }

    @Test
    void installAppliesTheNamespaceAndBothCrdsThenWaitsForThemToBeEstablished() throws Exception {
        MovableClock clock = new MovableClock();
        FakeKubectl kubectl = new FakeKubectl(clock);

        emulation(kubectl).install(cluster(), "argocd");

        assertEquals(2, kubectl.commands.size());
        List<String> apply = kubectl.commands.get(0);
        assertEquals("sh", apply.get(0));
        assertTrue(apply.get(2).contains("kubectl apply -f -"));
        assertEquals(List.of("kubectl", "wait", "--for=condition=Established", "--timeout=60s",
                "crd/applications.argoproj.io", "crd/appprojects.argoproj.io"), kubectl.commands.get(1));
    }

    @Test
    void theManifestHoldsTheNamespaceAndPermissiveNamespacedV1alpha1Crds() throws Exception {
        JsonNode items = MAPPER.readTree(EksArgoCdEmulation.manifest("platform-argo")).path("items");

        assertEquals(3, items.size());
        assertEquals("Namespace", items.get(0).path("kind").asString());
        assertEquals("platform-argo", items.get(0).path("metadata").path("name").asString());
        for (int i = 1; i <= 2; i++) {
            JsonNode crd = items.get(i);
            assertEquals("CustomResourceDefinition", crd.path("kind").asString());
            assertEquals("argoproj.io", crd.path("spec").path("group").asString());
            assertEquals("Namespaced", crd.path("spec").path("scope").asString());
            JsonNode version = crd.path("spec").path("versions").get(0);
            assertEquals("v1alpha1", version.path("name").asString());
            assertTrue(version.path("served").asBoolean());
            assertTrue(version.path("storage").asBoolean());
            assertTrue(version.path("schema").path("openAPIV3Schema").path("x-kubernetes-preserve-unknown-fields")
                    .asBoolean());
        }
        assertEquals("applications.argoproj.io", items.get(1).path("metadata").path("name").asString());
        assertEquals("Application", items.get(1).path("spec").path("names").path("kind").asString());
        assertEquals("appprojects.argoproj.io", items.get(2).path("metadata").path("name").asString());
        assertEquals("AppProject", items.get(2).path("spec").path("names").path("kind").asString());
    }

    @Test
    void installRetriesWhileTheApiServerDoesNotAnswer() {
        MovableClock clock = new MovableClock();
        FakeKubectl kubectl = new FakeKubectl(clock);
        int[] applies = {0};
        kubectl.answer = command -> {
            if ("sh".equals(command.get(0)) && ++applies[0] < 3) {
                return failed("connection refused");
            }
            return ok("");
        };

        emulation(kubectl).install(cluster(), "argocd");

        assertEquals(3, applies[0]);
    }

    @Test
    void installGivesUpAfterItsDeadlineNamingTheFailure() {
        MovableClock clock = new MovableClock();
        FakeKubectl kubectl = new FakeKubectl(clock);
        kubectl.answer = command -> {
            clock.advance(Duration.ofSeconds(20));
            return failed("connection refused");
        };

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> emulation(kubectl).install(cluster(), "argocd"));

        assertTrue(e.getMessage().contains("test-cluster"));
        assertTrue(e.getMessage().contains("connection refused"));
    }

    @Test
    void installFailsWhenTheCrdsAreNotEstablishedInTime() {
        MovableClock clock = new MovableClock();
        FakeKubectl kubectl = new FakeKubectl(clock);
        kubectl.answer = command -> {
            if ("wait".equals(command.get(1))) {
                clock.advance(Duration.ofSeconds(31));
                return failed("timed out waiting for the condition");
            }
            return ok("");
        };

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> emulation(kubectl).install(cluster(), "argocd"));

        assertTrue(e.getMessage().contains("not established"));
    }

    @Test
    void aClusterWithoutAContainerHasNoKubernetes() {
        Cluster mock = cluster();
        mock.setContainerId(null);
        MovableClock clock = new MovableClock();

        assertFalse(emulation(new FakeKubectl(clock)).hasKubernetes(mock));
        assertTrue(emulation(new FakeKubectl(clock)).hasKubernetes(cluster()));
    }

    private static final String NAMED = "argocd-webhook-creds-secret";

    @Test
    void theWebhookSecretIsTheNamedOneEksDocumentsAndNothingIsListed() {
        MovableClock clock = new MovableClock();
        FakeKubectl kubectl = new FakeKubectl(clock);
        kubectl.answer = command -> ok(secret(NAMED, "webhook", "webhook.github.secret", "hunter2"));

        Optional<String> secret = emulation(kubectl).webhookSecret(cluster(), "argocd");

        assertEquals(Optional.of("hunter2"), secret);
        assertEquals(List.of(List.of("kubectl", "--request-timeout=5s", "get", "secret", NAMED, "-n", "argocd", "-o",
                "json", "--ignore-not-found")), kubectl.commands);
    }

    @Test
    void aSecretLabelledAsAWebhookSecretIsReadByLabelWhateverItsName() {
        MovableClock clock = new MovableClock();
        FakeKubectl kubectl = new FakeKubectl(clock);
        kubectl.answer = command -> command.contains("-l")
                ? ok(secrets(secret("another-name", "webhook", "webhook.github.secret", "labelled"))) : ok("");

        assertEquals(Optional.of("labelled"), emulation(kubectl).webhookSecret(cluster(), "argocd"));
        assertTrue(kubectl.commands.stream().anyMatch(c -> c.contains("argocd.argoproj.io/secret-type=webhook")));
        assertTrue(kubectl.commands.stream().noneMatch(c -> c.contains("get") && c.contains("secrets")
                && !c.contains("-l")), "no read lists a namespace's secrets");
    }

    @Test
    void argoCdsOwnSecretIsTheLastResort() {
        MovableClock clock = new MovableClock();
        FakeKubectl kubectl = new FakeKubectl(clock);
        kubectl.answer = command -> command.contains("argocd-secret")
                ? ok(secret("argocd-secret", null, "webhook.github.secret", "native")) : ok("");

        assertEquals(Optional.of("native"), emulation(kubectl).webhookSecret(cluster(), "argocd"));
    }

    @Test
    void thereIsNoSecretWhileNoneExistsOrArgoCdsOwnHoldsNoWebhookKey() {
        MovableClock clock = new MovableClock();
        FakeKubectl kubectl = new FakeKubectl(clock);
        kubectl.answer = command -> command.contains("argocd-secret")
                ? ok(secret("argocd-secret", null, "admin.password", "x")) : ok("");

        assertEquals(Optional.empty(), emulation(kubectl).webhookSecret(cluster(), "argocd"));
    }

    @Test
    void aWebhookSecretThatHoldsNoUsableValueFailsClosed() {
        for (String broken : new String[]{
                secret(NAMED, "webhook", "webhook.github.secret", ""),
                secret(NAMED, "webhook", "another.key", "value"),
                "{\"metadata\":{\"name\":\"" + NAMED + "\"},\"data\":{\"webhook.github.secret\":\"***\"}}"}) {
            MovableClock clock = new MovableClock();
            FakeKubectl kubectl = new FakeKubectl(clock);
            kubectl.answer = command -> ok(broken);

            assertThrows(IllegalStateException.class, () -> emulation(kubectl).webhookSecret(cluster(), "argocd"),
                    broken);
        }
    }

    @Test
    void anEmptyValueInArgoCdsOwnSecretFailsClosedToo() {
        MovableClock clock = new MovableClock();
        FakeKubectl kubectl = new FakeKubectl(clock);
        kubectl.answer = command -> command.contains("argocd-secret")
                ? ok(secret("argocd-secret", null, "webhook.github.secret", "")) : ok("");

        assertThrows(IllegalStateException.class, () -> emulation(kubectl).webhookSecret(cluster(), "argocd"));
    }

    @Test
    void theSecretIsReadAgainOnceItsShortCacheHasExpiredOrWasForgotten() {
        MovableClock clock = new MovableClock();
        FakeKubectl kubectl = new FakeKubectl(clock);
        EksArgoCdEmulation emulation = emulation(kubectl);
        kubectl.answer = command -> ok("");
        assertEquals(Optional.empty(), emulation.webhookSecret(cluster(), "argocd"));
        int reads = kubectl.commands.size();

        kubectl.answer = command -> ok(secret(NAMED, "webhook", "webhook.github.secret", "synced"));
        clock.advance(Duration.ofSeconds(1));
        assertEquals(Optional.empty(), emulation.webhookSecret(cluster(), "argocd"));
        assertEquals(reads, kubectl.commands.size());

        emulation.forget(cluster(), "argocd");
        assertEquals(Optional.of("synced"), emulation.webhookSecret(cluster(), "argocd"));

        clock.advance(Duration.ofSeconds(5));
        kubectl.answer = command -> ok(secret(NAMED, "webhook", "webhook.github.secret", "rotated"));
        assertEquals(Optional.of("rotated"), emulation.webhookSecret(cluster(), "argocd"));
    }

    @Test
    void aFailedReadIsNotTakenForAMissingSecret() {
        MovableClock clock = new MovableClock();
        FakeKubectl kubectl = new FakeKubectl(clock);
        kubectl.answer = command -> failed("the server is currently unable to handle the request");

        assertThrows(IllegalStateException.class, () -> emulation(kubectl).webhookSecret(cluster(), "argocd"));
    }

    private static String secrets(String... items) {
        return "{\"items\":[" + String.join(",", items) + "]}";
    }

    private static String secret(String name, String webhookLabel, String key, String value) {
        String labels = webhookLabel == null ? "" : ",\"labels\":{\"argocd.argoproj.io/secret-type\":\""
                + webhookLabel + "\"}";
        String encoded = Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
        return "{\"metadata\":{\"name\":\"" + name + "\"" + labels + "},\"data\":{\"" + key + "\":\"" + encoded
                + "\"}}";
    }
}
