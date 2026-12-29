const puppeteer = require('puppeteer');
const { CloudWatchClient } = require('@aws-sdk/client-cloudwatch');
const { CloudWatchMetrics, CloudWatchLogger } = require('./cloudwatch');
const fs = require('fs');
const { execFileSync } = require('child_process');
const path = require('path');

function log(message) {
  const timestamp = new Date().toISOString();
  const formatted = `[${timestamp}] ${message}`;
  console.log(formatted);
  CloudWatchLogger.log(formatted);
}

// Capture unhandled errors and flush logs before dying
process.on('unhandledRejection', async (reason) => {
  log(`FATAL: Unhandled rejection: ${reason}`);
  await CloudWatchLogger.shutdown();
  process.exit(1);
});

process.on('uncaughtException', async (err) => {
  log(`FATAL: Uncaught exception: ${err.message}\n${err.stack}`);
  await CloudWatchLogger.shutdown();
  process.exit(1);
});

process.on('SIGTERM', async () => {
  log('Received SIGTERM — flushing logs before exit');
  await CloudWatchLogger.shutdown();
  process.exit(143);
});

class ViewerCanaryTest {
  constructor(config) {
    this.config = config;
    this.viewerId = process.env.VIEWER_ID || 'Viewer1';
    this.clientId = process.env.CLIENT_ID || `viewer-${Date.now()}`;
    this.metricSuffix = config.metricSuffix || '';
    
    log(`Initializing test with ${this.viewerId} (${this.clientId})${this.metricSuffix ? `, metric suffix: ${this.metricSuffix}` : ''}`);
    
    this.sessionStartTime = Date.now();
    this.storageSessionJoined = false;
    this.screenshotTaken = false;
    this.framesReceived = false;
    this.testCompleted = false;
    this.timerStarted = false;

    // Comprehensive timing tracking for WebRTC connection stages
    this.joinSSCallTime = null;
    this.offerReceivedTime = null;
    this.answerSentTime = null;
    this.joinSSToAnswerMetricPublished = false;
    this.firstIceCandidateReceivedTime = null;
    this.firstIceCandidateSentTime = null;
    this.allIceCandidatesGeneratedTime = null;
    this.peerConnectionEstablishedTime = null;
    
    // Flags to track first occurrences
    this.hasReceivedFirstIceCandidate = false;
    this.hasSentFirstIceCandidate = false;
    
    // ICE candidate type tracking
    this.firstHostCandidateTime = null;
    this.firstSrflxCandidateTime = null;
    this.firstRelayCandidateTime = null;
    this.hasGeneratedHostCandidate = false;
    this.hasGeneratedSrflxCandidate = false;
    this.hasGeneratedRelayCandidate = false;
    
    // WebRTC connection retry tracking (internal viewer retries)
    this.webrtcRetryCount = 0;
    this.hadWebRTCRetries = false;
    
    // Connection attempt tracking for ViewerJoinPercentage
    // Initial connection counts as attempt 1; each "Reconnecting..." adds another
    this.connectionAttempts = 1;
    this.successfulConnections = 0;
    
    // JoinStorageSessionAsViewer retry tracking
    this.joinSSRetryCount = 0;

    // Unexpected disconnect tracking — after peer connection was successfully established
    this.peerConnectionEstablished = false;
    this.lastPeerConnectionState = 'new'; // Track state for transition detection
    this.unexpectedDisconnectCount = 0;

    // Viewer reconnect tracking — counts "[VIEWER] Reconnecting..." log lines
    this.viewerReconnectCount = 0;
    
    // Storage session join failure tracking - sequence detection
    // Failure is confirmed when these 3 logs appear consecutively:
    // 1. [VIEWER] Error joining storage session as viewer
    // 2. [VIEWER] Stopping VIEWER connection
    // 3. [VIEWER] Disconnected from signaling channel
    this.storageSessionJoinFailed = false;
    this.viewerDisconnected = false;
    this.failureSequenceStep = 0; // Track which step of the failure sequence we're at
    
    this.browser = null;
    this.page = null;

    // Video recording state. A MediaRecorder is bound to one MediaStream, so every
    // reconnect (new remote stream) needs a fresh recorder writing to a fresh segment
    // file — finished segments are collected here for verification at the end.
    this.recordingSegments = [];
    this.recordingFinalizationFailed = false;
    this._chunkSinkExposed = false;
    this.recordingOperation = Promise.resolve();
    this.activeRecordingSegment = null;
    this.recordingSegmentsById = new Map();
    this.nextRecordingSegmentId = 1;
    this.lastRecordedVideoTrackId = null;
    // framesReceived is re-armed (set false) on reconnect to restart recording;
    // these two track run-wide one-shot state independently of that re-arming.
    this.everReceivedFrames = false;
    this.firstFrameMetricsPushed = false;
    this.isRecording = false;
    this.recordingFilePath = null;
    this.recordingWriteStream = null;
  }

  async initializeCloudWatch() {
    const region = this.config.region || 'us-west-2';
    const cwClient = new CloudWatchClient({ region });
    CloudWatchMetrics.init(cwClient);

    // Initialize CloudWatch Logs — uses same log group as the C master canary
    const logGroupName = process.env.CANARY_LOG_GROUP_NAME || '';
    const logStreamName = process.env.CANARY_LOG_STREAM_NAME ||
      `${process.env.RUNNER_LABEL || 'StorageViewer'}-${this.viewerId}-JSViewer-${Date.now()}`;
    await CloudWatchLogger.init(region, logGroupName, logStreamName);
  }

  // Helper to generate metric name with optional suffix
  getMetricName(baseName) {
    return `${baseName}_${this.viewerId}${this.metricSuffix}`;
  }

  usesDiskMediaSource() {
    const source = (process.env.CANARY_MEDIA_SOURCE || 'disk').trim();
    return source === '' || source === 'disk';
  }

  // Helper function to extract ICE candidate type from candidate string
  extractIceCandidateType(text) {
    // Look for DEBUG log containing ICE candidate details
    if (!text.includes('[DEBUG] [VIEWER] ICE candidate:')) {
      return null;
    }
    
    // Extract candidate string from the log
    // Example: candidate:2220892825 1 udp 2122260223 192.168.1.142 55262 typ host generation 0 ufrag mnD0
    const candidateMatch = text.match(/candidate:.*?typ\s+(\w+)/);
    if (candidateMatch && candidateMatch[1]) {
      const candidateType = candidateMatch[1].toLowerCase();
      // Return standardized candidate types
      if (candidateType === 'host') return 'host';
      if (candidateType === 'srflx') return 'srflx';  
      if (candidateType === 'relay') return 'relay';
    }
    
    return null;
  }

  async createBrowser() {
    const launchArgs = [
      '--no-sandbox',
      '--use-fake-ui-for-media-stream',
      '--use-fake-device-for-media-stream',
      '--allow-file-access-from-files'
    ];

    // If an audio file is provided, use it as the fake audio capture source
    const audioFile = process.env.VIEWER_AUDIO_FILE || '';
    if (audioFile && require('fs').existsSync(audioFile)) {
      launchArgs.push(`--use-file-for-fake-audio-capture=${audioFile}`);
      log(`Using audio file for fake capture: ${audioFile}`);
    }

    return await puppeteer.launch({ 
      headless: true,
      args: launchArgs
    });
  }

