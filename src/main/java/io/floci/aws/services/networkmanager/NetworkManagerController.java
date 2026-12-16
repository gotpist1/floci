package io.floci.aws.services.networkmanager;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.networkmanager.model.NetworkManagerAttachment;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Network Manager's VPC attachment operations. Its tag operations are served by the shared {@code /tags/{arn}}
 * controller through {@link NetworkManagerService}.
 */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class NetworkManagerController {
    private static final int DEFAULT_MAX_RESULTS = 500;

    private final NetworkManagerService service;
    private final RegionResolver regionResolver;

    @Inject
    public NetworkManagerController(NetworkManagerService service, RegionResolver regionResolver) {
        this.service = service;
        this.regionResolver = regionResolver;
    }

    @POST
    @Path("/vpc-attachments")
    public Response createVpcAttachment(@Context HttpHeaders headers, Map<String, Object> body) {
        Map<String, Object> request = body == null ? Map.of() : body;
        NetworkManagerAttachment attachment = service.createVpcAttachment(string(request, "CoreNetworkId"),
                string(request, "VpcArn"), stringList(request.get("SubnetArns")), options(request.get("Options")),
                tags(request.get("Tags")), string(request, "ClientToken"), regionResolver.resolveRegion(headers));
        return Response.ok(Map.of("VpcAttachment", vpcAttachment(attachment))).build();
    }

    @GET
    @Path("/vpc-attachments/{attachmentId}")
    public Response getVpcAttachment(@PathParam("attachmentId") String attachmentId) {
        return Response.ok(Map.of("VpcAttachment", vpcAttachment(service.getVpcAttachment(attachmentId)))).build();
    }

    @PATCH
    @Path("/vpc-attachments/{attachmentId}")
    public Response updateVpcAttachment(@PathParam("attachmentId") String attachmentId, Map<String, Object> body) {
        Map<String, Object> request = body == null ? Map.of() : body;
        NetworkManagerAttachment attachment = service.updateVpcAttachment(attachmentId,
                stringList(request.get("AddSubnetArns")), stringList(request.get("RemoveSubnetArns")),
                options(request.get("Options")));
        return Response.ok(Map.of("VpcAttachment", vpcAttachment(attachment))).build();
    }

    @DELETE
    @Path("/attachments/{attachmentId}")
    public Response deleteAttachment(@PathParam("attachmentId") String attachmentId) {
        return Response.ok(Map.of("Attachment", attachment(service.deleteAttachment(attachmentId)))).build();
    }

    @GET
    @Path("/attachments")
    public Response listAttachments(@QueryParam("coreNetworkId") String coreNetworkId,
                                    @QueryParam("attachmentType") String attachmentType,
                                    @QueryParam("edgeLocation") String edgeLocation,
                                    @QueryParam("state") String state,
                                    @QueryParam("maxResults") Integer maxResults,
                                    @QueryParam("nextToken") String nextToken) {
        int max = maxResults == null ? DEFAULT_MAX_RESULTS : maxResults;
        if (max < 1 || max > DEFAULT_MAX_RESULTS) {
            throw NetworkManagerService.validation("MaxResults must be between 1 and 500.");
        }
        int start = NetworkManagerService.decodeToken(nextToken);
        List<NetworkManagerAttachment> all = service.listAttachments(coreNetworkId, attachmentType, edgeLocation,
                state);
        int from = Math.min(start, all.size());
        int end = Math.min(from + max, all.size());
        List<Map<String, Object>> items = new ArrayList<>();
        all.subList(from, end).forEach(a -> items.add(attachment(a)));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("Attachments", items);
        if (end < all.size()) {
            out.put("NextToken", NetworkManagerService.encodeToken(end));
        }
        return Response.ok(out).build();
    }

    /** Routing policy labels are not modelled: no attachment carries one, as one made without a label has none. */
    @GET
    @Path("/routing-policy-label/core-network/{coreNetworkId}")
    public Response listAttachmentRoutingPolicyAssociations(@PathParam("coreNetworkId") String coreNetworkId) {
        return Response.ok(Map.of("AttachmentRoutingPolicyAssociations", List.of())).build();
    }

    private Map<String, Object> vpcAttachment(NetworkManagerAttachment a) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("Attachment", attachment(a));
        out.put("SubnetArns", a.getSubnetArns());
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("Ipv6Support", a.isIpv6Support());
        options.put("ApplianceModeSupport", a.isApplianceModeSupport());
        options.put("DnsSupport", a.isDnsSupport());
        options.put("SecurityGroupReferencingSupport", a.isSecurityGroupReferencingSupport());
        out.put("Options", options);
        return out;
    }

    private Map<String, Object> attachment(NetworkManagerAttachment a) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("CoreNetworkId", a.getCoreNetworkId());
        out.put("CoreNetworkArn", a.getCoreNetworkArn());
        out.put("AttachmentId", a.getAttachmentId());
        out.put("OwnerAccountId", a.getOwnerAccountId());
        out.put("AttachmentType", NetworkManagerService.type(a));
        out.put("State", a.getState());
        out.put("EdgeLocation", a.getEdgeLocation());
        out.put("ResourceArn", a.getResourceArn());
        if (a.getSegmentName() != null) {
            out.put("SegmentName", a.getSegmentName());
        }
        List<Map<String, String>> tagList = new ArrayList<>();
        a.getTags().forEach((k, v) -> tagList.add(Map.of("Key", k, "Value", v == null ? "" : v)));
        out.put("Tags", tagList);
        out.put("CreatedAt", epochSeconds(a.getCreatedAtMillis()));
        out.put("UpdatedAt", epochSeconds(a.getUpdatedAtMillis()));
        return out;
    }

    private static BigDecimal epochSeconds(long millis) {
        return BigDecimal.valueOf(millis, 3);
    }

    private static String string(Map<String, Object> request, String key) {
        Object value = request == null ? null : request.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof List<?> list)) {
            return null;
        }
        return list.stream().map(String::valueOf).toList();
    }

    private static Map<String, Boolean> options(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        Map<String, Boolean> out = new LinkedHashMap<>();
        map.forEach((k, v) -> {
            if (v instanceof Boolean b) {
                out.put(String.valueOf(k), b);
            } else if (v != null) {
                throw new AwsException("ValidationException", "Options must hold booleans.", 400);
            }
        });
        return out;
    }

    private static Map<String, String> tags(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> list)) {
            throw NetworkManagerService.validation("Tags must be a list.");
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Object entry : list) {
            if (entry instanceof Map<?, ?> tag && tag.get("Key") != null) {
                Object v = tag.get("Value");
                out.put(String.valueOf(tag.get("Key")), v == null ? "" : String.valueOf(v));
            } else {
                throw NetworkManagerService.validation("Each tag needs a Key.");
            }
        }
        return out;
    }
}
