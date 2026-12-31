# WebRTC Canary

## Build

### Download
To download, run the following command:

`git clone https://github.com/aws-samples/amazon-kinesis-video-streams-demos.git`

You will also need to install `pkg-config` and `CMake` and a build environment

### Sample media
The H.264 frames, Opus frames and the viewer's microphone WAV that the canary streams are not
part of this repository. They are stored in an S3 bucket you control and fetched once per
machine by `scripts/fetch-asset-set.sh`, which skips the download when the files are already
present and complete:

```sh
export CANARY_ASSET_BUCKET=<your-bucket>
export CANARY_ASSET_PREFIX=<key-prefix>          # e.g. webrtc-canary/frame-sets/v1
export CANARY_ASSET_REGION=<bucket-region>       # optional
scripts/fetch-asset-set.sh h264SampleFrames assets   # 4676 x assets/h264SampleFrames/frame-NNNN.h264
scripts/fetch-asset-set.sh opusSampleFrames assets   # 7798 x assets/opusSampleFrames/sample-NNNN.opus
scripts/fetch-asset-set.sh audio-source.wav assets   # viewer fake-mic source (audio-sending viewers only)
```

Expected S3 layout under the prefix: `<set-name>.tar.gz` whose single top-level entry is the
`<set-name>/` directory (also used for bitrate variants such as `h264SampleFrames-500kbps`), and
`audio-source.wav` as a plain object. The Jenkins pipelines pass the bucket, prefix and region as
the `CANARY_ASSET_BUCKET` / `CANARY_ASSET_PREFIX` / `CANARY_ASSET_REGION` job parameters. CMake
refuses to configure while `assets/h264SampleFrames` or `assets/opusSampleFrames` is missing.

### Configure
Create a build directory in the newly checked out repository, and execute CMake from it.

`mkdir -p amazon-kinesis-video-streams-demos/canary/webrtc-c/build; cd amazon-kinesis-video-streams-demos/canary/webrtc-c/build; cmake .. `

### Build
To build the library and the provided samples, run make in the build directory you executed CMake.

`make`

### Run

```sh
./kvsWebrtcCanaryWebrtc [path/to/your/config.json]
```

JSON config example:

```json
{
  "AWS_KVS_LOG_LEVEL": 2,
  "CANARY_USE_TURN": true,
  "CANARY_TRICKLE_ICE": true,
  "CANARY_CLIENT_ID": "LoadTesting",
  "CANARY_IS_MASTER": false,
  "CANARY_CHANNEL_NAME": "ScaryTestChannel",
  "CANARY_LOG_GROUP_NAME": "canary"
}
```

## Using IoT credential provider

