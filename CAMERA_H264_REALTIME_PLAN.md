# Camera H.264 Realtime Plan

Status: Phases 0–4 implemented on `main` (`4b652e5` plus follow-up fixes); on-device
validation pending because the test phone went offline after the baseline capture.
Originally reviewed against `origin/main` at `4d70c1a`.

This document records the plan to make CommandHub's H.264 camera stream reach the requested frame rate at supported low, mid, and high resolutions. It is based on measured evidence from the phone build available during the investigation, but the implementation must remain device-capability driven rather than assuming every phone can encode every requested size/rate. Since remote `main` has advanced, Phase 0 must re-baseline before code changes.

## Problem

CommandHub generates the phone-side H.264 stream; VisionGraph's `phone_record.py` only records whatever CommandHub emits. Measurements from the investigated phone build showed:

- `960x720 @30fps`: CommandHub `/api/camera/stats` settles around `18-23fps`; receiver sees about `18.7fps`.
- `4000x3000 @30fps`: CommandHub settles around `1.9fps`; receiver sees about `1.2-1.6fps`.
- Requested-fps sweep at `960x720`: `10 -> 7fps`, `20 -> 12.6fps`, `30 -> 18.7fps`, `60 -> 24.3fps`.
- `2400x1080` is slower than `1920x1440` despite fewer pixels, which indicates silent escalation to a slower camera mode.
- `totalFramesDropped` stays `0` in `/api/camera/stats`, so the producer itself is limited rather than the PC/SSH/remux path.
- The stream bitrate is far below LAN/Wi-Fi capacity; network throughput is not the bottleneck.

These numbers must be reconfirmed after installing current `main`, because several adjacent camera issues have since been resolved.

## Re-baseline (2026-12-21)

Measured on Samsung SM-G781B (camera 2, back ultra-wide), current `main` plus the
Phase 0 probe, with an unlocked device and `phone_resolution_test.py --fps 30`.
Bitrate requested: 8 Mbps. Decoded/cadence come from the probe report; CommandHub
FPS comes from `GET /api/camera/stats` after 5 s of streaming.

| Requested | Decoded FPS | Cadence FPS | CommandHub FPS |
|---|---|---|---|
| `640x480` | 16.6 | 22.0 | 21.0 |
| `960x720` | 20.1 | 25.3 | 24.3 |
| `1920x1080` | 6.0 | 8.1 | 7.8 |
| `1920x1440` | 5.8 | 8.1 | 7.8 |
| `2400x1080` | 1.2 | 2.3 | 1.8 |
| `3840x2160` | 1.2 | 2.3 | 1.8 |
| `4000x3000` | 1.0 | 2.5 | 1.8 |

Findings that change how the phases must be implemented:

- `totalFramesDropped` stays `0` at every size; actual bitrate is 12 kbps–705 kbps
  despite an 8 Mbps request. Capture/conversion/encode is the bottleneck.
- Requesting `2400x1080` produces an analyzed resolution of `4000x3000`, confirming
  the silent fallback escalation. The aspect-ratio strategy must be removed.
- The static capability probe reports `getOutputMinFrameDuration = 33.3 ms` (30 fps)
  for *every* supported YUV size, and the qcom encoder claims `4000x3000 @30/60`
  support. Static capability alone therefore cannot gate high-res realtime; the
  decision gate must also require measured decoded FPS.
- Available AE ranges are `15`, `24`, `7-30`, and `30`. `Range(60, 60)` is not
  supported, so requesting a fixed 60 fps range is invalid on this device.
- Some captures were reported black (brightness 0) at low and high resolutions;
  lens/exposure should be checked on the next on-device run.

CameraX 1.4.1 does **not** expose `ImageAnalysis.Builder.setTargetFps()`. The
equivalent Phase 1 work is done through a supported `CONTROL_AE_TARGET_FPS_RANGE`
selected from `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES`, plus the existing producer
throttle.

## Phase 5 on-device results (2026-12-23)

