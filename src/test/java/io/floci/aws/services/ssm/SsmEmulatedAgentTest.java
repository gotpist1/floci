package io.floci.aws.services.ssm;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ssm.model.InstanceInformation;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** With the agent emulation on, a running EC2 instance with an instance profile is an Online managed instance. */
class SsmEmulatedAgentTest {

    private static final String REGION = "us-west-2";

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();

    private static Instance instance(String id, String state, String profileArn) {
        Instance instance = new Instance();
        instance.setInstanceId(id);
        instance.setState(new InstanceState(state.equals("running") ? 16 : 80, state));
        instance.setIamInstanceProfileArn(profileArn);
        instance.setPrivateIpAddress("10.0.0.7");
        instance.setLaunchTime(Instant.parse("2026-12-16T10:00:00Z"));
        return instance;
    }

    private SsmJsonHandler handler(boolean emulate, List<InstanceInformation> registered, Instance... instances) {
        SsmService ssmService = mock(SsmService.class);
        when(ssmService.accountId()).thenReturn("000000000000");
        SsmCommandService commandService = mock(SsmCommandService.class);
        when(commandService.describeInstanceInformation(REGION)).thenReturn(registered);
        Reservation reservation = new Reservation();
        reservation.getInstances().addAll(List.of(instances));
        Ec2Service ec2Service = mock(Ec2Service.class);
        when(ec2Service.describeInstances(any(), any(), any())).thenReturn(List.of(reservation));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ssm().emulateAgentForEc2Instances()).thenReturn(emulate);
        return new SsmJsonHandler(ssmService, commandService, objectMapper, null, null, null, null, null, null,
                ec2Service, config);
    }

    private JsonNode describe(SsmJsonHandler handler, ObjectNode request) throws Exception {
        Response response = handler.handle("DescribeInstanceInformation", request, REGION, null, null);
        return objectMapper.readTree(objectMapper.writeValueAsString(response.getEntity())).path("InstanceInformationList");
    }

    @Test
    void aRunningInstanceWithAProfileIsOnline() throws Exception {
        SsmJsonHandler handler = handler(true, List.of(),
                instance("i-0123456789abcdef0", "running", "arn:aws:iam::000000000000:instance-profile/p"));

        JsonNode list = describe(handler, objectMapper.createObjectNode());

        assertEquals(1, list.size());
        assertEquals("i-0123456789abcdef0", list.get(0).path("InstanceId").asText());
        assertEquals("Online", list.get(0).path("PingStatus").asText());
        assertEquals("EC2Instance", list.get(0).path("ResourceType").asText());
        assertEquals("10.0.0.7", list.get(0).path("IPAddress").asText());
    }

    @Test
    void anInstanceWithoutAProfileOrNotRunningIsNotListed() throws Exception {
        SsmJsonHandler handler = handler(true, List.of(),
                instance("i-0123456789abcdef1", "running", null),
                instance("i-0123456789abcdef2", "stopped", "arn:aws:iam::000000000000:instance-profile/p"));

        assertEquals(0, describe(handler, objectMapper.createObjectNode()).size());
    }

    @Test
    void nothingIsAddedWhileTheEmulationIsOff() throws Exception {
        SsmJsonHandler handler = handler(false, List.of(),
                instance("i-0123456789abcdef3", "running", "arn:aws:iam::000000000000:instance-profile/p"));

        assertEquals(0, describe(handler, objectMapper.createObjectNode()).size());
    }

    @Test
    void anAgentThatRegisteredItselfIsListedOnce() throws Exception {
        InstanceInformation registered = new InstanceInformation();
        registered.setInstanceId("i-0123456789abcdef4");
        registered.setPingStatus("Online");
        SsmJsonHandler handler = handler(true, List.of(registered),
                instance("i-0123456789abcdef4", "running", "arn:aws:iam::000000000000:instance-profile/p"));

        assertEquals(1, describe(handler, objectMapper.createObjectNode()).size());
    }

    @Test
    void theInstanceIdFilterSelectsTheEmulatedInstance() throws Exception {
        SsmJsonHandler handler = handler(true, List.of(),
                instance("i-0123456789abcdef5", "running", "arn:aws:iam::000000000000:instance-profile/p"),
                instance("i-0123456789abcdef6", "running", "arn:aws:iam::000000000000:instance-profile/p"));
        ObjectNode request = objectMapper.createObjectNode();
        request.putArray("Filters").addObject().put("Key", "InstanceIds").putArray("Values").add("i-0123456789abcdef6");

        JsonNode list = describe(handler, request);

        assertEquals(1, list.size());
        assertEquals("i-0123456789abcdef6", list.get(0).path("InstanceId").asText());
    }
}
