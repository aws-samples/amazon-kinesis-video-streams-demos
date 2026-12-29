#!/bin/bash

# AWS CLI profile: set AWS_PROFILE to choose one, for example AWS_PROFILE=canary-admin ./cert_setup.sh <prefix>.
# Unset uses the CLI's default credential chain. A set value is passed as --profile, so the CLI then ignores
# credentials exported in AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY.

prefix=$1
thingName="p${prefix}_thing"
thingTypeName="p${prefix}_thing_type"
iotPolicyName="p${prefix}_policy"
kvsPolicyName="p${prefix}_policy"
iotRoleName="p${prefix}_role"
iotRoleAlias="p${prefix}_role_alias"
iotCert="p${prefix}_certificate.pem"
iotPublicKey="p${prefix}_public.key"
iotPrivateKey="p${prefix}_private.key"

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
