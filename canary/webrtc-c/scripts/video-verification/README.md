# Viewer and GetClip video verification

`verify.py` compares received video against the H.264 frame set sent by the
WebRTC storage canary and reports a `storage_availability` verdict. The Jenkins
runners invoke this comparison only for the numbered disk-frame source;
GStreamer sources do not have a matching reference-frame sequence and are
therefore skipped.

## Prerequisites

```bash
brew install tesseract ffmpeg
python3 -m pip install -r requirements.txt
```

## Usage

Run from `canary/webrtc-c/scripts` after the viewer has produced a recording:

```bash
python3 video-verification/verify.py \
  --recording recordings/viewer-001.mp4 \
  --source-frames ../assets/h264SampleFrames \
  --json
```

A reconnect produces one recording per connection. Pass every finalized segment
in chronological order after the single `--recording` option:

```bash
python3 video-verification/verify.py \
  --recording recordings/viewer-001.mp4 recordings/viewer-002.mp4 \
  --source-frames ../assets/h264SampleFrames \
  --json
```

Use `--keep-frames` to retain the temporary extracted frames for inspection.

## How it works

1. Builds a reference video from the 4,676 source frames at 30 FPS.
2. Probes every recording segment and records their container durations and decoded frame counts.
3. Extracts one frame per second and OCRs the source-frame counter.
4. Rejects missing, duplicate, out-of-order, or substantially overlapping segments.
5. Computes unique source-frame coverage so repeated media cannot satisfy the duration or frame-count gates.
6. Compares each unique received frame with its matching reference frame using SSIM.
7. Reports availability `1` only when all existing thresholds pass:
   - container duration and unique source coverage are each at least 120 seconds;
   - decoded and unique source frame counts are each at least 3,176;
   - maximum SSIM is greater than 0.99;
   - average SSIM is greater than 0.85; and
   - minimum SSIM is greater than 0.03.

The JSON verdict is intended for the canary metric publisher. A successfully
completed comparison exits with status 0 even when `storage_availability` is 0.
Input, probing, or processing errors exit nonzero.
