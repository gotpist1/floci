package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record CreateCapabilityRequest(
        String capabilityName,
        String clientRequestToken,
        String type,
        String roleArn,
        CapabilityConfiguration configuration,
        Map<String, String> tags,
        String deletePropagationPolicy
) {}