To use IoT credential provider to run canaries, navigate to the [scripts directory] (https://github.com/aws-samples/amazon-kinesis-video-streams-demos/tree/master/canary/webrtc-c/scripts). Run the following scripts:
1. To generate new IoT thing and credentials: `./generate-iot-credential.sh <thing-name-prefix>`
2. Set up certs by running: `./cert_setup.sh <thing-name-prefix>`
3. Set up IoT credential provider related environment variables by modifying `init.sh` for master and `v_init.sh` for viewer to first use IoT credential provider (set `CANARY_USE_IOT_PROVIDER` to `TRUE`) and run: `./init.sh <thing-name-prefix>` and `./v_init.sh <thing-name-prefix>` respectively.
4. Run the executable in the build directory by following the build and run instructions above.

Both scripts use the AWS CLI's normal credentials. To use a named profile, set `AWS_PROFILE`, for example `AWS_PROFILE=canary-admin ./cert_setup.sh <thing-name-prefix>`.

## Cloudwatch Metrics

The default Cloudwatch namespace is **KinesisVideoSDKCanary**. Each metric listed below will be emitted twice, 
one with a label dimension and the other with label and channel dimensions. By omitting the channel dimension, 
metrics that come from different channel names by with the same label will be aggregated. This can be really 
useful for a scenario where we want to logically group metrics from different runs, e.g. we have a periodic 
start/stop scenario and we want to run this scenario with different sets of devices. While it's useful to 
aggregate these metrics, it's also equally important to keep metrics with the channel dimension to keep
the granular access to these metrics.

### Webrtc

| Category           | Metric                         | Unit              | Dimensions | Frequency (seconds) | Description                                                                                                                                                                     |
|--------------------|--------------------------------|-------------------|------------|---------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Shutdown           | ExitStatus                     | Count             | Code       | -                   | Every time the Canary runs, it'll post exactly once. If successful, the code will be 0x00000000.                                                                                |
| Initialization     | SignalingInitDelay             | Milliseconds      | -          | -                   | Measure the time it takes for Signaling from creation to connected.                                                                                                             |
| Initialization     | ICEHolePunchingDelay           | Milliseconds      | -          | -                   | Measure the time it takes for ICE agent to successfully connect to the other peer.                                                                                              |
| End to End         | EndToEndFrameLatency           | Milliseconds      | -          | 30                  | The delay from sending the frame to when the frame is received on the other end                                                                                                 |
| End to End         | FrameSizeMatch                 | None              | -          | 30                  | The decoded canary data (header + frame data) at the receiver end is compared with the received size as part of header). If equal, 1.0 is pushed as a metric, else 0.0 is pushed |
| Outbound RTP Stats | FramesPerSecond                | Count_Second      | -          | 60                  | Measures the rate at which frames are sent out from the master. This is calculated using outboundRtpStats                                                                       |
| Outbound RTP Stats | PercentageFrameDiscarded       | Percent           | -          | 60                  | This expresses the percentage of frames that dropped on the sending path within a given time interval. This is calculated using outboundRtpStats                                |
| Outbound RTP Stats | PercentageFramesRetransmitted  | Percent           | -          | 60                  | This expresses the percentage of frames that are retransmitted on the sending path within a given time interval.  This is calculated using outboundRtpStats                     |
| Outbound RTP Stats | NackPerSecond                  | Count_Second      | -          | 60                  | Rate at which Nacks are received by master. This is calculated using outboundRtpStats                                                                                           |
| Inbound RTP Stats  | IncomingBitRate                | Kilobits_Second   | -          | 60                  | Measures the rate at which frame bits are received by master. This is calculated using inboundRtpStats                                                                          |
| Inbound RTP Stats  | IncomingPacketsPerSecond       | Count_Second      | -          | 60                  | Measures the rate at which packets are received by the master. This is calculated using inboundRtpStats                                                                         |
| Inbound RTP Stats  | IncomingFramesDroppedPerSecond | Count_Second      | -          | 60                  | Rate at which the incoming frames are dropped. This is calculated using inboundRtpStats                                                                                         |

### Signaling

| Category   | Metric                    | Unit          | Dimensions | Frequency (seconds) | Description                                                                                      |
|------------|---------------------------|---------------|------------|---------------------|--------------------------------------------------------------------------------------------------|
| Shutdown   | ExitStatus                | Count         | Code       | -                   | Every time the Canary runs, it'll post exactly once. If successful, the code will be 0x00000000. |
| End to End | SignalingRoundtripLatency | Milliseconds  | -          | 15                  | Measure the roundtrip latency from sending an offer to receive an answer                         |

### Profiling

