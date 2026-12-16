package io.floci.aws.services.ec2;

/**
 * Implemented by an EC2 service that models a gateway a route can name in {@code GatewayId}, so CreateRoute and
 * ReplaceRoute refuse a gateway that does not exist or is not attached to the route table's VPC, as they do for the
 * targets {@link Ec2Service} models itself. A gateway id no provider handles is stored as given.
 */
public interface Ec2RouteTargetProvider {

    /** Whether {@code gatewayId} names a gateway of the type this provider models. */
    boolean handlesGateway(String gatewayId);

    /** Throws the error AWS gives when the gateway is missing or belongs to another network than {@code vpcId}. */
    void requireRoutable(String region, String vpcId, String routeTableId, String gatewayId);
}