  setupConsoleListener(page) {
    page.on('console', async (msg) => {
      // Serialize all arguments so objects show as JSON instead of [object Object]
      let text;
      try {
        const args = msg.args();
        const parts = await Promise.all(args.map(async (arg) => {
          try {
            const val = await arg.jsonValue();
            return typeof val === 'object' ? JSON.stringify(val) : String(val);
          } catch {
            return arg.toString();
          }
        }));
        text = parts.join(' ');
      } catch {
        text = msg.text();
      }
      log(`PAGE: ${text}`);
      
      // Track when JoinStorageSessionAsViewer API is called
      if (text.includes('[VIEWER] Joining storage session as viewer')) {
        this.joinSSCallTime = Date.now();
        this.joinSSToAnswerMetricPublished = false;
        log('JoinStorageSessionAsViewer call timestamp captured');
      }

      // Track SDP offer received — this means JoinStorageSessionAsViewer succeeded
      // (the media server sent an SDP offer back over the signaling channel)
      if (text.includes('[VIEWER] Received SDP offer from remote')) {
        this.offerReceivedTime = Date.now();
        log('SDP offer received timestamp captured');

        // Calculate and publish JoinSSCallToOfferReceived metric
        // Measures time from calling JoinStorageSessionAsViewer to receiving SDP offer
        if (this.joinSSCallTime && this.offerReceivedTime) {
          const joinSSToOfferTime = this.offerReceivedTime - this.joinSSCallTime;
          log(`JoinSSCallToOfferReceived time: ${joinSSToOfferTime}ms`);
          
          await CloudWatchMetrics.publishMsMetric(
            this.getMetricName('JoinSSCallToOfferReceived'),
            this.config.channelName,
            joinSSToOfferTime
          );
        }

        // Push JoinSSAsViewerAvailability = 1 (this attempt succeeded)
        log('JoinStorageSessionAsViewer attempt succeeded — pushing availability = 1');
        await CloudWatchMetrics.publishCountMetric(
          this.getMetricName('JoinSSAsViewerAvailability'),
          this.config.channelName,
          1
        );

        // Push JoinSSAsViewerTimeout = 0 (this attempt did NOT time out)
        // This ensures CloudWatch has data points during healthy periods,
        // not just when timeouts occur.
        log('JoinStorageSessionAsViewer succeeded without timeout — pushing JoinSSAsViewerTimeout = 0');
        await CloudWatchMetrics.publishCountMetric(
          this.getMetricName('JoinSSAsViewerTimeout'),
          this.config.channelName,
          0
        );
      }

      // Track JoinStorageSessionAsViewer retry failure — each retry is a failed attempt
      // This log means the API call did not result in an SDP offer from the media server
      if (text.includes('Did not receive SDP offer from Media Service. Retrying...')) {
        this.joinSSRetryCount++;
        log(`JoinStorageSessionAsViewer attempt failed (no SDP offer) — retry count: ${this.joinSSRetryCount}, pushing availability = 0`);
        await CloudWatchMetrics.publishCountMetric(
          this.getMetricName('JoinSSAsViewerAvailability'),
          this.config.channelName,
          0
        );
      }

      // Track JoinStorageSession HTTP timeout — the API call did not complete within 6000ms
      // Log: "TimeoutError: Request did not complete within 6000 ms"
      // This fires once per timed-out API call attempt, before the retry log above
      if (text.includes('TimeoutError: Request did not complete within')) {
        log('JoinStorageSession API call timed out — pushing JoinSSAsViewerTimeout = 1');
        await CloudWatchMetrics.publishCountMetric(
          this.getMetricName('JoinSSAsViewerTimeout'),
          this.config.channelName,
          1
        );
      }

      // Track HTTP errors from JoinStorageSessionAsViewer API (400s, 500s)
      // These appear as JSON objects with $metadata.httpStatusCode in the console
      if (text.includes('"httpStatusCode"') && text.includes('"$metadata"')) {
        const statusMatch = text.match(/"httpStatusCode"\s*:\s*(\d+)/);
        if (statusMatch) {
          const httpStatus = parseInt(statusMatch[1]);
          if (httpStatus >= 400) {
            const nameMatch = text.match(/"name"\s*:\s*"([^"]+)"/);
            const errorName = nameMatch ? nameMatch[1] : 'Unknown';
            log(`ViewerHttpError detected: ${httpStatus} (${errorName})`);
            await CloudWatchMetrics.publishCountMetric(
              this.getMetricName('ViewerHttpError'),
              this.config.channelName,
              1
            );
          }
        }
      }
      
      // Track SDP answer sent and calculate offer-to-answer metric
      if (text.includes('[VIEWER] Sending SDP answer to remote')) {
        this.answerSentTime = Date.now();
        log('SDP answer sent timestamp captured');
        
        // Calculate and publish the Offer Received to Answer Sent Time metric
        if (this.offerReceivedTime && this.answerSentTime) {
          const offerToAnswerTime = this.answerSentTime - this.offerReceivedTime;
          log(`Offer to Answer time: ${offerToAnswerTime}ms`);
          
          await CloudWatchMetrics.publishMsMetric(
            this.getMetricName('OfferReceivedToAnswerSentTime'),
            this.config.channelName,
            offerToAnswerTime
          );
        }

        // Calculate and publish JoinSSCallToAnswerSentTime — time from the
        // JoinStorageSessionAsViewer API call to the SDP answer being sent.
        // Viewer analog of the master's TimeToSendAnswer.
        if (this.joinSSCallTime && this.answerSentTime && !this.joinSSToAnswerMetricPublished) {
          const joinSSToAnswerTime = this.answerSentTime - this.joinSSCallTime;
          log(`JoinSSCallToAnswerSentTime: ${joinSSToAnswerTime}ms`);

          await CloudWatchMetrics.publishMsMetric(
            this.getMetricName('JoinSSCallToAnswerSentTime'),
            this.config.channelName,
            joinSSToAnswerTime
          );
          this.joinSSToAnswerMetricPublished = true;
        }
      }
      
      // Track first ICE candidate received from remote
      if (text.includes('[VIEWER] Received ICE candidate from remote') && !this.hasReceivedFirstIceCandidate) {
        this.firstIceCandidateReceivedTime = Date.now();
        this.hasReceivedFirstIceCandidate = true;
        log('First ICE candidate received timestamp captured');
        
        // Calculate answer-to-first-ice-received metric
        if (this.answerSentTime && this.firstIceCandidateReceivedTime) {
          const answerToFirstIceTime = this.firstIceCandidateReceivedTime - this.answerSentTime;
          log(`Answer Sent to First ICE Received time: ${answerToFirstIceTime}ms`);
          
          await CloudWatchMetrics.publishMsMetric(
            this.getMetricName('AnswerSentToFirstIceReceivedTime'),
            this.config.channelName,
            answerToFirstIceTime
          );
        }

        // Calculate Join API call to first ICE candidate received
        if (this.joinSSCallTime && this.firstIceCandidateReceivedTime) {
          const timeToReceiveIce = this.firstIceCandidateReceivedTime - this.joinSSCallTime;
          log(`TimeToReceiveIce (Join API to first ICE received): ${timeToReceiveIce}ms`);
          
          await CloudWatchMetrics.publishMsMetric(
            this.getMetricName('TimeToReceiveIce'),
            this.config.channelName,
            timeToReceiveIce
          );
        }
      }
      
      // Track first ICE candidate sent to remote
      if (text.includes('[VIEWER] Sending ICE candidate to remote') && !this.hasSentFirstIceCandidate) {
        this.firstIceCandidateSentTime = Date.now();
        this.hasSentFirstIceCandidate = true;
        log('First ICE candidate sent timestamp captured');
        
        // Calculate first-ice-received-to-first-ice-sent metric
        if (this.firstIceCandidateReceivedTime && this.firstIceCandidateSentTime) {
          const firstIceReceivedToSentTime = this.firstIceCandidateSentTime - this.firstIceCandidateReceivedTime;
          log(`First ICE Received to First ICE Sent time: ${firstIceReceivedToSentTime}ms`);
          
          await CloudWatchMetrics.publishMsMetric(
            this.getMetricName('FirstIceReceivedToFirstIceSentTime'),
            this.config.channelName,
            firstIceReceivedToSentTime
          );
        }

        // Calculate Join API call to first ICE candidate sent
        if (this.joinSSCallTime && this.firstIceCandidateSentTime) {
          const timeToSendIce = this.firstIceCandidateSentTime - this.joinSSCallTime;
          log(`TimeToSendIce (Join API to first ICE sent): ${timeToSendIce}ms`);
          
          await CloudWatchMetrics.publishMsMetric(
            this.getMetricName('TimeToSendIce'),
            this.config.channelName,
            timeToSendIce
          );
        }
      }
      
      // Track specific ICE candidate types (host, srflx, relay)
      const candidateType = this.extractIceCandidateType(text);
      if (candidateType && this.answerSentTime) {
        const currentTime = Date.now();
        
        if (candidateType === 'host' && !this.hasGeneratedHostCandidate) {
          this.firstHostCandidateTime = currentTime;
          this.hasGeneratedHostCandidate = true;
          const timeToHostCandidate = currentTime - this.answerSentTime;
          log(`First HOST candidate generated: ${timeToHostCandidate}ms after answer sent`);
          
          await CloudWatchMetrics.publishMsMetric(
            this.getMetricName('TimeToFirstHostCandidate'),
            this.config.channelName,
            timeToHostCandidate
          );
        }
        
        if (candidateType === 'srflx' && !this.hasGeneratedSrflxCandidate) {
          this.firstSrflxCandidateTime = currentTime;
          this.hasGeneratedSrflxCandidate = true;
          const timeToSrflxCandidate = currentTime - this.answerSentTime;
          log(`First SRFLX candidate generated: ${timeToSrflxCandidate}ms after answer sent`);
          
          await CloudWatchMetrics.publishMsMetric(
            this.getMetricName('TimeToFirstSrflxCandidate'),
            this.config.channelName,
            timeToSrflxCandidate
          );
        }
        
        if (candidateType === 'relay' && !this.hasGeneratedRelayCandidate) {
          this.firstRelayCandidateTime = currentTime;
          this.hasGeneratedRelayCandidate = true;
          const timeToRelayCandidate = currentTime - this.answerSentTime;
          log(`First RELAY candidate generated: ${timeToRelayCandidate}ms after answer sent`);
          
          await CloudWatchMetrics.publishMsMetric(
            this.getMetricName('TimeToFirstRelayCandidate'),
            this.config.channelName,
            timeToRelayCandidate
          );
        }
      }
      
      // Track when all ICE candidates are generated
      if (text.includes('[VIEWER] All ICE candidates have been generated for remote')) {
        this.allIceCandidatesGeneratedTime = Date.now();
        log('All ICE candidates generated timestamp captured');
        
        // Calculate first-ice-sent-to-all-ice-generated metric
        if (this.firstIceCandidateSentTime && this.allIceCandidatesGeneratedTime) {
          const firstIceSentToAllGeneratedTime = this.allIceCandidatesGeneratedTime - this.firstIceCandidateSentTime;
          log(`First ICE Sent to All ICE Generated time: ${firstIceSentToAllGeneratedTime}ms`);
          
          await CloudWatchMetrics.publishMsMetric(
            this.getMetricName('FirstIceSentToAllIceGeneratedTime'),
            this.config.channelName,
            firstIceSentToAllGeneratedTime
          );
        }
      }
      
      // Track peer connection establishment
      if (text.includes('[VIEWER] Connection to peer successful!')) {
        this.peerConnectionEstablishedTime = Date.now();
        this.peerConnectionEstablished = true;
        this.lastPeerConnectionState = 'connected';
        this.successfulConnections++;
        log(`Peer connection established timestamp captured (successful connections: ${this.successfulConnections}/${this.connectionAttempts})`);

        // Push PeerConnectionAvailability = 1 (ICE candidate pair selected, connection established)
        log('Peer connection to media server succeeded — pushing PeerConnectionAvailability = 1');
        await CloudWatchMetrics.publishCountMetric(
          this.getMetricName('PeerConnectionAvailability'),
          this.config.channelName,
          1
        );
        
        // Calculate all-ice-generated-to-connection-established metric
        if (this.allIceCandidatesGeneratedTime && this.peerConnectionEstablishedTime) {
          const allIceToConnectionTime = this.peerConnectionEstablishedTime - this.allIceCandidatesGeneratedTime;
          log(`All ICE Generated to Connection Established time: ${allIceToConnectionTime}ms`);
          
          await CloudWatchMetrics.publishMsMetric(
            this.getMetricName('AllIceGeneratedToConnectionEstablishedTime'),
            this.config.channelName,
            allIceToConnectionTime
          );
        }
        
        // Calculate total connection establishment time (offer to peer connection)
        if (this.offerReceivedTime && this.peerConnectionEstablishedTime) {
          const totalConnectionTime = this.peerConnectionEstablishedTime - this.offerReceivedTime;
          log(`Total Connection Establishment time (Offer to Peer Connection): ${totalConnectionTime}ms`);
          
          await CloudWatchMetrics.publishMsMetric(
            this.getMetricName('TotalConnectionEstablishmentTime'),
            this.config.channelName,
            totalConnectionTime
          );
        }

        // Calculate Join API call to peer connection established
        if (this.joinSSCallTime && this.peerConnectionEstablishedTime) {
          const timeToPeerConnection = this.peerConnectionEstablishedTime - this.joinSSCallTime;
          log(`TimeToPeerConnection (Join API to peer connection): ${timeToPeerConnection}ms`);
          
          await CloudWatchMetrics.publishMsMetric(
            this.getMetricName('TimeToPeerConnection'),
            this.config.channelName,
            timeToPeerConnection
          );
        }
      }
      
      // Track WebRTC connection retries and peer connection failure (30s timeout)
      if (text.includes('[VIEWER] Connection failed after 30 seconds, will enter retry.')) {
        this.webrtcRetryCount++;
        this.hadWebRTCRetries = true;
        log(`WebRTC connection retry detected! Total retries: ${this.webrtcRetryCount}`);

        // Push PeerConnectionAvailability = 0 (peer connection stuck in "connecting", timed out)
        log('Peer connection timed out after 30s — pushing PeerConnectionAvailability = 0');
        await CloudWatchMetrics.publishCountMetric(
          this.getMetricName('PeerConnectionAvailability'),
          this.config.channelName,
          0
        );

        // Also push ViewerStreamingAvailability = 0 on connection timeout
        log('[Canary] Connection timed out — pushing ViewerStreamingAvailability = 0');
        await CloudWatchMetrics.publishCountMetric(
          this.getMetricName('ViewerStreamingAvailability'),
          this.config.channelName,
          0
        );
      }

      // Track peer connection state explicitly transitioning to "failed" (ICE connectivity check failed)
      // This is mutually exclusive with the 30s timeout above — covers the case where ICE fails outright
      if (text.includes('[VIEWER] PeerConnection state: failed')) {
        // Unexpected disconnect = connected → failed (the only transition we care about)
        if (this.lastPeerConnectionState === 'connected') {
          this.unexpectedDisconnectCount++;
          log(`Unexpected disconnect detected (connected → failed)! Count: ${this.unexpectedDisconnectCount}`);
          await CloudWatchMetrics.publishCountMetric(
            this.getMetricName('UnexpectedDisconnect'),
            this.config.channelName,
            1
          );
        } else {
          // connecting → failed (initial connection failure)
          log('Peer connection state transitioned to FAILED (never connected) — pushing PeerConnectionAvailability = 0');
          await CloudWatchMetrics.publishCountMetric(
            this.getMetricName('PeerConnectionAvailability'),
            this.config.channelName,
            0
          );
        }

        this.lastPeerConnectionState = 'failed';

        // Also push ViewerStreamingAvailability = 0 immediately on failure
        log('[Canary] Peer connection FAILED — pushing ViewerStreamingAvailability = 0');
        await CloudWatchMetrics.publishCountMetric(
          this.getMetricName('ViewerStreamingAvailability'),
          this.config.channelName,
          0
        );
      }

      // Note: 'disconnected' state is intentionally NOT tracked as an unexpected disconnect.
      // The viewer's printPeerConnectionStateInfo only handles 'connected' and 'failed' —
      // 'disconnected' falls through without triggering onPeerConnectionFailed or any
      // reconnect logic. It's a transient ICE state that often resolves on its own.

      // Track viewer reconnect attempts — the master calls onPeerConnectionFailed which
      // logs "[VIEWER] Reconnecting..." before calling connectToMediaServer again.
      if (text.includes('[VIEWER] Reconnecting...')) {
        this.viewerReconnectCount++;
        this.connectionAttempts++;
        this.lastPeerConnectionState = 'connecting';
        log(`Viewer reconnect attempt detected! Count: ${this.viewerReconnectCount}, total attempts: ${this.connectionAttempts}`);

        // The old MediaStream's tracks are dead, so the MediaRecorder bound to it has
        // stopped (or is about to). Finalize the current segment before re-arming
        // first-frame detection. stopRecording is serialized with startRecording,
        // so this also waits for a start that was already in flight.
        try {
          await this.stopRecording(page);
          log(`Recording segment finalized on reconnect (${this.recordingSegments.length} segment(s) so far)`);
        } catch (err) {
          log(`Failed to finalize recording segment on reconnect: ${err.message}`);
        }
        this.framesReceived = false;
      }
      
      // Detect storage session join error (single failure or retry failure)
      if (text.includes('[VIEWER] Error joining storage session as viewer')) {
        log('Storage session join error detected!');
        this.storageSessionJoinFailed = true;
        this.storageSessionJoined = false;
      }
      
      // Detect storage session join failure after all retries exhausted
      if (text.includes('Stopping the application after 5 failed attempts to connect to the storage session')) {
        log('Storage session join FAILED after 5 retry attempts!');
        this.storageSessionJoinFailed = true;
        this.storageSessionJoined = false;
      }
      
      // Detect viewer disconnection (signals end of failed session)
      if (text.includes('[VIEWER] Stopping VIEWER connection') || 
          text.includes('[VIEWER] Disconnected from signaling channel')) {
        log('Viewer disconnection detected!');
        this.viewerDisconnected = true;
      }
      
      if (text.includes('Successfully joined the storage session')) {
        log('Storage session joined - ready to monitor frames!');
        this.storageSessionJoined = true;
        
        if (this.config.saveScreenshots) {
          await page.screenshot({ path: `storage-session-active-${Date.now()}.png` });
          log('Screenshot saved!');
        }
        this.screenshotTaken = true;
        
        const joinTime = Date.now() - this.sessionStartTime;
        await CloudWatchMetrics.publishMsMetric(
          this.getMetricName('JoinSSAsViewerTime'),
          this.config.channelName,
          joinTime
        );

        // Publish JoinSSCallToSessionJoined metric — time from calling
        // JoinStorageSessionAsViewer to successfully joining the storage session
        if (this.joinSSCallTime) {
          const joinSSCallToSessionJoined = Date.now() - this.joinSSCallTime;
          log(`JoinSSCallToSessionJoined time: ${joinSSCallToSessionJoined}ms`);
          await CloudWatchMetrics.publishMsMetric(
            this.getMetricName('JoinSSCallToSessionJoined'),
            this.config.channelName,
            joinSSCallToSessionJoined
          );
        }
      }
    });
  }

  validateEnvironment() {
    if (!process.env.AWS_ACCESS_KEY_ID) {
      throw new Error('AWS_ACCESS_KEY_ID environment variable not set');
    }
  }

  buildTestUrl() {
    const sendAudio = process.env.VIEWER_SEND_AUDIO === 'true' ? 'true' : (this.config.sendAudio || 'false');
    const params = new URLSearchParams({
      channelName: this.config.channelName,
      region: this.config.region || 'us-west-2',
      accessKeyId: process.env.AWS_ACCESS_KEY_ID,
      secretAccessKey: process.env.AWS_SECRET_ACCESS_KEY,
      sessionToken: process.env.AWS_SESSION_TOKEN || '',
      sendVideo: this.config.sendVideo || 'false',
      sendAudio: sendAudio,
      useTrickleICE: 'true',
      endpoint: this.config.endpoint || '',
    });
    
    // Add forceTURN parameter if configured
    if (this.config.forceTURN === true) {
      params.set('forceTURN', 'true');
    }
    
    const defaultUrl = 'https://awslabs.github.io/amazon-kinesis-video-streams-webrtc-sdk-js/examples/index.html';
    const baseUrl = process.env.JS_PAGE_URL || defaultUrl;
    return `${baseUrl}?${params}`;
  }

  async initializePage(page) {
    const url = this.buildTestUrl();
    log(`Opening URL: ${url}`);
    
    await page.goto(url);
    await page.evaluate(() => {
      document.querySelector('#ingest-media-manual-on').setAttribute('data-selected', 'true');
    });
    
    log('Page loaded, checking JS SDK version...');
    const sdkVersion = await page.evaluate(() => {
      try { return typeof KVSWebRTC !== 'undefined' ? KVSWebRTC.VERSION : 'unknown'; }
      catch (e) { return 'error: ' + e.message; }
    });
    log(`JS SDK version: ${sdkVersion}`);

    log('Clicking viewer button...');
    await page.click('#viewer-button');
  }

  async waitForViewerStart(page) {
    log('Waiting for viewer to start...');
    const startTimeout = 60000;
    const startTime = Date.now();
    
    while ((Date.now() - startTime) < startTimeout) {
      const status = await page.evaluate(() => {
        const m = typeof master !== 'undefined' ? master : window.master;
        return {
          viewerExists: !!(m),
          connectionState: m?.peerByClientId ? 
            Object.values(m.peerByClientId)[0]?.getPeerConnection?.()?.iceConnectionState : undefined,
          signalingState: m?.peerByClientId ?
            Object.values(m.peerByClientId)[0]?.getPeerConnection?.()?.signalingState : undefined,
          error: m?.error
        };
      });
      
      if (status.viewerExists && !status.error) {
        log('Viewer started successfully!');
        log(`Connection state: ${status.connectionState}`);
        log(`Signaling state: ${status.signalingState}`);
        return true;
      }
      
      if (status.error) {
        throw new Error(`Viewer error: ${status.error}`);
      }
      
      await new Promise(resolve => setTimeout(resolve, 1000));
    }
    
    throw new Error('Viewer failed to start within 60 seconds');
  }

  async waitForStorageSessionOrFailure() {
    log('Waiting for storage session to be joined or failure...');
    
    // Wait until either:
    // 1. Storage session is successfully joined
    // 2. Storage session join failed AND viewer disconnected (failure complete)
    // 3. Hard timeout reached
    const hardTimeout = this.config.duration * 1000;
    
    while ((Date.now() - this.sessionStartTime) < hardTimeout) {
      // Success case: storage session joined
      if (this.storageSessionJoined) {
        log('Storage session joined successfully!');
        return { success: true };
      }
      
      // Failure case: join failed and viewer disconnected
      if (this.storageSessionJoinFailed && this.viewerDisconnected) {
        log('Storage session join failed and viewer disconnected - failure complete');
        return { success: false, reason: 'join_failed' };
      }
      
      await new Promise(resolve => setTimeout(resolve, 1000));
    }
    
    // Timeout reached without success or complete failure
    log('Timeout reached waiting for storage session');
    return { success: false, reason: 'timeout' };
  }

  async getFrameStats(page) {
    return await page.evaluate(() => {
      const m = typeof master !== 'undefined' ? master : window.master;
      const masterExists = !!(m);
      const remoteViewElements = document.querySelectorAll('.remote-view');
      
      let hasActiveVideo = false;
      let activeVideoTrackId = null;
      let activeVideoStreamId = null;
      let activeVideoTrackIds = [];
      let videoInfo = [];
      
      remoteViewElements.forEach((video) => {
        const videoTrack = video.srcObject?.getVideoTracks?.()
          .find((track) => track.readyState === 'live');
        const isActive = !!videoTrack && video.readyState >= 2 &&
          video.videoWidth > 0 && video.videoHeight > 0;
        if (isActive) {
          activeVideoTrackIds.push(videoTrack.id);
        }
        if (isActive && !hasActiveVideo) {
          hasActiveVideo = true;
          activeVideoTrackId = videoTrack.id;
          activeVideoStreamId = video.srcObject.id;
        }
        if (video.srcObject) {
          videoInfo.push({
            videoWidth: video.videoWidth,
            videoHeight: video.videoHeight,
            readyState: video.readyState,
            streamId: video.srcObject.id,
            videoTrackId: videoTrack?.id || null,
            videoTrackState: videoTrack?.readyState || null,
          });
        }
      });
      
      let storageSessionActive = false;
      let signalingConnected = false;
      
      if (m) {
        const sigClient = m.channelHelper?.getSignalingClient?.();
        signalingConnected = sigClient?.readyState === 1;
        storageSessionActive = !!(signalingConnected && Object.keys(m.peerByClientId || {}).length > 0);
      }
      
      return {
        viewerExists: masterExists,
        storageSessionActive,
        signalingConnected,
        connectionState: signalingConnected ? 'connected' : 'disconnected',
        hasActiveVideo,
        activeVideoTrackId,
        activeVideoStreamId,
        activeVideoTrackIds,
        remoteViewCount: remoteViewElements.length,
        videoInfo,
        timestamp: Date.now()
      };
    });
  }

  /**
   * Collect inbound-rtp stats from the viewer's RTCPeerConnection via getStats().
   * Returns { packetsReceived, packetsLost, framesDecoded, framesDropped, jitter }
   * or null if the peer connection is not available.
   */
  async getRTCStats(page) {
    return await page.evaluate(async () => {
      // The KVS JS SDK example page stores peer connections in master.peerByClientId
      // regardless of whether it's running as master or viewer role.
      // master is declared with `let` so it may not be on `window`.
      const m = typeof master !== 'undefined' ? master : window.master;
      const peerMap = m?.peerByClientId;
      if (!peerMap) return { debug: `no master.peerByClientId (master exists: ${!!m})` };

      const clientIds = Object.keys(peerMap);
      if (clientIds.length === 0) return { debug: 'peerByClientId is empty' };

      const peer = peerMap[clientIds[0]];
      const pc = typeof peer.getPeerConnection === 'function' ? peer.getPeerConnection() : peer;
      if (!pc || typeof pc.getStats !== 'function') {
        return { debug: `peer found but no getStats. peer keys: [${Object.keys(peer).slice(0, 20)}]` };
      }

      const report = await pc.getStats();
      const result = { video: null, audio: null, roundTripTime: null, remoteInboundRtt: null, selectedCandidatePair: null, outboundAudio: null, outboundVideo: null };
      report.forEach(stat => {
        // remote-inbound-rtp carries the RTCP Receiver Report the remote sends about the stream
        // the viewer is SENDING (e.g. AO/mixed-viewer audio). roundTripTime is the RR-based RTT.
        // Empty for video-only viewers (nothing sent), hence gated on roundTripTimeMeasurements.
        if (stat.type === 'remote-inbound-rtp') {
          const candidate = {
            roundTripTime: (typeof stat.roundTripTime === 'number') ? stat.roundTripTime : null,
            roundTripTimeMeasurements: stat.roundTripTimeMeasurements || 0,
            kind: stat.kind,
          };
          const current = result.remoteInboundRtt;
          if (!current ||
              candidate.roundTripTimeMeasurements > current.roundTripTimeMeasurements ||
              (candidate.roundTripTimeMeasurements === current.roundTripTimeMeasurements &&
               candidate.kind === 'audio' && current.kind !== 'audio')) {
            result.remoteInboundRtt = candidate;
          }
          return;
        }
        if (stat.type === 'candidate-pair' && stat.nominated) {
          result.roundTripTime = stat.currentRoundTripTime || 0;
          // Find the local and remote candidate details
          const localCandidate = report.get(stat.localCandidateId);
          const remoteCandidate = report.get(stat.remoteCandidateId);
          result.selectedCandidatePair = {
            local: localCandidate ? {
              address: localCandidate.address || localCandidate.ip,
              port: localCandidate.port,
              protocol: localCandidate.protocol,
              candidateType: localCandidate.candidateType,
            } : null,
            remote: remoteCandidate ? {
              address: remoteCandidate.address || remoteCandidate.ip,
              port: remoteCandidate.port,
              protocol: remoteCandidate.protocol,
              candidateType: remoteCandidate.candidateType,
            } : null,
          };
        }
        if (stat.type === 'outbound-rtp') {
          const outEntry = {
            packetsSent: stat.packetsSent || 0,
            bytesSent: stat.bytesSent || 0,
            retransmittedPacketsSent: stat.retransmittedPacketsSent || 0,
            retransmittedBytesSent: stat.retransmittedBytesSent || 0,
            nackCount: stat.nackCount || 0,
          };
          if (stat.kind === 'audio') result.outboundAudio = outEntry;
          else if (stat.kind === 'video') result.outboundVideo = outEntry;
          return;
        }
        if (stat.type !== 'inbound-rtp') return;
        const entry = {
          packetsReceived: stat.packetsReceived || 0,
          packetsLost: stat.packetsLost || 0,
          bytesReceived: stat.bytesReceived || 0,
          jitter: stat.jitter || 0,
          framesDecoded: stat.framesDecoded || 0,
          framesDropped: stat.framesDropped || 0,
          framesPerSecond: stat.framesPerSecond || 0,
          nackCount: stat.nackCount || 0,
          pliCount: stat.pliCount || 0,
          jitterBufferDelay: stat.jitterBufferDelay || 0,
          jitterBufferEmittedCount: stat.jitterBufferEmittedCount || 0,
          totalDecodeTime: stat.totalDecodeTime || 0,
        };
        if (stat.kind === 'video') result.video = entry;
        else if (stat.kind === 'audio') result.audio = entry;
      });
      return result;
    }).catch((err) => {
      log(`getRTCStats error: ${err.message}`);
      return null;
    });
  }

  async captureVideoFrame(page, expectedVideoTrackId = null) {
    return await page.evaluate((trackId) => {
      const remoteVideo = Array.from(document.querySelectorAll('.remote-view')).find((video) => {
        const videoTrack = video.srcObject?.getVideoTracks?.()
          .find((track) => track.readyState === 'live');
        return videoTrack && (!trackId || videoTrack.id === trackId) &&
          video.videoWidth > 0 && video.videoHeight > 0;
      });
      if (remoteVideo) {
        const canvas = document.createElement('canvas');
        canvas.width = remoteVideo.videoWidth;
        canvas.height = remoteVideo.videoHeight;
        const ctx = canvas.getContext('2d');
        ctx.drawImage(remoteVideo, 0, 0);
        return {
          dataURL: canvas.toDataURL('image/png'),
          width: canvas.width,
          height: canvas.height
        };
      }
      return null;
    }, expectedVideoTrackId);
  }

  enqueueRecordingOperation(operation) {
    const result = this.recordingOperation.then(operation);
    // Keep the queue usable after a failed operation while returning the original
    // rejection to the caller that owns that operation.
    this.recordingOperation = result.catch(() => {});
    return result;
  }

  async writeRecordingChunk(segmentId, bytes) {
    const segment = this.recordingSegmentsById.get(segmentId);
    if (!segment) {
      throw new Error(`Recording segment ${segmentId} is no longer writable`);
    }
    await new Promise((resolve, reject) => {
      segment.stream.write(Buffer.from(bytes), (error) => {
        if (error) reject(error);
        else resolve();
      });
    });
  }

  async closeRecordingStream(segment) {
    if (!segment?.stream || segment.stream.destroyed) return;
    await new Promise((resolve, reject) => {
      const onError = (error) => {
        segment.stream.off('error', onError);
        reject(error);
      };
      segment.stream.once('error', onError);
      segment.stream.end(() => {
        segment.stream.off('error', onError);
        resolve();
      });
    });
  }

  async discardRecordingSegment(segment) {
    this.recordingSegmentsById.delete(segment.id);
    if (this.activeRecordingSegment === segment) {
      this.activeRecordingSegment = null;
      this.recordingFilePath = null;
      this.recordingWriteStream = null;
      this.isRecording = false;
    }
    try {
      await this.closeRecordingStream(segment);
    } finally {
      if (fs.existsSync(segment.path)) fs.unlinkSync(segment.path);
    }
  }

  async startRecording(page, expectedVideoTrackId = null) {
    return this.enqueueRecordingOperation(
      () => this.startRecordingInternal(page, expectedVideoTrackId));
  }

  async startRecordingInternal(page, expectedVideoTrackId) {
    if (this.isRecording) {
      if (this.activeRecordingSegment?.videoTrackId === expectedVideoTrackId) {
        return true;
      }
      log(`Video track changed from ${this.activeRecordingSegment?.videoTrackId || 'unknown'} to ${expectedVideoTrackId}; rotating recording segment`);
      await this.stopRecordingInternal(page);
    }

    // exposeFunction can only be called once per page. The segment ID makes the
    // sink immutable: a late chunk can never be redirected to a newer segment.
    if (!this._chunkSinkExposed) {
      await page.exposeFunction('_saveVideoChunk', async (segmentId, bytes) => {
        await this.writeRecordingChunk(segmentId, bytes);
      });
      this._chunkSinkExposed = true;
    }

    const recordingInfo = await page.evaluate((trackId) => {
      const remoteVideo = Array.from(document.querySelectorAll('.remote-view')).find((video) => {
        const videoTrack = video.srcObject?.getVideoTracks?.()
          .find((track) => track.readyState === 'live');
        return videoTrack && (!trackId || videoTrack.id === trackId) &&
          video.videoWidth > 0 && video.videoHeight > 0;
      });
      if (!remoteVideo) {
        console.log('No live remote video stream available for recording');
        return null;
      }

      const candidates = [
        'video/mp4; codecs=avc1',
        'video/mp4',
        'video/webm; codecs=vp8',
        'video/webm'
      ];
      const mimeType = candidates.find((mime) => MediaRecorder.isTypeSupported(mime));
      if (!mimeType) {
        console.log('No supported MIME type found for MediaRecorder');
        return null;
      }

      const videoTrack = remoteVideo.srcObject.getVideoTracks()
        .find((track) => track.readyState === 'live');
      return { mimeType, videoTrackId: videoTrack.id };
    }, expectedVideoTrackId);

    if (!recordingInfo) {
      log('Failed to start recording — no supported MIME type or no live stream');
      return false;
    }

    const recordingsDir = 'recordings';
    if (!fs.existsSync(recordingsDir)) fs.mkdirSync(recordingsDir, { recursive: true });

    const segmentId = this.nextRecordingSegmentId++;
    const extension = recordingInfo.mimeType.startsWith('video/webm') ? 'webm' : 'mp4';
    const recordingPath = `${recordingsDir}/viewer-${Date.now()}-${segmentId}.${extension}`;
    const segment = {
      id: segmentId,
      path: recordingPath,
      stream: fs.createWriteStream(recordingPath),
      videoTrackId: recordingInfo.videoTrackId,
    };
    this.recordingSegmentsById.set(segmentId, segment);
    this.activeRecordingSegment = segment;
    this.recordingFilePath = recordingPath;
    this.recordingWriteStream = segment.stream;

    try {
      const started = await page.evaluate(({ mimeType, segmentId: id, videoTrackId }) => {
        const remoteVideo = Array.from(document.querySelectorAll('.remote-view')).find((video) => {
          const videoTrack = video.srcObject?.getVideoTracks?.()
            .find((track) => track.readyState === 'live');
          return videoTrack?.id === videoTrackId;
        });
        if (!remoteVideo) return false;

        const recorder = new MediaRecorder(remoteVideo.srcObject, { mimeType });
        recorder._chunkWriteChain = Promise.resolve();
        recorder.ondataavailable = (event) => {
          if (!event.data || event.data.size === 0) return;
          // Update the chain synchronously so the stop event always sees the final
          // dataavailable event, then convert and transfer the chunk in order.
          recorder._chunkWriteChain = recorder._chunkWriteChain.then(async () => {
            const arrayBuffer = await event.data.arrayBuffer();
            const bytes = Array.from(new Uint8Array(arrayBuffer));
            await window._saveVideoChunk(id, bytes);
          });
        };
        recorder.onstop = () => console.log('MediaRecorder stopped');
        window._mediaRecorder = recorder;
        recorder.start(1000);
        console.log(`MediaRecorder started with MIME type: ${mimeType}`);
        return true;
      }, {
        mimeType: recordingInfo.mimeType,
        segmentId,
        videoTrackId: recordingInfo.videoTrackId,
      });

      if (!started) {
        await this.discardRecordingSegment(segment);
        log('Failed to start recording — the selected video track was replaced');
        return false;
      }

      this.isRecording = true;
      this.lastRecordedVideoTrackId = recordingInfo.videoTrackId;
      log(`Recording started: ${recordingPath} (${recordingInfo.mimeType}, track=${recordingInfo.videoTrackId})`);
      return true;
    } catch (error) {
      await this.discardRecordingSegment(segment);
      throw error;
    }
  }

  async stopRecording(page) {
    try {
      return await this.enqueueRecordingOperation(() => this.stopRecordingInternal(page));
    } catch (error) {
      this.recordingFinalizationFailed = true;
      throw error;
    }
  }

  async stopRecordingInternal(page) {
    const segment = this.activeRecordingSegment;
    if (!segment) return false;
    this.isRecording = false;

    try {
      // The browser waits for the stop event and for every queued bridge write.
      // Only then is it safe to close the Node stream and expose the segment to
      // verification.
      await page.evaluate(async () => {
        const recorder = window._mediaRecorder;
        if (!recorder) return;
        if (recorder.state !== 'inactive') {
          await new Promise((resolve) => {
            recorder.addEventListener('stop', resolve, { once: true });
            recorder.stop();
          });
        }
        await recorder._chunkWriteChain;
        window._mediaRecorder = null;
      });
    } catch (error) {
      this.recordingFinalizationFailed = true;
      log(`Error stopping MediaRecorder or draining chunks: ${error.message}`);
    }

    try {
      await this.closeRecordingStream(segment);
    } catch (error) {
      this.recordingFinalizationFailed = true;
      if (!segment.stream.destroyed) segment.stream.destroy();
      log(`Error closing recording segment ${segment.id}: ${error.message}`);
    } finally {
      this.recordingSegmentsById.delete(segment.id);
      if (this.activeRecordingSegment === segment) {
        this.activeRecordingSegment = null;
        this.recordingFilePath = null;
        this.recordingWriteStream = null;
      }
    }

    const hasContent = fs.existsSync(segment.path) && fs.statSync(segment.path).size > 0;
    if (hasContent) {
      if (!this.recordingSegments.includes(segment.path)) {
        this.recordingSegments.push(segment.path);
      }
      log(`Recording saved: ${segment.path}`);
    } else {
      if (fs.existsSync(segment.path)) fs.unlinkSync(segment.path);
      log(`Recording segment ${segment.id} contained no data and was discarded`);
    }
    return hasContent;
  }

  async publishViewerStorageUnavailable(reason) {
    log(`${reason}, pushing ViewerStorageAvailability=0`);
    await CloudWatchMetrics.publishCountMetric(
      this.getMetricName('ViewerStorageAvailability'),
      this.config.channelName,
      0
    );
  }

  async runVideoVerification() {
    if (!this.usesDiskMediaSource()) {
      log(`Skipping sample-frame video verification for GStreamer media source '${process.env.CANARY_MEDIA_SOURCE}'`);
      return;
    }

    // A recorder finalization error means at least one segment may be partial or
    // omitted. Never let the remaining files produce a healthy session verdict.
    if (this.recordingFinalizationFailed) {
      await this.publishViewerStorageUnavailable(
        'A recording segment failed to finalize completely');
      for (const segment of this.recordingSegments) {
        log(`Partial viewer recording preserved at: ${segment}`);
      }
      return;
    }

    // Only finalized, non-empty segments enter the verifier. stopRecording waits
    // for every browser-to-Node chunk write and for the file stream to finish
    // before adding a path to this list.
    const existing = this.recordingSegments.filter((recordingPath) =>
      fs.existsSync(recordingPath) && fs.statSync(recordingPath).size > 0);
    if (existing.length !== this.recordingSegments.length) {
      await this.publishViewerStorageUnavailable('A finalized recording segment is missing or empty');
      return;
    }
    if (existing.length === 0) {
      await this.publishViewerStorageUnavailable('No recording available for video verification');
      return;
    }
    if (existing.length > 1) {
      log(`Verifying ${existing.length} recording segments as one logical session: ${existing.join(', ')}`);
    }

    const scriptDir = path.dirname(process.argv[1] || __filename);
    const verifyScript = path.join(scriptDir, 'video-verification', 'verify.py');
    const sourceFrames = process.env.VIDEO_VERIFY_SOURCE_FRAMES ||
      path.join(scriptDir, '..', 'assets', 'h264SampleFrames');

    if (!fs.existsSync(verifyScript)) {
      await this.publishViewerStorageUnavailable('verify.py not found');
      return;
    }

    // Prefer the venv Python if available (PEP 668 blocks system-wide pip on modern Ubuntu).
    const venvPython = path.join(process.env.HOME || '', '.venv', 'video-verify', 'bin', 'python3');
    if (!fs.existsSync(venvPython)) {
      await this.publishViewerStorageUnavailable(
        `Video verification venv not found at ${venvPython} — run setup-storage-viewer.sh first`);
      return;
    }

    let results;
    try {
      log('Running video verification...');
      const args = [
        verifyScript,
        '--recording',
        ...existing,
        '--source-frames',
        sourceFrames,
        '--json',
      ];
      const output = execFileSync(venvPython, args, {
        encoding: 'utf-8',
        timeout: 600000,
      });
      results = JSON.parse(output.trim());
    } catch (error) {
      await this.publishViewerStorageUnavailable(`Video verification failed: ${error.message}`);
      return;
    }

    log(`Video verification results: availability=${results.storage_availability}, avg SSIM=${results.avg_ssim}, min SSIM=${results.min_ssim}, max SSIM=${results.max_ssim}, compared=${results.frames_compared}, segments=${results.segments}`);

    await CloudWatchMetrics.publishCountMetric(
      this.getMetricName('ViewerStorageAvailability'),
      this.config.channelName,
      results.storage_availability
    );

    if (results.avg_ssim !== undefined) {
      await CloudWatchMetrics.publishPercentageMetric(
        this.getMetricName('ViewerSSIMAvg'),
        this.config.channelName,
        results.avg_ssim * 100
      );
      await CloudWatchMetrics.publishPercentageMetric(
        this.getMetricName('ViewerSSIMMin'),
        this.config.channelName,
        results.min_ssim * 100
      );
      await CloudWatchMetrics.publishPercentageMetric(
        this.getMetricName('ViewerSSIMMax'),
        this.config.channelName,
        results.max_ssim * 100
      );
    }

    for (const segment of existing) {
      log(`Viewer recording preserved at: ${segment}`);
    }
  }

  async handleVideoDetection(page, videoTrackId) {
    log(`SUCCESS: Active video detected (track=${videoTrackId})!`);
    
    const frameData = await this.captureVideoFrame(page, videoTrackId);
    if (!frameData) {
      log(`Video track ${videoTrackId} was replaced before frame capture; retrying detection`);
      return;
    }
      
    log(`First frame detected: ${frameData.width}x${frameData.height}`);
    if (this.config.saveFrames) {
      if (!fs.existsSync('frames')) fs.mkdirSync('frames');
      const base64Data = frameData.dataURL.replace(/^data:image\/png;base64,/, '');
      fs.writeFileSync(`frames/first-frame-${Date.now()}.png`, base64Data, 'base64');
      log('First frame saved!');
    }
    
    // This handler re-fires after a reconnect (framesReceived is re-armed) so that
    // recording restarts on the new stream. The first-frame latency metrics must only
    // be pushed once per run: TimeToFirstFrame is measured from sessionStartTime,
    // which is never reset, so a re-push after a reconnect would inject an inflated
    // datapoint into the metric.
    if (!this.firstFrameMetricsPushed) {
      this.firstFrameMetricsPushed = true;

      const frameDetectionTime = Date.now() - this.sessionStartTime;
      await CloudWatchMetrics.publishMsMetric(
        this.getMetricName('TimeToFirstFrame'),
        this.config.channelName,
        frameDetectionTime
      );

      // Calculate Join API call to first frame received
      if (this.joinSSCallTime) {
        const joinToFirstFrame = Date.now() - this.joinSSCallTime;
        log(`TimeToFirstFrame from Join API: ${joinToFirstFrame}ms`);

        await CloudWatchMetrics.publishMsMetric(
          this.getMetricName('JoinSSToFirstFrame'),
          this.config.channelName,
          joinToFirstFrame
        );
      }
    }
    
    this.everReceivedFrames = true;

    if (!this.usesDiskMediaSource()) {
      this.framesReceived = true;
      this.lastRecordedVideoTrackId = videoTrackId;
      log(`Skipping MediaRecorder for GStreamer media source '${process.env.CANARY_MEDIA_SOURCE}'`);
      return;
    }

    // Start recording the exact live video track that triggered detection. If the
    // SDK replaced it between detection and recorder creation, leave detection
    // re-armed so the monitor loop can retry with the replacement track.
    const recordingStarted = await this.startRecording(page, videoTrackId);
    this.framesReceived = recordingStarted;
  }

  async monitorConnection(page) {
    log('Storage session joined! Now monitoring connection state...');
    
    // Start timer immediately since we already joined the storage session
    this.timerStarted = true;
    const monitorDurationMs = 156000; // 2 min 36 sec
    log(`Storage session joined, monitoring connection for ${monitorDurationMs / 1000} seconds...`);
    setTimeout(() => {
      this.testCompleted = true;
    }, monitorDurationMs);
    
    let lastStatusLog = 0;
    const statusLogInterval = 10000;
    
    // ViewerStreamingAvailability heartbeat — push every 20 seconds
    let lastAvailabilityPush = Date.now();
    const availabilityInterval = 20000;
    
    // Periodic RTP metrics — push every 60 seconds
    let lastPeriodicMetricsPush = Date.now();
    const periodicMetricsInterval = 60000;
    let prevRTCStats = null;
    let prevRTCStatsTime = null;

    // Active-viewers-per-session heartbeat — push every 60 seconds on a fixed schedule.
    // Emitted to a SHARED metric name (no per-viewer suffix) under the channel dimension, so a
    // CloudWatch SUM over a 1-minute period across all viewers of the session yields the count of
    // viewers still active that minute. Each active viewer contributes exactly 1 per minute.
    let nextActiveViewerPush = Date.now() + 60000;
    const activeViewerInterval = 60000;

    // Track RTCStats snapshots for final packet loss calculation
    this.firstRTCStats = null;
    this.lastRTCStats = null;
    
    while (!this.testCompleted) {
      const frameStats = await this.getFrameStats(page);
      
      const unrecordedVideoTrackId = (frameStats.activeVideoTrackIds || [])
        .find((trackId) => trackId !== this.lastRecordedVideoTrackId);
      if (unrecordedVideoTrackId && (!this.framesReceived || this.usesDiskMediaSource())) {
        await this.handleVideoDetection(page, unrecordedVideoTrackId);
      }
      
      if (!frameStats.viewerExists) {
        log('Viewer object lost!');
        log('[Canary] Viewer object lost — pushing ViewerStreamingAvailability = 0');
        await CloudWatchMetrics.publishCountMetric(
          this.getMetricName('ViewerStreamingAvailability'),
          this.config.channelName,
          0
        );
        this.testCompleted = true;
        break;
      }
      
      // Collect RTCStats snapshot
      const rtcStats = await this.getRTCStats(page);
      if (rtcStats?.video) {
        if (!this.firstRTCStats) {
          this.firstRTCStats = rtcStats;
          // Log selected candidate pair on first successful stats collection
          if (rtcStats.selectedCandidatePair) {
            const pair = rtcStats.selectedCandidatePair;
            log(`Selected ICE candidate pair — Local: ${pair.local?.candidateType} ${pair.local?.address}:${pair.local?.port} ${pair.local?.protocol} | Remote: ${pair.remote?.candidateType} ${pair.remote?.address}:${pair.remote?.port} ${pair.remote?.protocol}`);
          }
        }
        this.lastRTCStats = rtcStats;
      } else if (rtcStats?.debug && !this.rtcStatsDebugLogged) {
        log(`RTCStats debug: ${rtcStats.debug}`);
        this.rtcStatsDebugLogged = true;
      }
      
      const now = Date.now();

      // Push ViewerStreamingAvailability heartbeat every 20 seconds
      if (now - lastAvailabilityPush >= availabilityInterval) {
        const availability = frameStats.storageSessionActive ? 1.0 : 0.0;
        await CloudWatchMetrics.publishCountMetric(
          this.getMetricName('ViewerStreamingAvailability'),
          this.config.channelName,
          availability
        );
        lastAvailabilityPush = now;
      }

      // Push ActiveViewersPerSession heartbeat every 60 seconds.
      // Shared metric name (NOT getMetricName — no per-viewer suffix) so that summing across all
      // viewers on this channel per minute gives the active viewer count. Contributes 1 while the
      // storage session is active, 0 otherwise (so a stalled viewer stops counting).
      if (now >= nextActiveViewerPush) {
        const activeContribution = frameStats.storageSessionActive ? 1.0 : 0.0;
        await CloudWatchMetrics.publishCountMetric(
          `ActiveViewersPerSession${this.metricSuffix}`,
          this.config.channelName,
          activeContribution
        );
        log(`[Canary] ActiveViewersPerSession heartbeat: ${activeContribution} (channel=${this.config.channelName})`);
        do {
          nextActiveViewerPush += activeViewerInterval;
        } while (nextActiveViewerPush <= now);
      }

      // Push periodic RTP metrics every 60 seconds
      if (now - lastPeriodicMetricsPush >= periodicMetricsInterval && rtcStats?.video && prevRTCStats?.video) {
        const v = rtcStats.video;
        const pv = prevRTCStats.video;
        const durationSec = (now - prevRTCStatsTime) / 1000;

        if (durationSec > 0) {
          const nackPerSec = (v.nackCount - pv.nackCount) / durationSec;
          const pliPerSec = (v.pliCount - pv.pliCount) / durationSec;
          const framesDecodedPerSec = (v.framesDecoded - pv.framesDecoded) / durationSec;
          const framesDroppedPerSec = (v.framesDropped - pv.framesDropped) / durationSec;
          const incomingBitrateKbps = ((v.bytesReceived - pv.bytesReceived) * 8) / durationSec / 1000;
          const packetsReceivedPerSec = (v.packetsReceived - pv.packetsReceived) / durationSec;
          const packetsLostPerSec = (v.packetsLost - pv.packetsLost) / durationSec;

          await CloudWatchMetrics.publishCountMetric(this.getMetricName('NackCountPerSecond'), this.config.channelName, nackPerSec);
          await CloudWatchMetrics.publishCountMetric(this.getMetricName('PliCountPerSecond'), this.config.channelName, pliPerSec);
          await CloudWatchMetrics.publishCountMetric(this.getMetricName('FramesDecodedPerSecond'), this.config.channelName, framesDecodedPerSec);
          await CloudWatchMetrics.publishCountMetric(this.getMetricName('FramesDroppedPerSecond'), this.config.channelName, framesDroppedPerSec);
          await CloudWatchMetrics.publishCountMetric(this.getMetricName('IncomingBitrateKbps'), this.config.channelName, incomingBitrateKbps);
          await CloudWatchMetrics.publishCountMetric(this.getMetricName('PacketsReceivedPerSecond'), this.config.channelName, packetsReceivedPerSec);
          await CloudWatchMetrics.publishCountMetric(this.getMetricName('PacketsLostPerSecond'), this.config.channelName, packetsLostPerSec);

          log(`[Canary] Periodic RTP: nack/s=${nackPerSec.toFixed(2)} pli/s=${pliPerSec.toFixed(2)} decoded/s=${framesDecodedPerSec.toFixed(1)} dropped/s=${framesDroppedPerSec.toFixed(2)} bitrate=${incomingBitrateKbps.toFixed(1)}kbps pktsRecv/s=${packetsReceivedPerSec.toFixed(1)} pktsLost/s=${packetsLostPerSec.toFixed(2)}`);

          // Outbound audio stats — confirm viewer is sending audio
          if (rtcStats?.outboundAudio && prevRTCStats?.outboundAudio) {
            const oa = rtcStats.outboundAudio;
            const poa = prevRTCStats.outboundAudio;
            const audioPktsSentPerSec = (oa.packetsSent - poa.packetsSent) / durationSec;
            const audioBitrateKbps = ((oa.bytesSent - poa.bytesSent) * 8) / durationSec / 1000;

            await CloudWatchMetrics.publishCountMetric(this.getMetricName('OutboundAudioPacketsSentPerSecond'), this.config.channelName, audioPktsSentPerSec);
            await CloudWatchMetrics.publishCountMetric(this.getMetricName('OutboundAudioBitrateKbps'), this.config.channelName, audioBitrateKbps);

            log(`[Canary] Outbound Audio: pktsSent/s=${audioPktsSentPerSec.toFixed(1)} bitrate=${audioBitrateKbps.toFixed(1)}kbps totalPkts=${oa.packetsSent}`);
          }
        }

        lastPeriodicMetricsPush = now;
      }

      // Update prev snapshot for next periodic calculation
      if (rtcStats?.video) {
        prevRTCStats = rtcStats;
        prevRTCStatsTime = now;
      }

      if (now - lastStatusLog >= statusLogInterval) {
        const elapsed = Math.floor((now - this.sessionStartTime) / 1000);
        let statusMsg = `[${elapsed}s]ActiveVideo: ${frameStats.hasActiveVideo}`;
        if (rtcStats?.video) {
          const v = rtcStats.video;
          statusMsg += ` | pktsRecv:${v.packetsReceived} pktsLost:${v.packetsLost} fps:${v.framesPerSecond} jitter:${(v.jitter * 1000).toFixed(1)}ms`;
        }
        if (rtcStats?.outboundAudio) {
          statusMsg += ` | audioOut:${rtcStats.outboundAudio.packetsSent}pkts/${rtcStats.outboundAudio.bytesSent}B`;
        }
        log(statusMsg);
        lastStatusLog = now;
      }
      
      await new Promise(resolve => setTimeout(resolve, 2000));
    }

    // If monitoring loop completed normally (timeout, not failure), push final 1.0
    if (this.storageSessionJoined) {
      log('[Canary] Viewer monitoring completed normally — pushing ViewerStreamingAvailability = 1 (clean exit)');
      await CloudWatchMetrics.publishCountMetric(
        this.getMetricName('ViewerStreamingAvailability'),
        this.config.channelName,
        1
      );
    }
  }

  async getTestResults() {
    const metrics = {
      success: this.storageSessionJoined,
      storageSessionJoined: this.storageSessionJoined,
      framesReceived: this.everReceivedFrames,
      timestamp: Date.now()
    };
    
    log(metrics.success ? 'TEST PASSED: Storage session joined successfully' : 'TEST FAILED: Storage session not joined');
    log('Test completed!');
    log(`Final metrics: ${JSON.stringify(metrics)}`);
    
    // Publish success rate metric (100% for success, 0% for failure)
    const successRate = this.storageSessionJoined ? 100 : 0;
    await CloudWatchMetrics.publishPercentageMetric(
      this.getMetricName('StorageSessionSuccessRate'),
      this.config.channelName,
      successRate
    );
    
    // Publish WebRTC connection retry count metric
    await CloudWatchMetrics.publishCountMetric(
      this.getMetricName('WebRTCConnectionRetryCount'),
      this.config.channelName,
      this.webrtcRetryCount
    );
    
    log(`WebRTC Connection Retry Summary: Total retries: ${this.webrtcRetryCount}, Had retries: ${this.hadWebRTCRetries}`);
    
    // Publish JoinStorageSessionAsViewer retry count (no SDP offer received, had to retry)
    await CloudWatchMetrics.publishCountMetric(
      this.getMetricName('JoinSSAsViewerRetryCount'),
      this.config.channelName,
      this.joinSSRetryCount
    );
    log(`JoinSSAsViewer Retry Summary: Total retries: ${this.joinSSRetryCount}`);
    
    // Publish unexpected disconnect count (0 means stable connection throughout monitoring)
    await CloudWatchMetrics.publishCountMetric(
      this.getMetricName('UnexpectedDisconnectCount'),
      this.config.channelName,
      this.unexpectedDisconnectCount
    );
    log(`Unexpected Disconnect Summary: Total disconnects after connection: ${this.unexpectedDisconnectCount}`);
    
    // Publish viewer reconnect count (0 means no reconnects during the session)
    await CloudWatchMetrics.publishCountMetric(
      this.getMetricName('ViewerReconnectCount'),
      this.config.channelName,
      this.viewerReconnectCount
    );
    log(`Viewer Reconnect Summary: Total reconnects: ${this.viewerReconnectCount}`);
    
    // Publish packet loss rate from RTCStatsReport (inbound-rtp)
    if (this.lastRTCStats?.video) {
      const v = this.lastRTCStats.video;
      const totalPackets = v.packetsReceived + v.packetsLost;
      const packetLossRate = totalPackets > 0 ? (v.packetsLost / totalPackets) * 100 : 0;
      
      log(`RTCStats Video Summary: packetsReceived=${v.packetsReceived}, packetsLost=${v.packetsLost}, packetLossRate=${packetLossRate.toFixed(2)}%`);
      log(`RTCStats Video Detail: framesDecoded=${v.framesDecoded}, framesDropped=${v.framesDropped}, nackCount=${v.nackCount}, pliCount=${v.pliCount}`);
      
      await CloudWatchMetrics.publishPercentageMetric(
        this.getMetricName('ViewerPacketLossRate'),
        this.config.channelName,
        packetLossRate
      );
      
      await CloudWatchMetrics.publishCountMetric(
        this.getMetricName('ViewerFramesDropped'),
        this.config.channelName,
        v.framesDropped
      );
      
      await CloudWatchMetrics.publishCountMetric(
        this.getMetricName('ViewerNackCount'),
        this.config.channelName,
        v.nackCount
      );
      
      await CloudWatchMetrics.publishCountMetric(
        this.getMetricName('ViewerPliCount'),
        this.config.channelName,
        v.pliCount
      );

      // Jitter Buffer Delay — average time frames spend in the jitter buffer (ms)
      if (v.jitterBufferEmittedCount > 0) {
        const avgJitterBufferDelay = (v.jitterBufferDelay / v.jitterBufferEmittedCount) * 1000;
        log(`Jitter Buffer Delay: ${avgJitterBufferDelay.toFixed(2)}ms (total=${v.jitterBufferDelay}s, emitted=${v.jitterBufferEmittedCount})`);
        await CloudWatchMetrics.publishMsMetric(
          this.getMetricName('JitterBufferDelay'),
          this.config.channelName,
          avgJitterBufferDelay
        );
      }

      // Decode Time — average time spent decoding each frame (ms)
      if (v.framesDecoded > 0) {
        const avgDecodeTime = (v.totalDecodeTime / v.framesDecoded) * 1000;
        log(`Decode Time: ${avgDecodeTime.toFixed(2)}ms (total=${v.totalDecodeTime}s, frames=${v.framesDecoded})`);
        await CloudWatchMetrics.publishMsMetric(
          this.getMetricName('DecodeTime'),
          this.config.channelName,
          avgDecodeTime
        );
      }

      // Round Trip Time — from nominated ICE candidate pair (ms)
      if (this.lastRTCStats.roundTripTime !== null) {
        const rttMs = this.lastRTCStats.roundTripTime * 1000;
        log(`Round Trip Time: ${rttMs.toFixed(2)}ms`);
        await CloudWatchMetrics.publishMsMetric(
          this.getMetricName('RoundTripTime'),
          this.config.channelName,
          rttMs
        );
      }

      // RR-based Round Trip Time (RTCP Receiver Report) — from remote-inbound-rtp. This reflects the
      // RTT the remote reports about the stream the VIEWER sends, so it only populates for AO/mixed
      // viewers that send audio; video-only viewers send nothing, so it's gated on having at least
      // one RTT measurement to avoid emitting a misleading 0.
      if (this.lastRTCStats.remoteInboundRtt &&
          this.lastRTCStats.remoteInboundRtt.roundTripTimeMeasurements > 0 &&
          this.lastRTCStats.remoteInboundRtt.roundTripTime !== null) {
        const rtcpRttMs = this.lastRTCStats.remoteInboundRtt.roundTripTime * 1000;
        log(`Rtcp Round Trip Time (RR-based): ${rtcpRttMs.toFixed(2)}ms`);
        await CloudWatchMetrics.publishMsMetric(
          this.getMetricName('RtcpRoundTripTime'),
          this.config.channelName,
          rtcpRttMs
        );
      }

      // Total Packets Received
      await CloudWatchMetrics.publishCountMetric(
        this.getMetricName('TotalPacketsReceived'),
        this.config.channelName,
        v.packetsReceived
      );

      // Total Frames Decoded
      await CloudWatchMetrics.publishCountMetric(
        this.getMetricName('TotalFramesDecoded'),
        this.config.channelName,
        v.framesDecoded
      );

      // Total Frames Dropped Percentage
      const totalFramesProcessed = v.framesDecoded + v.framesDropped;
      if (totalFramesProcessed > 0) {
        const framesDroppedPct = (v.framesDropped / totalFramesProcessed) * 100;
        log(`Total Frames Dropped: ${framesDroppedPct.toFixed(2)}% (${v.framesDropped}/${totalFramesProcessed})`);
        await CloudWatchMetrics.publishPercentageMetric(
          this.getMetricName('TotalFramesDroppedPercentage'),
          this.config.channelName,
          framesDroppedPct
        );
      }
    } else {
      log('No RTCStats video data available for packet loss calculation');
    }

    // Outbound audio final summary — confirm viewer sent audio throughout the session
    if (this.lastRTCStats?.outboundAudio) {
      const oa = this.lastRTCStats.outboundAudio;
      log(`RTCStats Outbound Audio Summary: packetsSent=${oa.packetsSent}, bytesSent=${oa.bytesSent}`);

      await CloudWatchMetrics.publishCountMetric(
        this.getMetricName('TotalOutboundAudioPacketsSent'),
        this.config.channelName,
        oa.packetsSent
      );
      await CloudWatchMetrics.publishCountMetric(
        this.getMetricName('TotalOutboundAudioBytesSent'),
        this.config.channelName,
        oa.bytesSent
      );
    } else {
      log('No outbound audio stats available — viewer may not be sending audio');
    }
    
    // Publish connection attempt stats for ViewerJoinPercentage aggregation
    const joinPct = this.connectionAttempts > 0
      ? (this.successfulConnections * 100.0) / this.connectionAttempts
      : 0;
    log(`Connection Attempt Summary: ${this.successfulConnections}/${this.connectionAttempts} successful (${joinPct.toFixed(1)}%)`);
    log(`VIEWER_STATS:${JSON.stringify({attempts: this.connectionAttempts, successes: this.successfulConnections})}`);
    
    // Success is based on storage session joining, not frame reception
    const success = this.storageSessionJoined;
    log(success ? 'TEST PASSED: Storage session joined successfully' : 'TEST FAILED: Storage session not joined');
    
    return { ...metrics, success };
  }
}

