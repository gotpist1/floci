package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * The configuration of a capability, as CreateCapability takes it and DescribeCapability answers it. EKS models the
 * request and the response as two shapes; they differ only in the members EKS fills in ({@code serverUrl},
 * {@code idcManagedApplicationArn}), so one record serves both and a request leaves those null.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CapabilityConfiguration(ArgoCd argoCd, Ack ack) {

    public CapabilityConfiguration(ArgoCd argoCd) {
        this(argoCd, null);
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ArgoCd(
            String namespace,
            AwsIdc awsIdc,
            List<RoleMapping> rbacRoleMappings,
            NetworkAccess networkAccess,
            String serverUrl,
            String endpointPrefix
    ) {

        public ArgoCd(String namespace, AwsIdc awsIdc, List<RoleMapping> rbacRoleMappings,
                      NetworkAccess networkAccess, String serverUrl) {
            this(namespace, awsIdc, rbacRoleMappings, networkAccess, serverUrl, null);
        }
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Ack(Boolean enableCrossNamespace, List<String> disabledServices) {}

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AwsIdc(String idcInstanceArn, String idcRegion, String idcManagedApplicationArn) {}

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RoleMapping(String role, List<Identity> identities) {}

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Identity(String id, String type) {}

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record NetworkAccess(List<String> vpceIds) {}
}
