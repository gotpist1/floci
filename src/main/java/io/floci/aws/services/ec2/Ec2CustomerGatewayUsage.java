package io.floci.aws.services.ec2;

/**
 * Implemented by a service whose resources use a customer gateway, so DeleteCustomerGateway refuses to delete one that
 * is still in use, as AWS does for a gateway a VPN connection uses.
 */
public interface Ec2CustomerGatewayUsage {

    /** Whether a resource of this service still uses the customer gateway {@code customerGatewayId} of the region. */
    boolean usesCustomerGateway(String region, String customerGatewayId);
}