| Category  | Metric                         | Unit          | Dimensions | Frequency (seconds) | Description                                                                                                                                                                    |
|-----------|--------------------------------|---------------|------------|---------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Shutdown  | ExitStatus                     | Count         | Code       | -                   | Every time the Canary runs, it'll post exactly once. If successful, the code will be 0x00000000.                                                                               |
| Signaling | CreateCallTime                 | Milliseconds  | -          | -                   | Measures time taken to create channel                                                                                                                                          |
| Signaling | GetEndpointCallTime            | Milliseconds  | -          | -                   | Measures time taken to get data endpoint                                                                                                                                       |
| Signaling | GetTokenTime                   | Milliseconds  | -          | -                   | Measures time taken to get credentials (AKID or IoT)                                                                                                                           |
| Signaling | DescribeCallTime               | Milliseconds  | -          | -                   | Measures time taken to describe the channel                                                                                                                                    |
| Signaling | GetIceConfigCallTime           | Milliseconds  | -          | -                   | Measures time taken to retrieve ICE server config                                                                                                                              |
| Signaling | ConnectCallTime                | Milliseconds  | -          | -                   | Measures time taken to connect to the signaling channel                                                                                                                        |
| Signaling | CreateClientTotalTime          | Milliseconds  | -          | -                   | Measures time taken to retrieve AWS credentials to get started with making signaling calls                                                                                     |
| Signaling | FetchClientTotalTime           | Milliseconds  | -          | -                   | Measures time taken to describe, create channel (if applicable) followed by a describe to get the details, get endpoint and get ICE config                                     |
| Signaling | ConnectClientTotalTime         | Milliseconds  | -          | -                   | Measures time taken to connect to the signaling as master/viewer                                                                                                               |
| Signaling | OfferToAnswerTime              | Milliseconds  | -          | -                   | Measures time taken to send out an answer once the offer is received.                                                                                                          |
| ICE       | LocalCandidateGatheringTime    | Milliseconds  | -          | -                   | Measures time taken to gather candidate from local interfaces                                                                                                                  |
| ICE       | HostCandidateSetUpTime         | Milliseconds  | -          | -                   | Measures time taken to create socket connections for local candidates and also creates candidate pairs with the available remote candidates                                    |
| ICE       | SrflxCandidateSetUpTime        | Milliseconds  | -          | -                   | Measures time taken to create socket connections for srflx candidates. Candidate pair formation is done periodically in a timer callback as and when relay address is obtained |
| ICE       | RelayCandidateSetUpTime        | Milliseconds  | -          | -                   | Measures time taken to create socket connections for relay candidates. Candidate pair formation is done periodically in a timer callback as and when relay address is obtained |
| ICE       | IceServerResolutionTime        | Milliseconds  | -          | -                   | Measures time taken to DNS resolve ICE URLs                                                                                                                                    |
| ICE       | IceCandidatePairNominationTime | Milliseconds  | -          | -                   | Measures time taken to complete nomination of ICE candidate pair                                                                                                               |
| ICE       | IcecandidateGatheringTime      | Milliseconds  | -          | -                   | Measures time taken from starting gathering to when candidate gathering is done i.e when connectivity checks for all the pairs have been sent out or gathering times out.      |
| ICE       | IceAgentSetUpTime              | Milliseconds  | -          | -                   | Measures time taken to complete connectivity checks                                                                                                                            |
| Peer      | PcCreationTime                 | Milliseconds  | -          | -                   | Measures time taken to create peer connection object after receiving offer                                                                                                     |
| Peer      | DtlsSetupTime                  | Milliseconds  | -          | -                   | Measures time taken to complete DTLS initialization process                                                                                                                    |
| Peer      | ICEHolePunchingDelay           | Milliseconds  | -          | -                   | Measures time taken from start of connectivity checks to when the candidate pair is nominated and peer connection established                                                  |
| Total     | TimeToFirstFrame               | Milliseconds  | -          | -                   | Measures time taken from offer to sending out first frame                                                                                                                      |

### Profiling dashboard
To generate the dashboard:
- Select the `Upload a template file` option in AWS cloudformation console and upload the file from `templates/cfd_profiling_template.yaml` directory 
- Under parameters, provide the title you would like for the dashboard and profilingId. ProfilingId is the name of the dimension you want to track. In case of this package, the aggregated dimension `WebrtcProfiling` can be used
- Go through the steps and create the stack. 
- Check AWS cloudwatch console for the generated dashboard

## Jenkins

### Prerequisites