async function runViewerCanary(config) {
  log('Starting viewer canary test...');
  log(`Config: ${JSON.stringify(config)}`);
  
  const test = new ViewerCanaryTest(config);
  
  // Cleanup function to properly close viewer
  const cleanup = async (reason = 'normal') => {
    try {
      log(`Cleaning up viewer connection (${reason})...`);
      
      // Always enqueue a stop. This also waits for any reconnect-driven start/stop
      // operation that is already in flight, even when isRecording is temporarily false.
      if (test.page) {
        try {
          await test.stopRecording(test.page);
        } catch (error) {
          log(`Error finalizing viewer recording: ${error.message}`);
        }
      }

      if (test.page) {
        try {
          // Try to click stop viewer button for proper cleanup
          const stopButtonClicked = await test.page.evaluate(() => {
            const stopButton = document.querySelector('#stop-viewer-button');
            if (stopButton && !stopButton.disabled) {
              stopButton.click();
              return true;
            }
            return false;
          }).catch(() => false);
          
          if (stopButtonClicked) {
            log(`Stop viewer button clicked successfully`);
          } else {
            log(`Stop viewer button not found, attempting manual cleanup`);
            // Manual cleanup if button doesn't exist
            await test.page.evaluate(() => {
              const m = typeof master !== 'undefined' ? master : window.master;
              if (m?.channelHelper) {
                try {
                  const sigClient = m.channelHelper.getSignalingClient?.();
                  if (sigClient) sigClient.close();
                  console.log('Manually closed signaling client');
                } catch (e) {
                  console.log('Error closing signaling client:', e);
                }
              }
            }).catch(() => {});
          }
        } catch (error) {
          log(`Error cleaning up viewer: ${error.message}`);
        }
      }
      
      // Wait a moment for cleanup
      await new Promise(resolve => setTimeout(resolve, 1000));
      
      // Close browser BEFORE running video verification to prevent
      // stale connection events (disconnects, reconnects) during the
      // potentially long verification process.
      if (test.browser) {
        try {
          await test.browser.close();
          log(`Browser closed successfully`);
        } catch (error) {
          log(`Error closing browser: ${error.message}`);
        }
      }

      // Run video verification after browser is closed
      await test.runVideoVerification();
      
    } catch (error) {
      log(`Error during cleanup: ${error.message}`);
    }
  };

  // Two-stage timeout approach: cleanup timeout + hard timeout
  let cleanupCompleted = false;
  
  const performCleanup = async () => {
    if (cleanupCompleted) return;
    cleanupCompleted = true;
    
    try {
      log('Timeout approaching - performing cleanup...');
      
      // Try to stop viewer
      if (test.page) {
        try {
          await test.page.click('#stop-viewer-button');
          log(`Stop Viewer button clicked successfully`);
        } catch (error) {
          log(`Cleanup failed: ${error.message}`);
        }
      }
      
      await new Promise(resolve => setTimeout(resolve, 1000)); // Wait for cleanup
    } catch (error) {
      log(`Cleanup failed: ${error.message}`);
    }
  };

  const cleanupTimeout = (config.duration - 10) * 1000; // Start cleanup 10 seconds early
  const hardTimeout = config.duration * 1000; // Hard timeout

  const cleanupPromise = new Promise((_, reject) => {
    setTimeout(async () => {
      await performCleanup();
      reject(new Error('Test timeout - cleanup completed'));
    }, cleanupTimeout);
  });

  const hardTimeoutPromise = new Promise((_, reject) => {
    setTimeout(() => {
      reject(new Error('Hard timeout exceeded'));
    }, hardTimeout);
  });
  
  try {
    const results = await Promise.race([
      (async () => {
        await test.initializeCloudWatch();
        test.validateEnvironment();
        
        // Create and initialize single browser and page
        log(`Creating viewer instance...`);
        
        test.browser = await test.createBrowser();
        test.page = await test.browser.newPage();
        
        test.setupConsoleListener(test.page);
        await test.initializePage(test.page);
        
        log('Starting viewer...');
        
        await test.waitForViewerStart(test.page);
        
        // Wait for storage session join or failure
        const sessionResult = await test.waitForStorageSessionOrFailure();
        
        if (sessionResult.success) {
          // Success: monitor connection briefly then complete
          await test.monitorConnection(test.page);
        } else {
          // Failure: session result already captured, just log
          log(`Storage session failed: ${sessionResult.reason}`);
        }
        
        cleanupCompleted = true; // Mark cleanup as not needed (normal completion)
        return await test.getTestResults();
      })(),
      cleanupPromise,
      hardTimeoutPromise
    ]);
    
    await cleanup('normal');
    return results;
    
  } catch (error) {
    log(`Error running viewer canary: ${error.message}`);
    
    // If cleanup hasn't been performed yet (e.g., hard timeout), do it now
    if (!cleanupCompleted) {
      await performCleanup();
    }
    
    const isTimeout = error.message.includes('timeout');
    await cleanup(isTimeout ? 'timeout' : 'error');
    throw error;
  }
}

// Run the test
runViewerCanary({
  channelName: process.env.CANARY_CHANNEL_NAME || 'ScaryTestStream',
  region: process.env.AWS_REGION || 'us-west-2',
  duration: parseInt(process.env.TEST_DURATION) || 180,
  saveFrames: process.env.SAVE_FRAMES === 'true',
  clientId: process.env.CLIENT_ID || `test-viewer-${Date.now()}`,
  forceTURN: process.env.FORCE_TURN === 'true',
  endpoint: process.env.ENDPOINT || '',
  metricSuffix: process.env.METRIC_SUFFIX || ''
}).then(async (result) => {
  await CloudWatchLogger.shutdown();
  process.exit(result.success ? 0 : 1);
}).catch(async (error) => {
  log(`Test failed with error: ${error.message}`);
  await CloudWatchLogger.shutdown();
  process.exit(1);
});
