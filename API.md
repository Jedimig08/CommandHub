# CommandHub API Reference

CommandHub embeds a [Ktor](https://ktor.io/) CIO server inside the Android app. Any
device on the same local network can drive the phone's cameras, sensors, and attached
hardware over plain HTTP and WebSockets.

> **Security notice.** Authentication is currently **disabled**. The server binds to
> `0.0.0.0:8080` and any device that can reach it can drive the phone's cameras, sensors,
> and attached hardware. Use the Privacy & Access page (`ONLINE`, `LOCAL_ONLY`, `OFFLINE`)
> to limit remote access, and only run CommandHub on a trusted local network. Traffic is
> plain HTTP.

---

## Table of Contents

- [Base URL](#base-url)
- [Service Discovery](#service-discovery)
- [Conventions](#conventions)
- [Access Control](#access-control)
- [Core](#core)
- [Privacy](#privacy)
- [Settings](#settings)
- [Camera](#camera)
- [Sensors](#sensors)
- [Hardware Telemetry](#hardware-telemetry)
- [Flashlight](#flashlight)
- [UART Terminal](#uart-terminal)
- [Bluetooth Terminal](#bluetooth-terminal)
- [TCP Console](#tcp-console)
- [Data Schemas](#data-schemas)
- [Errors](#errors)
- [Quick Examples](#quick-examples)

---

## Base URL

```
http://<phone-ip>:8080
```

| Property  | Value                     |
| --------- | ------------------------- |
| Host      | `0.0.0.0` (all interfaces)|
| Port      | `8080` (default)          |
| Protocol  | HTTP/1.1 + WebSocket      |
| Encoding  | UTF-8                     |
| Auth      | None (see Privacy access modes) |

---

## Service Discovery

CommandHub registers itself over mDNS/DNS-SD so clients don't need to hard-code an IP.

| Property       | Value             |
| -------------- | ----------------- |
| Service name   | `command-hub`     |
| Service type   | `_http._tcp.`     |
| Port           | `8080`            |

---

## Conventions

- **HTML routes** return `text/html` — pages meant for a browser.
- **`/api/*` routes** return `application/json` — meant for programs.
- **WebSocket routes** stream UTF-8 text or binary frames.
- **Access control** is handled by the Privacy & Access page. `ONLINE` allows any client
  on the network, `LOCAL_ONLY` and `OFFLINE` reject non-loopback clients. The `/privacy`
  page and all `/api/privacy/*` endpoints are always loopback-only.
- **State-changing requests** from the bundled web UI include the `X-CommandHub-Client`
  header. No authentication is currently enforced.

### Common query parameters

Camera and stream routes share a common set of query parameters:

| Param       | Type    | Default   | Applies to                          |
| ----------- | ------- | --------- | ----------------------------------- |
| `res`       | string  | `640x480` | `WxH`, e.g. `1280x720`              |
| `fps`       | int     | `30`      | Frame rate                          |
| `quality`   | int     | `50`      | JPEG quality, `10..100`             |
| `grayscale` | boolean | `false`   | Monochrome / Grayscale streaming    |
| `bitrate`   | int     | `2000000` | H.264 bitrate in bits per second    |
| `minimal`   | bool    | `false`   | Hides the viewer chrome when `true` |

---

## Access Control

There is no login or bearer token anymore. `PrivacyManager` evaluates every request
against the saved access mode:

| Mode         | Loopback (on-device WebView) | Network clients |
| ------------ | ---------------------------- | --------------- |
| `ONLINE`     | allowed                      | allowed         |
| `LOCAL_ONLY` | allowed                      | blocked (403)   |
| `OFFLINE`    | allowed                      | blocked (403)   |

`/privacy` and `/api/privacy/*` are **always** loopback-only, in every access mode, so
privacy settings can only be viewed or changed on the device itself.

Individual feature toggles (camera, sensors, hardware, Bluetooth, UART, TCP, flashlight)
also block their endpoints when disabled. Toggle them from `GET /privacy` or
`POST /api/privacy/update`.

---

## Core

### `GET /`

Returns the Control Center web UI.

**Response:** `200 text/html`

---

## Privacy

### `GET /privacy`

Returns the Privacy & Access Control page. Loopback-only in every access mode.

### `GET /api/privacy/state`

Returns the current `PrivacyState` (access mode plus feature flags). Loopback-only in
every access mode.

### `POST /api/privacy/update`

Updates one feature flag or the access mode. Requires JSON or the
`X-CommandHub-Client` header. Loopback-only in every access mode.

```json
{ "feature": "camera", "enabled": false }
```

```json
{ "accessMode": "LOCAL_ONLY" }
```

**Response:** the updated `PrivacyState`.

---

## Settings

### `GET /api/settings/state`

Returns the current runtime settings.

```json
{
  "screenOn": true,
  "sensorFastest": false,
  "processingUrl": "http://127.0.0.1:5000/"
}
```

### `GET /api/settings/processing-url`

Returns the saved Linux/Termux processing-UI URL.

### `POST /api/settings/processing-url`

Saves the processing-UI URL. Accepts either a JSON body (`{"url":"http://..."}`) or an
`url` query parameter. Only `http://` and `https://` URLs on `127.0.0.1`, `localhost`,
`::1`, or the device's own LAN IP are accepted; others return `400`.

### `GET|POST /processing-ui` and `/processing-ui/{path...}`

Reverse proxy for the saved processing server. The browser stays on CommandHub and the
page, images, and API responses are fetched from the Termux server and returned through
CommandHub. Query strings, POST bodies, and upstream status/content types are forwarded;
hop-by-hop headers are stripped and HTML gets a `<base href="/processing-ui/">` tag.

### `POST /api/settings/publish-domain`

Re-publishes the mDNS/DNS-SD advertisement.

### `POST /api/settings/screen-on/toggle`

Toggles keep-screen-awake and returns the new state.

### `POST /api/settings/sensors-speed/toggle`

Toggles sensor sampling between UI rate and `SENSOR_DELAY_FASTEST` and returns the new
state.

---

## Camera

### `GET /camera`

Camera hub page listing available cameras.

**Response:** `200 text/html`

### `GET /camera/{id}`

Camera viewer page for a specific camera ID.

**Response:** `200 text/html`

### `GET /api/cameras`

Lists every camera the phone exposes, including physical and logical multi-camera sub-IDs.

**Response:** `200 application/json` — array of [`CameraInfo`](#camerainfo).

### `GET /stream/{id}`

MJPEG (`multipart/x-mixed-replace`) stream. Works with browser `<img>` tags and OpenCV `cv2.VideoCapture`.

```python
import cv2
cap = cv2.VideoCapture("http://<phone-ip>:8080/stream/0?res=640x480&fps=15&grayscale=true")
```

### `WS /camera-ws/{id}`

WebSocket streaming JPEG frames. Supports query parameters `res`, `fps`, `quality`, and
`grayscale`.

### `WS /h264-ws/{id}`

WebSocket streaming hardware-encoded H.264. Supports `res`, `fps`, `bitrate`, and
`grayscale`. The bundled viewer uses JPEG-over-WebSocket instead.

### `GET /api/camera/stats`

Returns real-time camera streaming performance metrics (current FPS, bitrate, dropped frames, viewers, zoom, exposure).

**Response:** `200 application/json` — [`CameraStats`](#camerastats).

### `GET /api/camera/capabilities`

Device-driven camera and codec capability probe. Query parameters:

- `cameraId`: camera ID, including logical/physical IDs such as `2:1` (default `0`)

Reports the device model, the camera's supported YUV output sizes with their minimum
frame durations, available auto-exposure FPS ranges, H.264 encoder size/rate support,
and the currently active pipeline and analyzed resolution. This is used to decide
which resolutions/rates a device can actually sustain instead of assuming them.

**Response:** `200 application/json` — [`CameraCapabilities`](#cameracapabilities).
`404 application/json` — `{"error": "..."}` when the camera ID is invalid.

### `POST /api/camera/control`

Remote camera control endpoint. Accepts query parameters:
- `zoom`: float (e.g. `1.5`)
- `exposure`: int (e.g. `1`)
- `torch`: boolean (`true`/`false`) — query parameter, NOT JSON body. Example: `POST /api/camera/control?torch=true`

**Response:** `200 application/json` — [`CameraControlResponse`](#cameracontrolresponse).

---

## Sensors

### `GET /sensors`

Sensor hub page listing the device's available sensors.

**Response:** `200 text/html`

### `GET /sensors/{type}`

Sensor viewer page for an Android sensor type constant.

**Response:** `200 text/html`

### `GET /api/sensors`

Lists the device's hardware sensors.

**Response:** `200 application/json` — array of [`SensorInfo`](#sensorinfo).

### `GET /api/sensors/{type}`

Returns the latest buffered reading for one sensor type. The response is
`{"id": <type>, "value": <SensorData>, "status": "ok"}` when data is available;
before the first reading, `value` is `null` and `status` is `"waiting_for_data"`.
See [`SensorReadingResponse`](#sensorreadingresponse).

### `WS /sensors-ws/{type}`

Streams live sensor readings for a specific sensor type constant.

**Response:** UTF-8 JSON [`SensorData`](#sensordata).

---

## Hardware Telemetry

### `GET /hardware`

Hardware and power dashboard page.

**Response:** `200 text/html`

### `GET /api/hardware`

Returns a snapshot of battery, power, thermal status, overheating flag, CPU usage, and RAM telemetry.

**Response:** `200 application/json` — [`HardwareTelemetry`](#hardwaretelemetry).

---

## Flashlight

### `GET /api/flashlight`, `POST /api/flashlight`, `POST /api/flashlight/toggle`

Reads or sets torch/flashlight state.

---

## UART Terminal

Talks to a USB serial device (Arduino, ESP32, Polargraph controller) through the phone's USB OTG port at 115200 baud.

### `WS /uart-ws`, `POST /uart-send`

Bidirectional UART communication endpoints.

All three terminal transports (UART, Bluetooth, TCP) forward text frames and
`POST ...-send` bodies to the attached device verbatim. The bundled terminal page
offers an optional client-side keepalive with a configurable payload and interval.
Automatic keepalives are sent as ordinary terminal data and are not echoed to the
on-page console.

---

## Bluetooth Terminal & TCP Console

### `GET /bluetooth`, `WS /bluetooth-ws`, `POST /bluetooth-send`, `POST /bluetooth-connect`
### `GET /tcp`, `WS /tcp-ws`, `POST /tcp-send`, `POST /tcp-connect`

`GET /api/bluetooth/devices` returns the paired devices as a JSON array of
`PairedDeviceInfo` objects, the same devices listed by `GET /bluetooth`.

**Response:** `200 application/json`

```json
[{"name": "ESP32", "address": "00:11:22:33:44:55"}]
```

The array is empty when Bluetooth is disabled, permission is missing, or no
devices are paired. The endpoint is blocked by the Bluetooth privacy toggle
and by non-loopback access in `LOCAL_ONLY`/`OFFLINE` modes.

---

## Data Schemas

### `PairedDeviceInfo`
| Field | Type | Description |
|---|---|---|
| `name` | string | Paired device name |
| `address` | string | Bluetooth MAC address |

### `CameraInfo`
| Field | Type | Description |
|---|---|---|
| `id` | string | Camera ID |
| `facing` | string | Front/back/external |
| `type` | string | Logical or physical |
| `focalLength` | float | Focal length |
| `isPhysical` | bool | Physical camera flag |
| `supportedResolutions` | array | Supported `{width, height}` pairs |

### `CameraStats`
| Field | Type | Description |
|---|---|---|
| `activeCameraId` | string? | Camera currently streaming |
| `resolution` | string? | Requested `WxH` |
| `analyzedResolution` | string? | Actual `WxH` delivered by the analyzer |
| `h264Pipeline` | string | `camerax` or `camera2-surface` |
| `targetFps` | int | Requested FPS |
| `selectedFpsRange` | string? | Applied `CONTROL_AE_TARGET_FPS_RANGE` (`lower-upper`) |
| `targetFpsApplied` | bool | Whether the AE FPS range was applied |
| `currentFps` | float | Actual measured output FPS |
| `analyzerFps` | float | Frames delivered by the analyzer per second |
| `encodedFps` | float | Frames encoded per second |
| `avgCopyUs` | float | Average YUV→NV12 copy duration in microseconds |
| `totalFramesCaptured` | long | Frames captured |
| `totalFramesDropped` | long | Total dropped frames |
| `throttleDrops` | long | Drops from frame-rate throttling |
| `encoderBusyDrops` | long | Drops while the encoder was busy |
| `queueDrops` | long | Drops from bounded flow/queue overflow |
| `totalBytesStreamed` | long | Bytes sent to viewers |
| `bitrateBps` | long | Throughput in bits per second |
| `activeViewers` | int | Active stream subscriber count |
| `zoomRatio` | float | Current zoom level |
| `minZoomRatio`, `maxZoomRatio` | float | Zoom range |
| `exposureIndex` | int | Current exposure compensation |
| `minExposureIndex`, `maxExposureIndex` | int | Exposure range |
| `torchEnabled` | bool | Torch state |

### `CameraCapabilities`
| Field | Type | Description |
|---|---|---|
| `deviceManufacturer`, `deviceModel` | string | `Build.MANUFACTURER` / `Build.MODEL` |
| `cameraId` | string | Probed camera ID |
| `facing` | string | Front/back/external |
| `type` | string | UltraWide/Wide/Telephoto inferred from focal length |
| `yuvOutputSizes` | array | [`YuvOutputSize`](#yuvoutputsize) entries |
| `aeAvailableFpsRanges` | array | [`FpsRange`](#fpsrange) entries |
| `h264Encoders` | array | [`H264EncoderCapabilities`](#h264encodercapabilities) entries |
| `activePipeline` | string | `idle`, `jpeg`, or `h264` |
| `analyzedResolution` | string? | Actual `WxH` delivered by the analyzer when streaming |

### `YuvOutputSize`
| Field | Type | Description |
|---|---|---|
| `width`, `height` | int | Supported `YUV_420_888` output size |
| `minFrameDurationNs` | long | `getOutputMinFrameDuration` in nanoseconds (`0` if unavailable) |

### `FpsRange`
| Field | Type | Description |
|---|---|---|
| `lower`, `upper` | int | Supported AE target FPS range |

### `H264EncoderCapabilities`
| Field | Type | Description |
|---|---|---|
| `name` | string | MediaCodec encoder name |
| `sizeAndRateSupport` | array | [`SizeRateSupport`](#sizeratesupport) entries |
| `supportedFrameRates` | array | [`FrameRateRangeForSize`](#frameraterangeforsize) entries |
| `colorFormats` | array | MediaCodec color format constants supported by the encoder |

### `SizeRateSupport`
| Field | Type | Description |
|---|---|---|
| `width`, `height` | int | Probed size |
| `fps` | int | Probed frame rate (15, 30, or 60) |
| `supported` | bool | `areSizeAndRateSupported` result |

### `FrameRateRangeForSize`
| Field | Type | Description |
|---|---|---|
| `width`, `height` | int | Probed size |
| `minFps`, `maxFps` | double | `getSupportedFrameRatesFor` range |

### `CameraControlResponse`
| Field | Type | Description |
|---|---|---|
| `success` | bool | Whether a zoom/exposure change was applied |
| `stats` | [`CameraStats`](#camerastats) | Camera state after the request |

### `SensorReadingResponse`
| Field | Type | Description |
|---|---|---|
| `id` | int | Android sensor type constant |
| `value` | [`SensorData`](#sensordata) or null | Latest buffered reading, null before the first reading |
| `status` | string | `"ok"` or `"waiting_for_data"` |

### `SensorInfo`
| Field | Type | Description |
|---|---|---|
| `id` | int | Sensor ID |
| `name` | string | Sensor name |
| `vendor` | string | Sensor vendor |
| `type` | int | Android sensor type constant |
| `stringType` | string | Android string type |

### `SensorData`
| Field | Type | Description |
|---|---|---|
| `type` | int | Android sensor type constant |
| `timestamp` | long | Sensor timestamp in nanoseconds |
| `values` | float[] | Sensor values in Android order |

### `HardwareTelemetry`
| Field | Type | Description |
|---|---|---|
| `batteryLevelPct` | int | Battery percentage |
| `batteryTempCelsius` | float | Battery temperature |
| `batteryVoltageV` | float | Battery voltage |
| `currentNowMa` | float | Instantaneous current in mA |
| `powerWatts` | float | Instantaneous power draw |
| `isCharging` | bool | Charging state |
| `chargingSource` | string | Charging source |
| `thermalStatus` | string | Thermal status |
| `isOverheating` | bool | Thermal throttling / overheating flag |
| `cpuUsagePct` | float | App CPU usage percentage |
| `ramUsedMb` | long | System RAM in use in MB (JVM heap when `ActivityManager` is unavailable) |
| `ramTotalMb` | long | Total system RAM in MB (JVM heap limit as fallback) |

---

## Errors

| Status | Meaning |
|---|---|
| `400 Bad Request` | Malformed JSON body or missing/invalid parameter |
| `404 Not Found` | Unknown camera ID (`/api/camera/capabilities`) |
| `503 Service Unavailable` | Camera provider not ready (`/api/cameras`) |
| WebSocket close | Missing/invalid path parameter or client disconnect |

---

## Quick Examples

**Stream Grayscale Camera in OpenCV:**
```python
import cv2
cap = cv2.VideoCapture("http://<phone-ip>:8080/stream/0?res=640x480&fps=15&grayscale=true")
```

**Stream the accelerometer over WebSocket (Android type `1`):**
```bash
npx wscat -c ws://<phone-ip>:8080/sensors-ws/1
```

**Toggle keep-screen-awake:**
```bash
curl -X POST http://<phone-ip>:8080/api/settings/screen-on/toggle
```

**Send G-Code to Polargraph over UART:**
```bash
curl -X POST http://<phone-ip>:8080/uart-send -d 'G28'
```