Tested on Samsung SM-G781B (camera 2), unlocked, 30fps request, 8 Mbps, current `main`
plus the fixes listed below. Decoded/cadence from `phone_resolution_test.py`; encoded
FPS, analyzed resolution, AE range, and drop counters from `/api/camera/stats`.

| Requested | Decoded (was) | Cadence | CH encoded | Analyzed | Pipeline |
|---|---|---|---|---|---|
| `640x480` | 16.34 (16.6) | 21.89 | 16.7 | `640x480` | `camerax` |
| `960x720` | 17.75 (20.1) | 21.63 | 18.4 | `960x720` | `camerax` |
| `1920x1080` | 17.97 (6.0) | 21.67 | 17.5 | `1920x1080` | `camerax` |
| `1920x1440` | 22.73 (5.8) | 27.85 | 22.3 | `1920x1440` | `camerax` |
| `2400x1080` | 23.14 (1.2) | 28.45 | 22.4 | `2400x1080` | `camerax` |
| `3840x2160` | 7.79 (1.2) | 9.99 | 8.0 | `3840x2160` | `camerax` |
| `4000x3000` | 5.18 (1.0) | 6.73 | 5.4 | `4000x3000` | `camerax` |

Exact-size selection eliminated the `2400x1080` → `4000x3000` escalation, and the
direct single-pass YUV copy lifted mid resolutions by ~3–19x. `analyzerFps` reaches
~26fps at mid sizes; `encoderBusyDrops` and `queueDrops` stay `0`. The remaining
limitation is encoder throughput at high resolutions, so the ≥24fps decoded target is
met at `2400x1080` only (and nearly at `1920x1440` with 27.85fps cadence); high-res
modes remain below realtime and are documented at their measured ceilings.

Bugs found and fixed during on-device testing:

- `AspectRatioStrategy(RATIO_DEFAULT, FALLBACK_RULE_NONE)` crashed CameraX with an NPE
  in `AspectRatioUtil`; removed. Exact size is now enforced by
  `ResolutionStrategy(FALLBACK_RULE_NONE)` alone.
- `COLOR_FormatYUV420Flexible` + `MediaCodec.getInputImage()` queued frames but
  `OMX.qcom.video.encoder.avc` produced zero output. Encoder now uses direct
  `COLOR_FormatYUV420SemiPlanar` ByteBuffer input with bulk row copies for Y and UV —
  no NV21 intermediate and no NV21→NV12 pass.
- `Camera2H264Pipeline` is gated by the probe and attempted, but
  `MediaCodec.createInputSurface()` throws `IllegalStateException` on this codec for
  all probe-supported high-res modes; clean fallback to CameraX was verified.

Other checks: `/api/cameras`, `/api/camera/stats`, `/api/camera/capabilities`,
`/camera`, and `/api/camera/control` (zoom, exposure, torch) all succeeded; two
consecutive H.264 connections each began with the 29-byte cached SPS/PPS and decoded
cleanly in `ffprobe`; idle viewer release fired after 15s; no arbitrary NAL drops were
observed (`queueDrops=0`) and the overflow/disconnect policy is covered by a unit test.
All captures were black (brightness 0) including the unchanged JPEG path, so the lens
was dark during this session and color correctness could not be confirmed visually.
Occasional transient HTTP 500 responses were seen under concurrent WebSocket + HTTP
load with no exception logged by the app; worth a follow-up investigation.

## CPU-copy optimization results (2026-12-23)

Follow-up to the Phase 5 run after hoisting the Y/UV scratch buffers into
`HardwareH264Encoder` and switching to bulk `ByteBuffer` block copies with
`interleaveUvBlocks` (no per-frame allocations). Same device/method as above.

| Requested | Decoded before | Decoded after |
|---|---|---|
| `640x480` | 16.3 | 15.6 |
| `960x720` | 17.8 | 17.5 |
| `1920x1080` | 18.0 | 19.1 |
| `1920x1440` | 22.7 | 18.7 |
| `2400x1080` | 23.1 | 19.1 |
| `3840x2160` | 7.8 | 17.8 |
| `4000x3000` | 5.2 | 18.4 |

