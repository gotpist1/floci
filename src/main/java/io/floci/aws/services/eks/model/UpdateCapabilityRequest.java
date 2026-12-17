package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record UpdateCapabilityRequest(
        String roleArn,
        Configuration configuration,
        String clientRequestToken,
        String deletePropagationPolicy
) {

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Configuration(ArgoCd argoCd, CapabilityConfiguration.Ack ack) {

        public Configuration(ArgoCd argoCd) {
            this(argoCd, null);
        }
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ArgoCd(RoleMappings rbacRoleMappings, CapabilityConfiguration.NetworkAccess networkAccess) {}

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RoleMappings(List<CapabilityConfiguration.RoleMapping> addOrUpdateRoleMappings,
                               List<CapabilityConfiguration.RoleMapping> removeRoleMappings) {}
}
