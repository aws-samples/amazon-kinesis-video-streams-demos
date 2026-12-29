#!/bin/bash

# Exit if any of the command fails
set -e

# Add log line to detail the command that failed
trap 'last_command=$current_command; current_command=$BASH_COMMAND' DEBUG
trap 'echo "\"${last_command}\" command led to exit code $?."' EXIT
# You need to setup your aws cli first, because this script is based on aws cli.
# You can use this script to setup environment variables in the shell which samples run on.
# https://docs.aws.amazon.com/kinesisvideostreams/latest/dg/how-iot.html

# AWS CLI profile: set AWS_PROFILE to choose one, for example AWS_PROFILE=canary-admin ./generate-iot-credentials.sh <prefix>.
# Unset uses the CLI's default credential chain. A set value is passed as --profile, so the CLI then ignores
# credentials exported in AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY.

prefix=$1
thingName="sink_${prefix}_thing"
thingTypeName="sink_${prefix}_thing_type"
iotPolicyName="sink_${prefix}_policy"
kvsPolicyName="sink_${prefix}_policy"
iotRoleName="sink_${prefix}_role"
iotRoleAlias="sink_${prefix}_role_alias"
iotCert="sink_${prefix}_certificate.pem"
iotPublicKey="sink_${prefix}_public.key"
iotPrivateKey="sink_${prefix}_private.key"

# Step 1: Create an IoT Thing Type and an IoT Thing
# The following example command creates a thing type $thingTypeName
aws ${AWS_PROFILE:+--profile "$AWS_PROFILE"} iot create-thing-type --thing-type-name $thingTypeName > iot-thing-type.json
# And this example command creates the $thingName thing of the $thingTypeName thing type:
aws ${AWS_PROFILE:+--profile "$AWS_PROFILE"} iot create-thing --thing-name $thingName --thing-type-name $thingTypeName > iot-thing.json

# Step 2: Create an IAM Role to be Assumed by IoT
# You can use the following trust policy JSON for the iam-policy-document.json:
cat > iam-policy-document.json <<EOF
{
   "Version":"2012-10-17",
   "Statement":[
      {
     "Effect":"Allow",
     "Principal":{
        "Service":"credentials.iot.amazonaws.com"
    },
     "Action":"sts:AssumeRole"
 }
   ]
}
EOF

# Create an IAM role.
aws ${AWS_PROFILE:+--profile "$AWS_PROFILE"} iam create-role --role-name $iotRoleName --assume-role-policy-document 'file://iam-policy-document.json' > iam-role.json

# You can use the following IAM policy JSON for the iam-permission-document.json:
cat > iam-permission-document.json <<EOF
{
    "Version": "2012-10-17",
    "Statement": [
        {
            "Effect": "Allow",
            "Action": [
                "iot:Receive",
                "iot:Subscribe",
                "iot:Connect",
                "iot:Publish"
            ],
            "Resource": "*"
        },
        {
            "Effect": "Allow",
            "Action": [
                "kinesisvideo:DescribeStream",
                "kinesisvideo:PutMedia",
                "kinesisvideo:GetDataEndpoint",
                "kinesisvideo:CreateStream"
            ],
            "Resource": [
                "arn:aws:kinesisvideo:*:*:stream/*/*"
            ]
        }
    ]
}
EOF

# Next, you must attach a permissions policy to the IAM role you created above.
aws ${AWS_PROFILE:+--profile "$AWS_PROFILE"} iam put-role-policy --role-name $iotRoleName --policy-name $kvsPolicyName --policy-document 'file://iam-permission-document.json'
# Next, create a Role Alias for your IAM Role
aws ${AWS_PROFILE:+--profile "$AWS_PROFILE"} iot create-role-alias --role-alias $iotRoleAlias --role-arn $(jq --raw-output '.Role.Arn' iam-role.json) --credential-duration-seconds 3600 > iot-role-alias.json

# You can use the following command to create the iot-policy-document.json document JSON:
cat > iot-policy-document.json << EOF
{
   "Version":"2012-10-17",
   "Statement":[
      {
     "Effect":"Allow",
     "Action":[
        "iot:Connect",
        "iot:Publish",
        "iot:Subscribe",
        "iot:Receive",
        "iot:Allow"
     ],
     "Resource":"*"
 },
      {
     "Effect":"Allow",
     "Action":[
        "iot:AssumeRoleWithCertificate"
     ],
     "Resource":"$(jq --raw-output '.roleAliasArn' iot-role-alias.json)"
 }
   ]
}
EOF

# Now you can create the policy that will enable IoT to assume role with the certificate (once it is attached) using the role alias.
aws ${AWS_PROFILE:+--profile "$AWS_PROFILE"} iot create-policy --policy-name $iotPolicyName --policy-document 'file://iot-policy-document.json'