`avgCopyUs` telemetry shows the copy is now ~3 ms at `960x720` and ~9–17 ms at
4K — no longer the primary bottleneck at low/mid sizes. High-res modes improved
~2–3.5x. Color correctness was verified with the device torch enabled: decoded
H.264 frames showed neutral BGR means (~31/31/32) with no channel swap; the normal
sweep remains black because the lens is dark in this environment.

A/B checks on the remaining ~20fps ceiling:
- Requested bitrate 2 Mbps vs 8 Mbps made no difference (~17.5 vs 17.4 at `960x720`,
  ~17.8 vs 17.9 at `4000x3000`), so the encoder is not bitrate-bound.
- Requesting `60fps` selects AE range `7-30` and *lowers* cadence to ~16.6fps;
  the fixed `30-30` AE range performs best at ~21–22fps cadence. Camera AE ranges
  top out at 30fps, so 60fps unsupported is a hardware limit.
- Producer `encodedFps` (~16–19) matches receiver `ws_fps` (~17), so delivery is
  not the limiter. Remaining gap to 24fps is the camera/OMX encoder throughput on
  this device, not CPU copy or network.

A follow-up optimization (single bulk NV12 upload into a reused frame buffer plus a
slightly relaxed `1000/(fps+3)` producer throttle) reached `20.7` / `23.7` / `23.9`
decoded fps at `640x480` / `960x720` / `1920x1080` (cadence ~28.7fps) — the best
low/mid numbers measured, meeting the ≥24fps target nearly at `960x720` and `1920x1080`.
Later resolutions in that same sweep and subsequent runs hit Samsung camera HAL
errors (`camxswprocess_tonemap` invalid values, `returnBufferCheckedLocked` buffer
errors) after prolonged rapid resolution switching, so high-res stability needs a
clean-device confirmation. No app exception or encoder failure was logged.

Zero-copy input surface is ruled out on this device: all three AVC encoders
(`OMX.qcom.video.encoder.avc`, `c2.android.avc.encoder`, `OMX.google.h264.encoder`)
advertise `COLOR_FormatSurface` but every one throws from `createInputSurface()`
when instantiated via `createByCodecName`. `Camera2H264Pipeline` now enumerates
these surface-capable encoders and falls back cleanly to CameraX when none start.

## Final clean-device sweep (2026-12-24)

After rebooting the device and fixing a first-connect race (`restartCameraIfNeeded()`
bound the JPEG use case on the HTTP thread while `startH264Camera` posted to the main
thread, so the first stream after idle could deliver zero frames), the full sweep ran
cleanly with no HAL errors or connection failures. Same device/method as above.

| Requested | Decoded FPS | Cadence FPS |
|---|---|---|
| `640x480` | 20.7 | 27.4 |
| `960x720` | 23.1 | 28.7 |
| `1920x1080` | 22.5 | 28.8 |
| `1920x1440` | 23.5 | 32.2 |
| `2400x1080` | 23.5 | 28.8 |
| `3840x2160` | 22.8 | 28.7 |
| `4000x3000` | 21.7 | 28.3 |

Compared to the original baseline (`16.6`, `20.1`, `6.0`, `5.8`, `1.2`, `1.2`, `1.0`),
all sizes now run at a uniform ~22–23.5fps decoded with `encoderBusyDrops=0` and
`queueDrops=0`; mid/high resolutions improved 3–22x and high-res modes are no longer
stuck at 1–2fps. The ~22–24fps ceiling corresponds to the camera's fixed `30-30` AE
range plus encoder throughput; 60fps remains unsupported by this sensor. All frames
were black (dark lens), so color was verified separately with torch illumination
earlier (neutral BGR, no channel swap).

A final latency fix removed the up-to-1s SPS/PPS polling loop before flow collection
in `CameraRoutes.kt` (the encoder already emits the cached config NAL as the first
flow item). That cut cold-start dead time, raising `640x480` to `24.3` effective fps
and keeping steady-state cadence at `27.4–29.2fps` across all sizes. The gap between
cadence (~28.7fps) and `effective_fps` (~23fps = decoded / 5s wall) is ~1s of
unavoidable connect/camera-session/encoder setup per 5s capture, not a throughput
limit — steady-state is effectively at the camera's 30fps AE ceiling.

