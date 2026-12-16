# AWS Network Manager (Cloud WAN VPC attachments)

- **Protocol:** REST JSON
- **Endpoint:** `http://localhost:4566/`
- **Credential scope:** `networkmanager`

Floci implements the part of the Network Manager API that attaches a VPC to a Cloud WAN core network, so Terraform's `aws_networkmanager_vpc_attachment` and the routes that target it can be tested locally. Attachments are stored per account and use the configured Floci storage mode.

## Core networks are not modeled

A core network lives in the account that owns it and is visible to other accounts only through AWS RAM. Floci therefore does not require a core network to exist: any `CoreNetworkId` shaped `core-network-<8-17 hex digits>` is accepted. The attachment's `CoreNetworkArn` is `arn:<partition>:networkmanager::<account>:core-network/<CoreNetworkId>`. When a RAM share visible to the caller lists a Network Manager core network ARN with that id, that ARN is used as given; otherwise the caller's account is used.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateVpcAttachment` | Attaches a VPC to a core network (`POST /vpc-attachments`) |
| `GetVpcAttachment` | Gets a VPC attachment (`GET /vpc-attachments/{attachmentId}`) |
| `UpdateVpcAttachment` | Adds or removes subnets and changes options (`PATCH /vpc-attachments/{attachmentId}`) |
| `DeleteAttachment` | Deletes an attachment (`DELETE /attachments/{attachmentId}`) |
| `ListAttachments` | Lists attachments, filtered and paged (`GET /attachments`) |
| `ListAttachmentRoutingPolicyAssociations` | Lists no associations: no attachment carries a routing policy label (`GET /routing-policy-label/core-network/{coreNetworkId}`) |
| `TagResource` | Tags an attachment (`POST /tags/{resourceArn}`) |
| `UntagResource` | Removes tags from an attachment (`DELETE /tags/{resourceArn}`) |
| `ListTagsForResource` | Lists the tags of an attachment (`GET /tags/{resourceArn}`) |
<!-- floci:actions:end -->

## Behavior

- `CreateVpcAttachment` checks that `VpcArn` names a VPC of the calling account that exists in Floci's EC2 and that every `SubnetArns` entry is a subnet of that VPC. The attachment is `AVAILABLE` at once; `PENDING` states are not simulated. `EdgeLocation` is the VPC's Region.
- `SegmentName` is the value of the attachment's `segment` tag when present, as an attachment policy rule matching that tag would assign it. No policy is evaluated, so `AttachmentPolicyRuleNumber` is not returned.
- A repeated `ClientToken` returns the existing attachment. Attaching a VPC to a core network it is already attached to is a `ConflictException`.
- `DeleteAttachment` returns the attachment as `DELETING` and removes it; a later `GetVpcAttachment` is a `ResourceNotFoundException`.
- `ListAttachments` filters on `coreNetworkId`, `attachmentType`, `edgeLocation` and `state` and pages with `maxResults` (1 to 500) and `nextToken`.
- Tags are a list of `Key` and `Value` pairs, up to 50 per attachment, and can be changed with `TagResource` and `UntagResource` on `arn:<partition>:networkmanager::<account>:attachment/<id>`.

## EC2 routes

`CreateRoute` and `ReplaceRoute` accept `CoreNetworkArn` as the route's one target, and `DescribeRouteTables` returns it as `coreNetworkArn` with state `active`. Floci checks that the value is a Network Manager core network ARN but not that the core network exists.

## Example

```bash
aws networkmanager create-vpc-attachment \
  --core-network-id core-network-0123456789abcdef0 \
  --vpc-arn arn:aws:ec2:us-east-1:000000000000:vpc/vpc-0123456789abcdef0 \
  --subnet-arns arn:aws:ec2:us-east-1:000000000000:subnet/subnet-0123456789abcdef0 \
  --tags Key=segment,Value=prod \
  --region us-west-2 --endpoint-url http://localhost:4566
```
