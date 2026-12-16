package io.floci.aws.services.ec2;

import java.util.Set;

/**
 * Implemented by an EC2 service that models a taggable resource type outside {@link Ec2Service}, so CreateTags
 * fails for an id of that type the region does not hold, as it does for the types EC2 models itself, instead of
 * tagging it as a type Floci does not model.
 */
public interface Ec2TaggableResourceProvider {

    /** The id prefix of the type, without its hyphen: {@code cgw} for {@code cgw-0123456789abcdef0}. */
    String resourceIdPrefix();

    /** Every id prefix the provider serves, when it models more than one type. */
    default Set<String> resourceIdPrefixes() {
        return Set.of(resourceIdPrefix());
    }

    /** Throws the error the type's own Describe call gives when the region holds no such resource. */
    void requireResource(String region, String resourceId);
}