Required Jenkins plugins:
* [Job DSL](https://plugins.jenkins.io/job-dsl/)
* [Blue Ocean](https://plugins.jenkins.io/blueocean/)
* [CloudBees AWS Credentials](https://plugins.jenkins.io/aws-credentials/)
* [Throttle Concurrents](https://plugins.jenkins.io/throttle-concurrents/)

Required Credentials:
* CANARY_CREDENTIALS: AWS Credentials

Required Script Signature Approvals:
* method hudson.model.ItemGroup getAllItems java.lang.Class
* method hudson.model.Job getBuilds
* method hudson.model.Job getLastBuild
* method hudson.model.Job isBuilding
* method hudson.model.Run getTimeInMillis
* method hudson.model.Run isBuilding
* method jenkins.model.Jenkins getItemByFullName java.lang.String
* method jenkins.model.ParameterizedJobMixIn$ParameterizedJob isDisabled
* method jenkins.model.ParameterizedJobMixIn$ParameterizedJob setDisabled boolean
* method org.jenkinsci.plugins.workflow.job.WorkflowRun doKill
* staticMethod jenkins.model.Jenkins getInstance
* staticField java.lang.Long MAX_VALUE

Create Nodes with the following labels:

| Label | What runs there |
|---|---|
| `webrtc-p2p-master` | The master of every P2P scenario |
| `webrtc-p2p-viewer` | The viewer of every P2P scenario |
| `profiling` | The master and the viewer of the profiling scenario, and the orchestrator itself |
| `signaling` | The signaling scenarios |

Put `webrtc-p2p-master` and `webrtc-p2p-viewer` on different nodes, so the media of every P2P scenario crosses two hosts. Each P2P scenario takes one `webrtc-p2p-master` executor and one `webrtc-p2p-viewer` executor on each SDK track. During a rollout the old and the new runner both run for an hour, so give each label twice that many executors. The labels are set in `jobs/orchestrator.groovy`.

### Architecture

#### Seeding

Seeding is a meta job whose sole job is to bootstrap other jobs, orchestrators, and runners. 
When there's a new change to the seed or the other jobs that were created from the seed, the change will automatically propagate to the other jobs. 

The concept is very similar to [AWS CloudFormation](https://aws.amazon.com/cloudformation/)

![seeding](./docs/seeding.png)


#### Orchestration

Orchestration is a process of permuting a set of the canary configuration and delegate the works to the runner. The permutation can range from streaming duration, bitrate, device types, regions, etc.

![orchestration](./docs/orchestration.png)


#### Update Flow

Finally, our canary is up and running. But, now, we want to make changes to the canary or update the SDK version without shutting down the whole canary.

To achieve this, the update process uses the rolling update technique:

![update-flow](./docs/update-flow.png)

#### SDK Tracks

Each scenario runs on two SDK tracks.

| Track | webrtc-c ref | Labels | Storage build dir on the node |
|---|---|---|---|
| `release` | `main` | unchanged, for example `OpenSSLPeriodic` | `~/webrtc-c-storage-master` |
| `develop` | `develop`, or the ref you set | `Develop` appended, for example `OpenSSLPeriodicDevelop` | `~/webrtc-c-storage-master-develop` |

The runners name channels, streams, IoT things and log streams after `RUNNER_LABEL`, and the CloudWatch label dimension (`WebRTCSDKCanaryLabel`, `StorageWebRTCSDKCanaryLabel`) after `SCENARIO_LABEL`. The suffix keeps the two tracks apart.

P2P and signaling scenarios: the orchestrator starts every entry of `SCENARIOS` in `jobs/orchestrator.groovy` once per track. A new scenario is one entry, and it runs on both tracks. To run a feature branch on the develop track, start the orchestrator with **Build with Parameters** and set `WEBRTC_DEVELOP_REF` to the branch, tag or SHA. The rolling update then moves all develop scenarios to that ref. The release track always builds `main`.

Each P2P scenario picks the crypto library webrtc-c builds with: `OPENSSL`, `MBEDTLS` or `AWS_LC` (`cryptoLibrary` in `SCENARIOS`). The runner passes it to the canary's cmake as `CANARY_USE_<LIBRARY>`. The orchestrator does not start a scenario on a track whose webrtc-c ref has no `USE_<LIBRARY>` option, and its log says so, for example `Not starting WebrtcPeriodicAwsLc on release: webrtc-c main has no USE_AWS_LC option.` The scenario starts on that track at the first rolling update after the ref gets the option. A scenario never builds another library under its label.

Storage scenarios: `storage_runner.groovy` jobs are cron-triggered and take their parameters from the Jenkins job. The develop track is a copy of the release storage job named `webrtc-storage-canary-runner-develop`, with `SDK_TRACK=develop` and `Develop` appended to `RUNNER_LABEL` and `SCENARIO_LABEL` in every cron entry. Set `WEBRTC_C_REF` on that job to run a feature branch. The runner refuses a develop run whose labels do not end in `Develop`.

To change the build itself, pass extra cmake arguments. On the orchestrator, set `RELEASE_EXTRA_CMAKE_ARGS` or `DEVELOP_EXTRA_CMAKE_ARGS` for that track's scenarios. They cannot pick the crypto library: the orchestrator stops if they set `USE_OPENSSL`, `USE_MBEDTLS`, `USE_AWS_LC` or one of their variants. On a storage job, release or develop, set `EXTRA_CMAKE_ARGS`, for example `-DUSE_AWS_LC=ON`. Only `-D<NAME>=<value>` entries separated by spaces are accepted. A change rebuilds the storage master. Some arguments do not fit every storage scenario. For example, `-DUSE_AWS_LC=ON` fails an MbedTLS storage master because webrtc-c does not allow both.

Before the first run of a new IoT scenario, and before the first develop run, create the IoT things and the develop storage streams once with `scripts/setup-develop-track.sh`. It creates the IoT things of both tracks and skips the ones that exist (dry run by default, `--apply` to create). Pick the canary account with `AWS_PROFILE` and confirm it with `EXPECTED_ACCOUNT`, for example `AWS_PROFILE=canary-admin EXPECTED_ACCOUNT=<account id> ./setup-develop-track.sh --apply`. The script stops if the credentials belong to another account.

Do not start a runner job by hand. Only the orchestrator starts runners, with every scenario parameter set. A runner run with an empty scenario parameter, or a `Develop` label on the release track, fails at `Validate parameters` and does not reschedule itself.

To build a specific ref locally, pass it to CMake: `cmake .. -DKVS_WEBRTC_C_REF=develop`.