## Root causes still open

1. `ImageAnalysis.Builder.setTargetFps(fps)` is not used in `startH264Camera()`. `CONTROL_AE_TARGET_FPS_RANGE` controls auto-exposure and is currently set as `Range(fps, maxOf(fps, 30))`, which is wrong for `fps > 30` and does not guarantee the analyzer frame rate.

2. `RATIO_4_3_FALLBACK_AUTO_STRATEGY` plus `FALLBACK_RULE_CLOSEST_HIGHER` can select a larger/slower sensor mode than requested. This is the leading explanation for `2400x1080` falling below `1920x1440`.

3. `processH264Image()` performs a full-frame YUV -> NV21 conversion on the single `cameraExecutor`, then `HardwareH264Encoder.nv21ToNv12()` performs another full-frame byte-by-byte conversion before copying into MediaCodec. At `4000x3000` this is roughly 18 MB copied and shuffled twice per frame.

4. MediaCodec input/output is coupled: input is queued with a blocking `dequeueInputBuffer(10_000L)`, and output is drained only after each input submission with a zero-timeout loop.

5. `CameraRoutes.kt` still uses `flow.conflate()` for H.264 NAL units. Dropping arbitrary NAL units can corrupt reference frames even if FPS increases.

6. SPS/PPS now has a retry-on-connect loop, but it is not backed by a keyframe request or a stable cache/replay policy across reconnects.

## Already resolved on current main

Do not duplicate these fixes:

- parameter clamping for width/height/fps/quality/bitrate,
- `ConcurrentHashMap` for camera flows,
- camera provider initialization failure isolation,
- automatic camera lifecycle management,
- full-frame encode instead of cropped top-left encode,
- robust `copyYuv420ToNv21()` plane handling (`P1-09`),
- SPS/PPS retry handshake on WebSocket connect (`P1-10`),
- generic `GET /api/capabilities` boolean flags (`P1-12`).

The generic capabilities endpoint is useful for module availability but does not expose camera resolution/FPS or codec rate support, so it is insufficient for the high-res decision gate.

## Goals

- Make low/mid resolutions reliably reach the requested FPS through the normal H.264 path, especially `<=1920x1440 @30fps`.
- Determine from device capabilities which higher resolutions/rates are actually supported, instead of guessing.
- Add a zero-copy high-resolution path where the camera and codec both report support.
- Preserve the existing `getH264Flow()` API so VisionGraph and `phone_record.py` do not need changes.
- Keep JPEG/MJPEG behavior, camera controls, viewer limits, and lifecycle behavior intact.
- Make unsupported resolutions/rates explicit rather than silently falling back.

## Non-goals for this plan

- Do not attempt the full shared-camera-state refactor (`P1-06`) or idle-resource cleanup (`P1-07`) as part of this work unless a phase specifically requires it.
- Do not promise `4000x3000 @30fps` on every device. High-res realtime is conditional on camera output bandwidth and codec support.
- Do not solve throughput by lowering the bitrate; the current bottleneck is capture/conversion/encode, not network.
- Do not change VisionGraph as part of this plan.

## Phase 0 - Capability probe and re-baseline

Add a camera-specific capability probe before choosing a high-res implementation.

Suggested API: `GET /api/camera/capabilities?cameraId=2` returning a `@Serializable` DTO with:

- device manufacturer/model,
- camera id, facing, type, and supported YUV output sizes,
- `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES`,
- `StreamConfigurationMap.getOutputMinFrameDuration(YUV_420_888, Size)` for supported sizes,
- H.264 encoder support from `MediaCodecInfo.VideoCapabilities.areSizeAndRateSupported(width, height, fps)` and `getSupportedFrameRatesFor(width, height)`,
- currently active pipeline and analyzed resolution.

