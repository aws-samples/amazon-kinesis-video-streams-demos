package com.amazon.kinesis.video.canary.consumer;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.ArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.lang.Exception;
import java.text.MessageFormat;

import com.amazonaws.ClientConfiguration;
import com.amazonaws.auth.EnvironmentVariableCredentialsProvider;
import com.amazonaws.regions.Regions;
import com.amazonaws.services.cloudwatch.AmazonCloudWatch;
import com.amazonaws.services.cloudwatch.AmazonCloudWatchClientBuilder;
import com.amazonaws.services.kinesisvideo.AmazonKinesisVideo;
import com.amazonaws.services.kinesisvideo.AmazonKinesisVideoClientBuilder;
import com.amazonaws.services.kinesisvideo.model.APIName;
import com.amazonaws.services.kinesisvideo.model.GetDataEndpointRequest;
import com.amazonaws.services.kinesisvideo.model.TimestampRange;
import com.amazonaws.services.kinesisvideo.model.FragmentSelector;
import com.amazonaws.services.cloudwatch.model.Dimension;
import com.amazonaws.services.cloudwatch.model.MetricDatum;
import com.amazonaws.services.cloudwatch.model.PutMetricDataRequest;
import com.amazonaws.services.cloudwatch.model.StandardUnit;
import com.amazonaws.services.kinesisvideo.model.StartSelector;
import com.amazonaws.services.kinesisvideo.model.StartSelectorType;
import com.amazonaws.kinesisvideo.parser.utilities.FrameVisitor;
import com.amazonaws.kinesisvideo.parser.examples.GetMediaWorker;
import com.amazonaws.services.kinesisvideo.model.FragmentSelectorType;
import com.amazonaws.services.kinesisvideo.model.Fragment;
import com.amazonaws.services.kinesisvideo.AmazonKinesisVideoArchivedMedia;
import com.amazonaws.services.kinesisvideo.AmazonKinesisVideoArchivedMediaClient;
import com.amazonaws.services.kinesisvideo.model.ClipFragmentSelector;
import com.amazonaws.services.kinesisvideo.model.ClipTimestampRange;
import com.amazonaws.services.kinesisvideo.model.GetClipRequest;
import com.amazonaws.services.kinesisvideo.model.GetClipResult;
import com.amazonaws.services.kinesisvideo.model.ClipFragmentSelectorType;

import org.apache.log4j.Logger;
import org.apache.log4j.BasicConfigurator;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/*
 * Canary for WebRTC with Storage thro Media Server
 * 
 * For longRun-configured jobs, this Canary will emit FragmentContinuity metrics by continuously
 * checking for any newly ingested fragments for the given stream. The fragment list is checked
 * for new fragments every "fragmentDuration * 2" The fragmentDuration is set by the encoder in
 * the WebRTC Storage Media Server.
 * 
 * For periodic-configured jobs, this Canary will emit time to first frame consumed metrics by
 * continuously checking for consumable media from the specified stream via GetMedia calls.
 */

public class WebrtcStorageCanaryConsumer {
    static final Logger logger = Logger.getLogger(WebrtcStorageCanaryConsumer.class);

    protected static final Date mCanaryStartTime = new Date();
    protected static final String mStreamName = System.getenv(CanaryConstants.CANARY_STREAM_NAME_ENV_VAR);
    protected static final String firstFrameSentTSFile = System.getenv()
            .getOrDefault(CanaryConstants.FIRST_FRAME_TS_FILE_ENV_VAR, CanaryConstants.DEFAULT_FIRST_FRAME_TS_FILE);

    private static final String mCanaryLabel = System.getenv(CanaryConstants.CANARY_LABEL_ENV_VAR);
    private static final String mRegion = System.getenv(CanaryConstants.AWS_DEFAULT_REGION_ENV_VAR);

    private static EnvironmentVariableCredentialsProvider mCredentialsProvider;
    private static AmazonKinesisVideo mAmazonKinesisVideo;
    private static AmazonCloudWatch mCwClient;
    private static long mNextPersistenceAvailabilityPushTime;
    private static volatile boolean mShuttingDown;

