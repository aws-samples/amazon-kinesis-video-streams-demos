#!/bin/bash

# Exit if any of the command fails
set -e

# Add log line to detail the command that failed
trap 'last_command=$current_command; current_command=$BASH_COMMAND' DEBUG
trap 'echo "\"${last_command}\" command led to exit code $?."' EXIT

# AWS CLI profile: set AWS_PROFILE to choose one, for example AWS_PROFILE=canary-admin ./cert_setup.sh <prefix>.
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


# Create the certificate to which you must attach the policy for IoT that you created above.
aws ${AWS_PROFILE:+--profile "$AWS_PROFILE"} iot create-keys-and-certificate --set-as-active --certificate-pem-outfile $iotCert --public-key-outfile $iotPublicKey --private-key-outfile $iotPrivateKey > certificate
# Attach the policy for IoT (KvsCameraIoTPolicy created above) to this certificate.
aws ${AWS_PROFILE:+--profile "$AWS_PROFILE"} iot attach-policy --policy-name $iotPolicyName --target $(jq --raw-output '.certificateArn' certificate)
# Attach your IoT thing (kvs_example_camera_stream) to the certificate you just created:
aws ${AWS_PROFILE:+--profile "$AWS_PROFILE"} iot attach-thing-principal --thing-name $thingName --principal $(jq --raw-output '.certificateArn' certificate)
# In order to authorize requests through the IoT credentials provider, you need the IoT credentials endpoint which is unique to your AWS account ID. You can use the following command to get the IoT credentials endpoint.
aws ${AWS_PROFILE:+--profile "$AWS_PROFILE"} iot describe-endpoint --endpoint-type iot:CredentialProvider --output text > iot-credential-provider.txt
# In addition to the X.509 cerficiate created above, you must also have a CA certificate to establish trust with the back-end service through TLS. You can get the CA certificate using the following command:
curl 'https://www.amazontrust.com/repository/SFSRootCAG2.pem' --output cacert.pem

#export AWS_IOT_CORE_CREDENTIAL_ENDPOINT=$(cat iot-credential-provider.txt)
#export AWS_IOT_CORE_CERT=${PWD}"/"${iotCert}
#export AWS_IOT_CORE_PRIVATE_KEY=${PWD}"/"${iotPrivateKey}
#export AWS_IOT_CORE_ROLE_ALIAS=${iotRoleAlias}
#export AWS_IOT_CORE_THING_NAME=${thingName}
#export AWS_IOT_CA_CERT=${PWD}"/"cacert.pem""