Keep the existing generic `GET /api/capabilities` unchanged. Document the new camera endpoint in `API.md` and add its schema and a Ktor route test alongside the existing endpoint tests in `CommandHubUnitTest.kt`.

After installing current `main`, rerun the existing VisionGraph `phone_resolution_test.py` to capture a fresh baseline for `640x480`, `960x720`, `1920x1080`, `1920x1440`, `2400x1080`, `3840x2160`, and `4000x3000` at `30fps`, recording both CommandHub stats and decoded FPS.

Decision gate for high res:

- If the camera's min frame duration for the requested YUV size is near or below `1000 / fps` with a small margin, and the codec reports support, include that size/rate in the high-res target list.
- If either side does not report support, document the measured ceiling instead of promising realtime at that size.

## Phase 1 - Low-risk frame-rate and resolution control

Changes in `CameraManager.kt`:

1. Configure the H.264 `ImageAnalysis.Builder` with `.setTargetFps(fps)`; verify compile support in CameraX `1.4.1` and handle invalid ranges.
2. Select an AE FPS range from `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES` that contains or is closest to the requested FPS. Do not request unsupported fixed ranges such as `Range(60, 60)` blindly.
3. Resolve the requested width/height against the camera's supported YUV sizes. Prefer the exact requested size; if unsupported, reject or normalize explicitly and log the actual choice. Do not silently escalate through fallback rules.
4. Verify the existing route clamps still cover all H.264 parameters after the resolution change; do not re-add duplicate clamping.
5. Extend `CameraStats` with actual analyzed resolution, selected FPS range, analyzer FPS, encoded FPS, throttle drops, encoder-busy drops, and flow/queue drops. Update `API.md`.
6. Keep a manual fallback switch if a device rejects `setTargetFps`; log which path is active.

Validation after this phase: rerun the `30fps` sweep and compare analyzer FPS, encoded FPS, and decoded FPS. This alone may recover low/mid resolutions, but is not expected to make `4000x3000` realtime.

## Phase 2 - Remove the CPU conversion round trips

Rework the normal H.264 data path in `CameraManager.kt` / `HardwareH264Encoder`:

1. Feed codec-supported YUV input directly from `ImageProxy` planes into MediaCodec. Prefer `COLOR_FormatYUV420Flexible` with `MediaCodec.getInputImage()`; use a direct plane copy to planar/semi-planar input buffers where flexible input is unavailable.
2. Preserve the current correct `rowStride` and `pixelStride` handling from `copyYuv420ToNv21()` as regression tests while replacing the intermediate array.
3. Remove the NV21 intermediate and the byte-by-byte NV21 -> NV12 conversion from the primary path.
4. Reuse preallocated buffers; avoid allocating an 18 MB array per frame.
5. Decouple output draining from input submission, preferably via MediaCodec async callback or a dedicated output-drain coroutine/executor.
6. Keep the current NV21 -> NV12 path only as a guarded fallback for unusual codecs and log when it is used.
7. Bound frames in flight. Drop before encoding when the pipeline is behind, and count every drop in stats.

Validation after this phase: rerun the sweep, verify correct colors, no decode errors, and improved FPS at `<=1920x1440`.

## Phase 3 - High-res zero-copy path, gated by Phase 0

If the capability probe reports support, add an opt-in Camera2 -> MediaCodec input-surface pipeline for high-res H.264:

1. Add a dedicated class, for example `app/src/main/java/com/commandhub/viewmodel/Camera2H264Pipeline.kt`, to follow the repo convention of one hardware subsystem per file. Do not keep growing `CameraManager.kt`.
2. Create a MediaCodec H.264 encoder with `createInputSurface()` and run a Camera2 `CameraCaptureSession` repeating request directly into that surface. No CPU YUV copy occurs in this path.
3. Broadcast encoded NAL units through the same `SharedFlow` used by `getH264Flow()`, so external consumers are unchanged.
4. Mirror existing controls on the Camera2 repeating request: torch via `FLASH_MODE_TORCH`, exposure via `CONTROL_AE_EXPOSURE_COMPENSATION`, zoom via `CONTROL_ZOOM_RATIO` where available, and logical/physical camera selection for IDs containing `:`.
5. Use the capability gate to select this path only for sizes/rates both camera and codec report as supported; otherwise fall back to the CameraX path.
6. Preserve viewer tokens, idle timeout, and max-viewer behavior by reusing the existing viewer management in `CameraManager`.
7. Handle Camera2 session errors by tearing down cleanly and falling back to the CameraX path with a logged reason.