    private static List<Fragment> getFragmentListWithTimeout(FutureTask<List<Fragment>> futureTask)
            throws Exception {
        try {
            return futureTask.get(CanaryConstants.LIST_FRAGMENTS_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            futureTask.cancel(true);
            throw e;
        }
    }

    private static void publishPersistenceStreamingAvailabilityIfDue(boolean available) {
        if (mShuttingDown) {
            return;
        }

        final long now = System.currentTimeMillis();
        if (mNextPersistenceAvailabilityPushTime == 0 ||
                now + CanaryConstants.LIST_FRAGMENTS_INTERVAL / 2 >= mNextPersistenceAvailabilityPushTime) {
            publishMetricToCW(CanaryConstants.PERSISTENCE_STREAMING_AVAILABILITY_METRIC_NAME,
                    available ? 1.0 : 0.0, StandardUnit.None);
            if (mNextPersistenceAvailabilityPushTime == 0) {
                mNextPersistenceAvailabilityPushTime = now + CanaryConstants.CONNECTION_HEARTBEAT_INTERVAL;
            } else {
                do {
                    mNextPersistenceAvailabilityPushTime += CanaryConstants.CONNECTION_HEARTBEAT_INTERVAL;
                } while (mNextPersistenceAvailabilityPushTime <= now);
            }
        }
    }

    private static void calculateFragmentContinuityMetric(CanaryFragmentList fragmentList) {
        if (mShuttingDown) {
            return;
        }
        boolean persistenceAvailable = false;
        try {
            final GetDataEndpointRequest dataEndpointRequest = new GetDataEndpointRequest()
                    .withAPIName(APIName.LIST_FRAGMENTS).withStreamName(mStreamName);
            final String listFragmentsEndpoint = mAmazonKinesisVideo.getDataEndpoint(dataEndpointRequest)
                    .getDataEndpoint();

            TimestampRange timestampRange = new TimestampRange();
            timestampRange.setStartTimestamp(mCanaryStartTime);
            timestampRange.setEndTimestamp(new Date());

            FragmentSelector fragmentSelector = new FragmentSelector();
            fragmentSelector.setFragmentSelectorType(FragmentSelectorType.SERVER_TIMESTAMP.toString());
            fragmentSelector.setTimestampRange(timestampRange);

            boolean newFragmentReceived = false;

            // Try with resources to utilize AutoClosable implementation of
            // CanaryListFragmentWorker
            try (CanaryListFragmentWorker listFragmentWorker = new CanaryListFragmentWorker(mStreamName,
                    mCredentialsProvider, listFragmentsEndpoint, Regions.fromName(mRegion), fragmentSelector)) {
                final FutureTask<List<Fragment>> futureTask = new FutureTask<>(listFragmentWorker);
                Thread thread = new Thread(futureTask);
                thread.start();

                final Set<String> previousFragmentNumbers = new HashSet<>();
                for (Fragment fragment : fragmentList.getFragmentList()) {
                    if (fragment.getFragmentNumber() != null) {
                        previousFragmentNumbers.add(fragment.getFragmentNumber());
                    }
                }

                final Set<String> intervalFragmentNumbers = new HashSet<>();
                final List<Fragment> newFragmentList = getFragmentListWithTimeout(futureTask);
                final List<Fragment> intervalFragments = new ArrayList<>();
                final List<Fragment> observedFragments = new ArrayList<>(fragmentList.getFragmentList());
                persistenceAvailable = true;

                // ListFragments ordering is not part of the API contract. Identify newly returned
                // fragments by fragment number rather than assuming they are appended to the list.
                // Keep a cumulative observed set for the run so an eventually-consistent response
                // that temporarily omits a fragment cannot cause it to be counted again later.
                for (Fragment fragment : newFragmentList) {
                    final String fragmentNumber = fragment.getFragmentNumber();
                    if ((fragmentNumber == null || !previousFragmentNumbers.contains(fragmentNumber)) &&
                            (fragmentNumber == null || intervalFragmentNumbers.add(fragmentNumber))) {
                        intervalFragments.add(fragment);
                        observedFragments.add(fragment);
                    }
                }
                newFragmentReceived = !intervalFragments.isEmpty();

                // IngestionIncomingBitrateKbps: bitrate of fragments first returned during this
                // interval: sum(bytes) * 8 / sum(media seconds) / 1000. Include a fragment only
                // when both size and positive duration are available, so the numerator and
                // denominator describe the same media.
                long deltaBytes = 0;
                long deltaMillis = 0;
                for (Fragment fragment : intervalFragments) {
                    if (fragment.getFragmentSizeInBytes() != null &&
                            fragment.getFragmentLengthInMilliseconds() != null &&
                            fragment.getFragmentLengthInMilliseconds() > 0) {
                        deltaBytes += fragment.getFragmentSizeInBytes();
                        deltaMillis += fragment.getFragmentLengthInMilliseconds();
                    }
                }
                if (deltaMillis > 0) {
                    double ingestionBitrateKbps = (deltaBytes * 8.0) / (deltaMillis / 1000.0) / 1000.0;
                    publishMetricToCW("IngestionIncomingBitrateKbps", ingestionBitrateKbps, StandardUnit.None);
                }

                fragmentList.setFragmentList(observedFragments);
                publishMetricToCW("FragmentReceived", newFragmentReceived ? 1.0 : 0.0, StandardUnit.None);
            }
        } catch (Exception e) {
            logger.error("Failed while calculating fragment continuity metric, " + e);
        } finally {
            // Reuse the continuity probe instead of issuing a second ListFragments request.
            // A successful round trip means persisted fragments are reachable this interval.
            publishPersistenceStreamingAvailabilityIfDue(persistenceAvailable);
        }
    }

    private static void calculateTimeToFirstFragment() {
        try {
            final StartSelector startSelector = new StartSelector()
                    .withStartSelectorType(StartSelectorType.PRODUCER_TIMESTAMP).withStartTimestamp(mCanaryStartTime);

            RealTimeFrameProcessor realTimeFrameProcessor = RealTimeFrameProcessor.create();
            final FrameVisitor frameVisitor = FrameVisitor.create(realTimeFrameProcessor);

            final ExecutorService executorService = Executors.newSingleThreadExecutor();
            final GetMediaWorker getMediaWorker = GetMediaWorker.create(
                    Regions.fromName(mRegion),
                    mCredentialsProvider,
                    mStreamName,
                    startSelector,
                    mAmazonKinesisVideo,
                    frameVisitor);

            final Future<?> task = executorService.submit(getMediaWorker);
            task.get();
            executorService.shutdown();

        } catch (Exception e) {
            logger.error("Failed while calculating time to first fragment, " + e);
        }
    }

    protected static void publishMetricToCW(String metricName, double value, StandardUnit cwUnit) {
        try {
            logger.info("Emitting the following metric: " + metricName + " - " + value);
            final Dimension dimensionPerStream = new Dimension()
                    .withName(CanaryConstants.CW_DIMENSION_INDIVIDUAL)
                    .withValue(mStreamName);
            final Dimension aggregatedDimension = new Dimension()
                    .withName(CanaryConstants.CW_DIMENSION_AGGREGATE)
                    .withValue(mCanaryLabel);
            List<MetricDatum> datumList = new ArrayList<>();

            MetricDatum datum = new MetricDatum()
                    .withMetricName(metricName)
                    .withUnit(cwUnit)
                    .withValue(value)
                    .withDimensions(dimensionPerStream);
            datumList.add(datum);
            MetricDatum aggDatum = new MetricDatum()
                    .withMetricName(metricName)
                    .withUnit(cwUnit)
                    .withValue(value)
                    .withDimensions(aggregatedDimension);
            datumList.add(aggDatum);

            PutMetricDataRequest request = new PutMetricDataRequest()
                    .withNamespace("KinesisVideoSDKCanary")
                    .withMetricData(datumList);
            mCwClient.putMetricData(request);
        } catch (Exception e) {
            logger.error("Failed while while publishing metric to CW, " + e);
        }
    }

    protected static void shutdownCanaryResources() {
        mShuttingDown = true;
        mCwClient.shutdown();
        mAmazonKinesisVideo.shutdown();
    }

    /**
     * Downloads an MP4 clip of the stream via the GetClip API for video verification.
     * The clip covers from canary start time to now.
     */
    private static void downloadClip(Date startTime, Date endTime) {
        String outputPath = System.getenv().getOrDefault(
                CanaryConstants.CLIP_OUTPUT_PATH_ENV_VAR,
                CanaryConstants.DEFAULT_CLIP_OUTPUT_PATH);
        logger.info("downloadClip: outputPath='" + outputPath + "', stream=" + mStreamName
                + ", startTime=" + startTime + ", endTime=" + endTime);
        try {
            // Get the archived media endpoint
            logger.info("downloadClip: getting data endpoint for GET_CLIP...");
            final GetDataEndpointRequest endpointRequest = new GetDataEndpointRequest()
                    .withAPIName(APIName.GET_CLIP)
                    .withStreamName(mStreamName);
            final String clipEndpoint = mAmazonKinesisVideo.getDataEndpoint(endpointRequest).getDataEndpoint();
            logger.info("downloadClip: clipEndpoint=" + clipEndpoint);

            // Bound the GetClip call so a stalled request can't hold the pipeline
            // executor indefinitely. A timeout surfaces as an exception caught below,
            // leaving no clip file; the runner can then finish instead of wedging.
            // The payload download itself is additionally bounded by the socket
            // timeout (fires only after 60s of complete silence, so it never
            // interrupts an active large-clip download).
            ClientConfiguration clipClientConfig = new ClientConfiguration()
                    .withConnectionTimeout(10 * 1000)
                    .withSocketTimeout(60 * 1000)
                    .withRequestTimeout(2 * 60 * 1000)
                    .withClientExecutionTimeout(10 * 60 * 1000);

            AmazonKinesisVideoArchivedMedia archivedMediaClient = AmazonKinesisVideoArchivedMediaClient
                    .builder()
                    .withClientConfiguration(clipClientConfig)
                    .withCredentials(mCredentialsProvider)
                    .withEndpointConfiguration(
                            new com.amazonaws.client.builder.AwsClientBuilder.EndpointConfiguration(
                                    clipEndpoint, mRegion))
                    .build();
            logger.info("downloadClip: archived media client built");

            ClipTimestampRange timestampRange = new ClipTimestampRange()
                    .withStartTimestamp(startTime)
                    .withEndTimestamp(endTime);

            ClipFragmentSelector fragmentSelector = new ClipFragmentSelector()
                    .withFragmentSelectorType(ClipFragmentSelectorType.SERVER_TIMESTAMP)
                    .withTimestampRange(timestampRange);

            GetClipRequest getClipRequest = new GetClipRequest()
                    .withStreamName(mStreamName)
                    .withClipFragmentSelector(fragmentSelector);

            logger.info("Calling GetClip for stream " + mStreamName
                    + " from " + startTime + " to " + endTime);

            GetClipResult result = archivedMediaClient.getClip(getClipRequest);
            logger.info("downloadClip: GetClip returned, content-type=" + result.getContentType());

            try (InputStream payload = result.getPayload();
                 FileOutputStream fos = new FileOutputStream(new File(outputPath))) {
                byte[] buf = new byte[8192];
                int bytesRead;
                long totalBytes = 0;
                while ((bytesRead = payload.read(buf)) != -1) {
                    fos.write(buf, 0, bytesRead);
                    totalBytes += bytesRead;
                }
                logger.info("GetClip saved " + totalBytes + " bytes to " + outputPath);
            }

            // Verify file was actually written
            File clipFile = new File(outputPath);
            logger.info("downloadClip: file exists=" + clipFile.exists() + ", size=" + clipFile.length());

            archivedMediaClient.shutdown();
            logger.info("downloadClip: done");
        } catch (Exception e) {
            logger.error("GetClip failed: " + e.getMessage(), e);
        }
    }

    public static void main(final String[] args) throws Exception {
        BasicConfigurator.configure();

        // Fail fast if anything escapes main(). Non-daemon timers created during a run
        // can otherwise keep the JVM alive after main exits, leaving the pipeline
        // waiting until its hard timeout.
        Thread.currentThread().setUncaughtExceptionHandler((thread, throwable) -> {
            logger.error("Fatal error in main, exiting: " + throwable.getMessage(), throwable);
            System.exit(1);
        });

        final Integer canaryRunTime = Integer.parseInt(System.getenv("CANARY_DURATION_IN_SECONDS"));

        logger.info("Stream name: " + mStreamName);
        logger.info("Region: " + mRegion);
        logger.info("Canary label: " + mCanaryLabel);
        logger.info("Canary run time: " + canaryRunTime + "s");

        String controlPlaneUri = System.getenv("CONTROL_PLANE_URI");
        logger.info("Control plane URI: " + (controlPlaneUri != null ? controlPlaneUri : "(default)"));

        mCredentialsProvider = new EnvironmentVariableCredentialsProvider();

        AmazonKinesisVideoClientBuilder kvsBuilder = AmazonKinesisVideoClientBuilder.standard()
                .withCredentials(mCredentialsProvider);
        if (controlPlaneUri != null && !controlPlaneUri.isEmpty()) {
            kvsBuilder.withEndpointConfiguration(
                    new com.amazonaws.client.builder.AwsClientBuilder.EndpointConfiguration(controlPlaneUri, mRegion));
        } else {
            kvsBuilder.withRegion(mRegion);
        }
        mAmazonKinesisVideo = kvsBuilder.build();

        mCwClient = AmazonCloudWatchClientBuilder.standard()
                .withRegion(mRegion)
                .withCredentials(mCredentialsProvider)
                .build();

        switch (mCanaryLabel) {
            case CanaryConstants.PERIODIC_LABEL:
            case CanaryConstants.GAMMA_PERIODIC_LABEL:
            case CanaryConstants.LOW_FPS_LABEL:
            case CanaryConstants.GAMMA_LOW_FPS_LABEL:
            case CanaryConstants.PERIODIC_500KBPS_LABEL:
            case CanaryConstants.PERIODIC_1MBPS_LABEL:
            case CanaryConstants.PERIODIC_5MBPS_LABEL:
            case CanaryConstants.GAMMA_PERIODIC_500KBPS_LABEL:
            case CanaryConstants.GAMMA_PERIODIC_1MBPS_LABEL:
            case CanaryConstants.GAMMA_PERIODIC_5MBPS_LABEL:
            case CanaryConstants.SHORT_VA_MASTER_RO_VIEWER_500KBPS_LABEL:
            case CanaryConstants.SHORT_VA_MASTER_RO_VIEWER_1MBPS_LABEL:
            case CanaryConstants.SHORT_VA_MASTER_RO_VIEWER_5MBPS_LABEL:
            case CanaryConstants.GAMMA_SHORT_VA_MASTER_RO_VIEWER_500KBPS_LABEL:
            case CanaryConstants.GAMMA_SHORT_VA_MASTER_RO_VIEWER_1MBPS_LABEL:
            case CanaryConstants.GAMMA_SHORT_VA_MASTER_RO_VIEWER_5MBPS_LABEL:
            // Viewer scenarios with a co-resident consumer (VIDEO_VERIFY_ENABLED): same
            // short-duration verification path (GetMedia TTFF + fragment continuity + GetClip).
            case CanaryConstants.WITH_VIEWER_LABEL:
            case CanaryConstants.TWO_VIEWERS_LABEL:
            case CanaryConstants.THREE_VIEWERS_LABEL:
            case CanaryConstants.GAMMA_WITH_VIEWER_LABEL:
            case CanaryConstants.GAMMA_TWO_VIEWERS_LABEL:
            case CanaryConstants.GAMMA_THREE_VIEWERS_LABEL: {
                logger.info("Periodic case: canaryRunTime=" + canaryRunTime
                        + "s, mCanaryStartTime=" + mCanaryStartTime
                        + ", now=" + new Date()
                        + ", elapsed=" + (System.currentTimeMillis() - mCanaryStartTime.getTime()) + "ms");

                // Fire off GetMedia to measure time-to-first-frame, but don't block on it
                // for the full stream duration. Run it in a background thread and let it
                // get interrupted when we're done waiting.
                final ExecutorService periodicExecutor = Executors.newSingleThreadExecutor();
                periodicExecutor.submit(new Runnable() {
                    @Override
                    public void run() {
                        calculateTimeToFirstFragment();
                    }
                });

                // Also run fragment continuity checks for periodic runs
                final CanaryFragmentList periodicFragmentList = new CanaryFragmentList();
                Timer periodicFragmentTimer = new Timer("PeriodicFragmentContinuityTimer");
                TimerTask periodicFragmentTask = new TimerTask() {
                    @Override
                    public void run() {
                        calculateFragmentContinuityMetric(periodicFragmentList);
                    }
                };
                periodicFragmentTimer.scheduleAtFixedRate(periodicFragmentTask,
                        CanaryConstants.LIST_FRAGMENTS_INITIAL_DELAY, CanaryConstants.LIST_FRAGMENTS_INTERVAL);

                // Wait for the canary duration
                long remainingMs = (canaryRunTime * CanaryConstants.MILLISECONDS_IN_A_SECOND)
                        - (System.currentTimeMillis() - mCanaryStartTime.getTime());
                if (remainingMs > 0) {
                    logger.info("Sleeping for " + remainingMs + "ms until canary duration elapses");
                    Thread.sleep(remainingMs);
                }
                logger.info("Periodic duration elapsed, shutting down GetMedia worker");
                periodicExecutor.shutdownNow();
                periodicFragmentTimer.cancel();

                // Download clip for video verification if enabled
                String videoVerifyEnabled = System.getenv(CanaryConstants.VIDEO_VERIFY_ENABLED_ENV_VAR);
                logger.info("Periodic path: VIDEO_VERIFY_ENABLED='" + videoVerifyEnabled + "', canaryRunTime=" + canaryRunTime);
                if ("true".equalsIgnoreCase(videoVerifyEnabled)) {
                    downloadClip(mCanaryStartTime, new Date());
                }

                shutdownCanaryResources();
                break;
            }
            // Non-periodic cases.
            default: {
                // Handle if incorrect label.
                if (!mCanaryLabel.equals(CanaryConstants.EXTENDED_LABEL) &&
                        !mCanaryLabel.equals(CanaryConstants.SINGLE_RECONNECT_LABEL) &&
                        !mCanaryLabel.equals(CanaryConstants.SUB_RECONNECT_LABEL) &&
                        !mCanaryLabel.equals(CanaryConstants.GAMMA_SINGLE_RECONNECT_LABEL) &&
                        !mCanaryLabel.equals(CanaryConstants.GAMMA_SUB_RECONNECT_LABEL)) {
                    logger.error(String.format("Env var CANARY_LABEL: %s must be set to either %s, %s, %s, or %s.",
                            mCanaryLabel, CanaryConstants.PERIODIC_LABEL, CanaryConstants.EXTENDED_LABEL,
                            CanaryConstants.SINGLE_RECONNECT_LABEL, CanaryConstants.SUB_RECONNECT_LABEL));
                    throw new Exception("Improper canary label " + mCanaryLabel + " assigned to "
                            + CanaryConstants.CANARY_LABEL_ENV_VAR + " env var.");
                }
                final CanaryFragmentList fragmentList = new CanaryFragmentList();

                Timer intervalMetricsTimer = new Timer(CanaryConstants.INTERVAL_METRICS_TIMER_NAME);
                TimerTask intervalMetricsTask = new TimerTask() {
                    @Override
                    public void run() {
                        calculateFragmentContinuityMetric(fragmentList);
                    }
                };

                // NOTE: Metric publishing will NOT begin if canaryRunTime is <
                // intervalInitialDelay
                intervalMetricsTimer.scheduleAtFixedRate(intervalMetricsTask,
                        CanaryConstants.LIST_FRAGMENTS_INITIAL_DELAY, CanaryConstants.LIST_FRAGMENTS_INTERVAL);
                Thread.sleep(canaryRunTime * CanaryConstants.MILLISECONDS_IN_A_SECOND);
                intervalMetricsTimer.cancel();

                // Download clip for video verification if enabled
                String videoVerifyEnabled = System.getenv(CanaryConstants.VIDEO_VERIFY_ENABLED_ENV_VAR);
                if ("true".equalsIgnoreCase(videoVerifyEnabled)) {
                    downloadClip(mCanaryStartTime, new Date());
                }

                shutdownCanaryResources();
                break;
            }
        }
    }
}