High-res target list must come from the probe, not hard-coded assumptions. Candidates include `1920x1440 @30fps`, `3840x2160 @30fps`, and `4000x3000 @30fps`.

## Phase 4 - Correct H.264 delivery semantics

1. Remove `flow.conflate()` from the H.264 WebSocket route.
2. Use a bounded per-viewer output queue; if a viewer cannot keep up, disconnect it or reconnect it on a keyframe. Never silently drop arbitrary NAL units.
3. Extend the existing SPS/PPS retry handshake: cache SPS/PPS, request a keyframe on viewer connect, and send cached SPS/PPS before the first keyframe.
4. Keep MJPEG/JPEG conflation behavior unchanged; it is safe for independent JPEG frames.

This avoids new corruption risks introduced by higher FPS.

## Phase 5 - Tests and verification

Unit tests:

- camera capability DTO serialization and Ktor route test,
- resolution validation and exact-size selection,
- AE FPS range selection from fake supported ranges,
- YUV plane copying with padded strides and `pixelStride` of 1 and 2,
- buffer reuse and drop accounting,
- viewer-queue overflow policy,
- SPS/PPS ordering if extracted into pure helpers.

Extend `app/src/test/java/com/commandhub/CommandHubUnitTest.kt` where the existing serialization and Ktor route tests live; add a separate camera test file only if it keeps the suite clearer.

Required commands from `CONTRIBUTING.md`:

```bash
JAVA_HOME=/opt/android-studio/jbr ./gradlew compileDebugKotlin
JAVA_HOME=/opt/android-studio/jbr ./gradlew testDebugUnitTest
JAVA_HOME=/opt/android-studio/jbr ./gradlew lintDebug
```

On-device validation:

- Android device awake/unlocked, rear camera unobstructed.
- Rerun `phone_resolution_test.py` for `640x480`, `960x720`, `1920x1080`, `1920x1440`, `2400x1080`, and high-res probe targets at `30fps`.
- Compare requested FPS, analyzer FPS, encoded FPS, and decoded FPS from `/api/camera/stats` and the probe report.
- Verify non-black frames, correct colors, continuous decoding, and stable SPS/PPS on reconnect.
- Verify `GET /api/cameras`, `/api/camera/stats`, `/api/camera/capabilities`, `/camera`, `/h264-ws`, `/camera-ws`, `/stream`, torch, zoom, exposure, rotation/background, and idle viewer release.
- Verify a deliberately slow viewer is disconnected without corrupting other viewers.

## Acceptance criteria

- Low/mid supported modes (`<=1920x1440`) reach at least `24fps` decoded real-image frames at `30fps` request, ideally `27fps+`, with no decode corruption.
- `60fps` is accepted only where capability probe and measured output support it; otherwise it is explicitly reported as unsupported.
- High-res modes pass only if the capability probe supports them and decoded FPS reaches at least `24fps` at `30fps` request. If not, document the measured ceiling and the reason.
- `4000x3000` is not claimed as realtime unless both camera and codec report support and the on-device test meets the acceptance threshold.
- No arbitrary NAL dropping; stream remains decodable under normal viewer conditions.
- All documented build, unit test, lint, and manual checks pass.

## Rollout

- Push this document first as a doc-only commit.
- Implement Phase 0 and Phase 1 together, validate, then commit.
- Implement Phase 2, validate, then commit.
- Implement Phase 3 only for probe-supported modes, validate, then commit.
- Implement Phase 4 before releasing any higher-FPS behavior broadly.
- Update `API.md`, `CHANGELOG.md`, and `COMMANDHUB_PROBLEMS_PRIORITY.md` as behavior changes land.
