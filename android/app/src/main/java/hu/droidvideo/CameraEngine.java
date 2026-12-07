package hu.droidvideo;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.hardware.camera2.*;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.*;
import android.os.*;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;
import org.json.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;

final class CameraEngine implements AutoCloseable {
    final HandlerThread thread = new HandlerThread("camera-engine");
    final Handler handler;
    private final Context activity;
    private volatile TextureView preview;
    private final android.view.OrientationEventListener orientationListener;
    private volatile int physicalDisplayRotation = -1;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<CameraCaptureSession, android.graphics.SurfaceTexture> retiredTextures = new HashMap<>();
    private final List<android.graphics.SurfaceTexture> pendingTextures = new ArrayList<>();
    private int sessionRevision;
    private volatile VideoServer wifiVideo;
    private volatile byte[] codecConfig;
    private final CameraManager manager;
    private final VideoServer video;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private CaptureRequest.Builder request;
    private MediaCodec encoder;
    private Surface encoderSurface, previewSurface;
    private CameraCharacteristics characteristics;
    private String cameraId = "", mode = "", error = "", phase = "idle";
    private String quality = "balanced"; // eco | balanced | studio
    private String whiteBalance = "auto";
    private boolean stabilization = true;
    private boolean mirror = false;
    private boolean phonePreviewEnabled = true;
    private boolean videoOnlyMode = false;
    private int rotationOverride = -1; // -1 = auto, or 0/90/180/270
    private float zoom = 1;
    // Pro manual camera controls + live CaptureResult readback
    private boolean manualFocusActive = false;
    private float manualFocusDistance = 0f;
    private boolean manualExposureActive = false;
    private int manualIso = 0;
    private long manualShutterNs = 0L;
    private boolean aeLock = false;
    private boolean awbLock = false;
    private volatile float liveFocusDistance = 0f;
    private volatile int liveIso = 0;
    private volatile long liveShutterNs = 0L;
    private int generation, rotation;
    private long frames, bytes, startNs;
    private int width, height, fps, bitrate;
    private int previewWidth, previewHeight;
    private JSONArray cachedCatalog;
    private boolean catalogEnglish;
    private Map<String, MediaCodecInfo.VideoCapabilities> hwAvcEncoders;
    private Map<String, MediaCodecInfo.VideoCapabilities> allAvcEncoders;
    private static final long KEY_FRAME_GAP_NS = 500_000_000L;
    private long lastKeyFrameNs;
    private boolean keyFramePending;

    CameraEngine(Context activity, TextureView preview) throws Exception {
        this.activity = activity;
        this.preview = preview;
        manager = activity.getSystemService(CameraManager.class);
        thread.start();
        handler = new Handler(thread.getLooper());
        video = new VideoServer(() -> handler.post(this::keyFrame));
        orientationListener = new android.view.OrientationEventListener(activity) {
            public void onOrientationChanged(int deg) {
                if (deg == ORIENTATION_UNKNOWN) return;
                int snapped = -1;
                if (deg >= 335 || deg <= 25) snapped = 0;
                else if (deg >= 65 && deg <= 115) snapped = 90;
                else if (deg >= 155 && deg <= 205) snapped = 180;
                else if (deg >= 245 && deg <= 295) snapped = 270;
                if (snapped < 0) return;
                int displayEquiv = (360 - snapped) % 360;
                if (displayEquiv != physicalDisplayRotation) {
                    physicalDisplayRotation = displayEquiv;
                    handler.post(() -> {
                        if (characteristics != null && rotationOverride == -1) {
                            int next = computeRotation();
                            if (rotation != next) rotation = next;
                        }
                    });
                }
            }
        };
    }

    void setWifiVideo(VideoServer server) {
        handler.post(() -> {
            wifiVideo = server;
            if (server != null && codecConfig != null) server.publish(2, 0, codecConfig);
            keyFrame();
        });
    }

    void requestKey() { handler.post(this::keyFrame); }

    void setVideoOnlyMode(boolean videoOnly) {
        handler.post(() -> {
            if (videoOnlyMode == videoOnly) return;
            videoOnlyMode = videoOnly;
            if (encoder != null && phase.equals("streaming")) {
                try {
                    MediaCodecInfo.VideoCapabilities caps = encoder.getCodecInfo().getCapabilitiesForType("video/avc").getVideoCapabilities();
                    bitrate = caps.getBitrateRange().clamp(computeBitrate(width, fps, quality));
                    Bundle params = new Bundle();
                    params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate);
                    encoder.setParameters(params);
                } catch (Exception ignored) {}
            }
        });
    }

    void refreshPreviewTransform() {
        handler.post(this::updatePreviewTransform);
    }

    void attachPreview(TextureView view) {
        handler.post(() -> {
            preview = view;
            if (camera != null && phonePreviewEnabled) {
                if (previewSurface == null && view != null && view.isAvailable()) {
                    try { createSession(generation, true); } catch (Exception e) { fail(e.getMessage()); }
                } else {
                    updatePreviewTransform();
                }
            }
        });
    }

    void detachPreview(android.graphics.SurfaceTexture texture) {
        handler.post(() -> {
            preview = null;
            if (texture != null) {
                if (session != null && previewSurface != null) retiredTextures.put(session, texture);
                else if (camera != null && previewSurface != null) pendingTextures.add(texture);
                else texture.release();
            }
            if (camera != null && previewSurface != null) {
                try { createSession(generation, false); } catch (Exception e) { fail(e.getMessage()); }
            }
        });
    }

    void publish(int flags, long timestamp, byte[] bytes) {
        if (flags == 2) codecConfig = bytes;
        video.publish(flags, timestamp, bytes);
        VideoServer current = wifiVideo;
        if (current != null) current.publish(flags, timestamp, bytes);
    }

    @SuppressWarnings("deprecation")
    private int displayRotation() {
        android.view.WindowManager wm = activity.getSystemService(android.view.WindowManager.class);
        if (wm == null || wm.getDefaultDisplay() == null) return 0;
        return wm.getDefaultDisplay().getRotation() * 90;
    }

    private int computeRotation() {
        if (rotationOverride == 0 || rotationOverride == 90 || rotationOverride == 180 || rotationOverride == 270) {
            return rotationOverride;
        }
        if (characteristics == null) return 0;
        // Follow physical gravity orientation even when Android system Auto-Rotate is turned off.
        int display = physicalDisplayRotation >= 0 ? physicalDisplayRotation : displayRotation();
        int sensor = Optional.ofNullable(characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION)).orElse(0);
        boolean front = Objects.equals(characteristics.get(CameraCharacteristics.LENS_FACING), CameraCharacteristics.LENS_FACING_FRONT);
        return (sensor + (front ? display : -display) + 360) % 360;
    }

    JSONObject call(String path, JSONObject body) throws Exception {
        FutureTask<JSONObject> task = new FutureTask<>(() -> {
            switch (path) {
                case "/status": return status();
                case "/cameras": return new JSONObject().put("cameras", catalog());
                case "/start": start(body.getString("cameraId"), body.getString("mode")); break;
                case "/stop": stop(); break;
                case "/control": control(body); break;
                case "/keyframe": keyFrame(); break;
                default: throw new IllegalArgumentException(UiText.choose(activity, "Unknown command", "Ismeretlen parancs"));
            }
            return status();
        });
        handler.post(task);
        try { return task.get(8, TimeUnit.SECONDS); }
        catch (ExecutionException e) { throw new Exception(e.getCause().getMessage(), e.getCause()); }
        catch (TimeoutException e) { task.cancel(false); throw new Exception(UiText.choose(activity, "Camera request timed out.", "A kamera nem válaszolt időben.")); }
    }

    /** Building a MediaCodecList is slow; cache hardware & fallback AVC encoder capabilities once. */
    private void ensureEncoders() {
        if (hwAvcEncoders != null) return;
        Map<String, MediaCodecInfo.VideoCapabilities> hw = new LinkedHashMap<>();
        Map<String, MediaCodecInfo.VideoCapabilities> all = new LinkedHashMap<>();
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder()) continue;
            try {
                MediaCodecInfo.VideoCapabilities caps = info.getCapabilitiesForType("video/avc").getVideoCapabilities();
                all.put(info.getName(), caps);
                boolean isHw = Build.VERSION.SDK_INT >= 29
                    ? info.isHardwareAccelerated()
                    : !(info.getName().startsWith("OMX.google.") || info.getName().startsWith("c2.android."));
                if (isHw) hw.put(info.getName(), caps);
            } catch (IllegalArgumentException ignored) {}
        }
        hwAvcEncoders = hw;
        allAvcEncoders = all;
    }

    private boolean encoderSupports(int w, int h, int f) {
        ensureEncoders();
        for (MediaCodecInfo.VideoCapabilities caps : hwAvcEncoders.values()) {
            if (caps.areSizeAndRateSupported(w, h, f)) return true;
        }
        // Fallback for older devices without a qualifying hardware AVC encoder at <= 720p30.
        if (w <= 1280 && h <= 720 && f <= 30) {
            for (MediaCodecInfo.VideoCapabilities caps : allAvcEncoders.values()) {
                if (caps.areSizeAndRateSupported(w, h, f)) return true;
            }
        }
        return false;
    }

    private String encoderName(int w, int h, int f) {
        ensureEncoders();
        for (Map.Entry<String, MediaCodecInfo.VideoCapabilities> entry : hwAvcEncoders.entrySet()) {
            if (entry.getValue().areSizeAndRateSupported(w, h, f)) return entry.getKey();
        }
        if (w <= 1280 && h <= 720 && f <= 30) {
            for (Map.Entry<String, MediaCodecInfo.VideoCapabilities> entry : allAvcEncoders.entrySet()) {
                if (entry.getValue().areSizeAndRateSupported(w, h, f)) return entry.getKey();
            }
        }
        throw new IllegalArgumentException(UiText.choose(activity, "No compatible H.264 encoder.", "Nincs megfelelő H.264-kódoló."));
    }

    private Range<Integer> fpsRange(CameraCharacteristics c, int target) {
        Range<Integer> best = null;
        Range<Integer> fallback = null;
        Range<Integer>[] ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges != null) {
            for (Range<Integer> r : ranges) {
                int upper = r.getUpper();
                int lower = r.getLower();
                // Some legacy Android 7-8 devices report FPS ranges scaled by 1000.
                int normUpper = upper > 1000 ? upper / 1000 : upper;
                int normLower = upper > 1000 ? lower / 1000 : lower;
                if (normUpper == target && (best == null || normLower > (best.getUpper() > 1000 ? best.getLower() / 1000 : best.getLower()))) {
                    best = r;
                } else if (target == 30 && normUpper >= 24 && normUpper <= 30 && (fallback == null || normUpper > (fallback.getUpper() > 1000 ? fallback.getUpper() / 1000 : fallback.getUpper()))) {
                    fallback = r;
                }
            }
        }
        return best != null ? best : fallback;
    }

    private boolean supportsStabilization(CameraCharacteristics c) {
        int[] ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        if (ois != null) for (int m : ois) if (m == CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) return true;
        int[] eis = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
        if (eis != null) for (int m : eis) if (m == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) return true;
        return false;
    }

    private JSONArray supportedWhiteBalances(CameraCharacteristics c) {
        JSONArray list = new JSONArray().put("auto");
        int[] modes = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES);
        if (modes == null) return list;
        Set<Integer> avail = new HashSet<>();
        for (int m : modes) avail.add(m);
        if (avail.contains(CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT)) list.put("daylight");
        if (avail.contains(CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT)) list.put("cloudy");
        if (avail.contains(CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT)) list.put("incandescent");
        if (avail.contains(CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT)) list.put("fluorescent");
        return list;
    }

    JSONArray catalog() throws Exception {
        if (activity.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            throw new IllegalStateException(UiText.choose(activity, "Allow camera access on the phone.", "Engedélyezd a kamerát a telefonon."));
        }
        if (cachedCatalog != null && catalogEnglish == UiText.english(activity)) return cachedCatalog;
        catalogEnglish = UiText.english(activity);
        JSONArray result = new JSONArray();
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics c = manager.getCameraCharacteristics(id);
            StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null || map.getOutputSizes(MediaCodec.class) == null) continue;
            List<Size> sizes = Arrays.asList(map.getOutputSizes(MediaCodec.class));
            JSONArray modes = new JSONArray();
            int[][] standardModes = new int[][]{
                {3840, 2160, 30}, {1920, 1080, 60}, {1920, 1080, 30},
                {1280, 720, 60}, {1280, 720, 30}, {960, 540, 30}
            };
            for (int[] m : standardModes) {
                Size size = new Size(m[0], m[1]);
                if (!sizes.contains(size) || fpsRange(c, m[2]) == null || !encoderSupports(m[0], m[1], m[2])) continue;
                long duration = map.getOutputMinFrameDuration(MediaCodec.class, size);
                if (duration == 0 && m[2] > 30) continue;
                if (duration > 0 && 1e9 / duration + 0.5 < m[2]) continue;
                modes.put(new JSONObject()
                    .put("id", m[0] + "x" + m[1] + "@" + m[2])
                    .put("label", (m[0] == 3840 ? "4K" : m[1] + "p") + " / " + m[2] + " fps")
                    .put("width", m[0]).put("height", m[1]).put("fps", m[2]));
            }
            // Fallback for older/low-resolution sensors (e.g. VGA/480p front cams) so no camera is left empty.
            if (modes.length() == 0 && fpsRange(c, 30) != null) {
                int[][] legacyModes = new int[][]{{854, 480, 30}, {720, 480, 30}, {640, 480, 30}, {640, 360, 30}};
                for (int[] m : legacyModes) {
                    Size size = new Size(m[0], m[1]);
                    if (sizes.contains(size) && encoderSupports(m[0], m[1], 30)) {
                        modes.put(new JSONObject()
                            .put("id", m[0] + "x" + m[1] + "@30")
                            .put("label", m[1] + "p / 30 fps")
                            .put("width", m[0]).put("height", m[1]).put("fps", 30));
                    }
                }
            }
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            String label = Objects.equals(facing, CameraCharacteristics.LENS_FACING_FRONT)
                ? UiText.choose(activity, "Front", "Előlapi")
                : UiText.choose(activity, "Rear", "Hátlapi");
            float[] focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            if (focal != null && focal.length > 0) label += String.format(Locale.ROOT, " · %.1f mm", focal[0]);
            float maxZoom = Optional.ofNullable(c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)).orElse(1f);
            float minZoom = 1;
            if (Build.VERSION.SDK_INT >= 30) {
                Range<Float> range = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                if (range != null) { minZoom = range.getLower(); maxZoom = range.getUpper(); }
            }
            Range<Integer> exposure = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            int[] af = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            boolean focus = af != null && Arrays.stream(af).anyMatch(v -> v == CaptureRequest.CONTROL_AF_MODE_AUTO);
            boolean afOff = af != null && Arrays.stream(af).anyMatch(v -> v == CaptureRequest.CONTROL_AF_MODE_OFF);
            float minFocusDist = Optional.ofNullable(c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)).orElse(0f);
            boolean manualFocusSupported = afOff && minFocusDist > 0f;
            int[] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
            boolean hasManualSensor = caps != null && Arrays.stream(caps).anyMatch(v -> v == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR);
            int[] aeModes = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES);
            boolean aeOff = aeModes != null && Arrays.stream(aeModes).anyMatch(v -> v == CaptureRequest.CONTROL_AE_MODE_OFF);
            Range<Integer> isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            Range<Long> shutterRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            // Many LIMITED mid-range/budget phones support CONTROL_AE_MODE_OFF + ISO/shutter without advertising MANUAL_SENSOR.
            boolean manualExposureSupported = (hasManualSensor || aeOff) && isoRange != null && shutterRange != null;
            boolean aeLockSupported = Boolean.TRUE.equals(c.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE));
            boolean awbLockSupported = Boolean.TRUE.equals(c.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE));
            Integer focusCal = c.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION);
            boolean focusCalibrated = focusCal != null && focusCal != CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED;
            result.put(new JSONObject()
                .put("id", id)
                .put("label", label + " [" + id + "]")
                .put("facing", Objects.equals(facing, CameraCharacteristics.LENS_FACING_FRONT) ? "front" : "rear")
                .put("modes", modes)
                .put("minZoom", minZoom).put("maxZoom", maxZoom)
                .put("focus", focus)
                .put("manualFocus", manualFocusSupported)
                .put("minFocusDistance", minFocusDist)
                .put("focusCalibrated", focusCalibrated)
                .put("manualExposure", manualExposureSupported)
                .put("isoMin", isoRange == null ? 0 : isoRange.getLower())
                .put("isoMax", isoRange == null ? 0 : isoRange.getUpper())
                .put("shutterMinNs", shutterRange == null ? 0L : shutterRange.getLower())
                .put("shutterMaxNs", shutterRange == null ? 0L : Math.min(shutterRange.getUpper(), 100_000_000L))
                .put("aeLockSupported", aeLockSupported)
                .put("awbLockSupported", awbLockSupported)
                .put("torch", Boolean.TRUE.equals(c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)))
                .put("stabilization", supportsStabilization(c))
                .put("whiteBalances", supportedWhiteBalances(c))
                .put("exposureMin", exposure == null ? 0 : exposure.getLower())
                .put("exposureMax", exposure == null ? 0 : exposure.getUpper()));
        }
        cachedCatalog = result;
        return result;
    }

    private int computeBitrate(int w, int f, String q) {
        int base;
        if (w >= 3840) base = 32_000_000;
        else if (w >= 1920) base = f >= 60 ? 20_000_000 : 12_000_000;
        else if (w >= 1280) base = f >= 60 ? 8_000_000 : 6_000_000;
        else base = 3_500_000;
        double mult = "eco".equals(q) ? 0.6 : "studio".equals(q) ? 1.45 : 1.0;
        // When phone mic is disabled, devote a little extra bitrate headroom to crisp video.
        if (videoOnlyMode && !"eco".equals(q)) mult *= 1.12;
        return (int) (base * mult);
    }

    private boolean supportsHighProfile(MediaCodecInfo.CodecCapabilities caps) {
        if (caps == null || caps.profileLevels == null) return false;
        for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
            if (pl.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh) return true;
        }
        return false;
    }

    private MediaFormat buildFormat(int w, int h, int f, int rate, boolean enhanced, MediaCodecInfo.CodecCapabilities caps) {
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", w, h);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, rate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, f);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        if (Build.VERSION.SDK_INT >= 29) format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        if (enhanced) {
            format.setInteger(MediaFormat.KEY_PRIORITY, 0); // realtime priority
            if (Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LATENCY, 1);
            if (supportsHighProfile(caps)) {
                format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
                int level = w >= 3840 ? MediaCodecInfo.CodecProfileLevel.AVCLevel51
                    : (w >= 1920 && f >= 60) ? MediaCodecInfo.CodecProfileLevel.AVCLevel42
                    : MediaCodecInfo.CodecProfileLevel.AVCLevel4;
                format.setInteger(MediaFormat.KEY_LEVEL, level);
            }
        }
        return format;
    }

    private void start(String id, String selectedMode) throws Exception {
        JSONObject chosen = null;
        JSONArray cameras = catalog();
        for (int i = 0; i < cameras.length(); i++) {
            JSONObject c = cameras.getJSONObject(i);
            if (!c.getString("id").equals(id)) continue;
            JSONArray modes = c.getJSONArray("modes");
            for (int j = 0; j < modes.length(); j++) {
                if (modes.getJSONObject(j).getString("id").equals(selectedMode)) chosen = modes.getJSONObject(j);
            }
        }
        if (chosen == null) {
            throw new IllegalArgumentException(UiText.choose(activity, "This camera does not support the selected mode.", "Ez a kamera nem támogatja a kiválasztott módot."));
        }
        stop();
        final int epoch = generation;
        cameraId = id;
        mode = selectedMode;
        error = "";
        phase = "starting";
        zoom = 1;
        width = chosen.getInt("width");
        height = chosen.getInt("height");
        fps = chosen.getInt("fps");
        bitrate = computeBitrate(width, fps, quality);
        characteristics = manager.getCameraCharacteristics(id);
        rotation = computeRotation();
        try {
            startEncoder(epoch);
            main.post(() -> { try { if (orientationListener.canDetectOrientation()) orientationListener.enable(); } catch (Exception ignored) {} });
            if (activity.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                throw new SecurityException(UiText.choose(activity, "Camera permission required", "Nincs kameraengedély"));
            }
            manager.openCamera(id, new CameraDevice.StateCallback() {
                public void onOpened(CameraDevice device) {
                    if (epoch != generation) { device.close(); return; }
                    camera = device;
                    try { createSession(epoch, phonePreviewEnabled); } catch (Exception e) { fail(e.getMessage()); }
                }
                public void onDisconnected(CameraDevice device) {
                    device.close();
                    if (epoch == generation) fail(UiText.choose(activity, "Camera disconnected.", "A kamera leválasztva."));
                }
                public void onError(CameraDevice device, int code) {
                    device.close();
                    if (epoch == generation) fail(UiText.choose(activity, "Camera error (", "Kamerahiba (") + code + UiText.choose(activity, "). Is another app using the camera?", "). Más alkalmazás használja?"));
                }
            }, handler);
            handler.postDelayed(() -> {
                if (epoch == generation && phase.equals("starting")) {
                    fail(UiText.choose(activity, "Camera startup timed out.", "A kamera indítása időtúllépés miatt leállt."));
                }
            }, 10000);
        } catch (Exception e) {
            fail(e.getMessage());
            throw e;
        }
    }

    private void applyCaptureTuning() {
        if (request == null || characteristics == null) return;
        // Stabilization (prefer OIS if present, else EIS).
        int[] ois = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        boolean hasOis = false;
        if (ois != null) for (int m : ois) if (m == CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) hasOis = true;
        int[] eis = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
        boolean hasEis = false;
        if (eis != null) for (int m : eis) if (m == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) hasEis = true;
        if (hasOis) {
            request.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, stabilization ? CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON : CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
            if (hasEis) request.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        } else if (hasEis) {
            request.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, stabilization ? CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON : CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        }
        // White balance.
        int wbMode = CaptureRequest.CONTROL_AWB_MODE_AUTO;
        if ("daylight".equals(whiteBalance)) wbMode = CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT;
        else if ("cloudy".equals(whiteBalance)) wbMode = CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT;
        else if ("incandescent".equals(whiteBalance)) wbMode = CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT;
        else if ("fluorescent".equals(whiteBalance)) wbMode = CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT;
        int[] awbModes = characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES);
        if (awbModes != null) {
            for (int m : awbModes) {
                if (m == wbMode) { request.set(CaptureRequest.CONTROL_AWB_MODE, wbMode); break; }
            }
        }
    }

    private void stopEncoder() {
        if (encoder != null) {
            try { encoder.stop(); } catch (Exception ignored) {}
            try { encoder.release(); } catch (Exception ignored) {}
            encoder = null;
        }
        if (encoderSurface != null) {
            try { encoderSurface.release(); } catch (Exception ignored) {}
            encoderSurface = null;
        }
        codecConfig = null;
        lastKeyFrameNs = 0;
    }

    private void startEncoder(int epoch) throws Exception {
        stopEncoder();
        final MediaCodec created = MediaCodec.createByCodecName(encoderName(width, height, fps));
        encoder = created;
        MediaCodecInfo.CodecCapabilities codecCaps = created.getCodecInfo().getCapabilitiesForType("video/avc");
        bitrate = codecCaps.getVideoCapabilities().getBitrateRange().clamp(computeBitrate(width, fps, quality));
        MediaCodec.Callback codecCallback = new MediaCodec.Callback() {
            public void onInputBufferAvailable(MediaCodec codec, int index) {}
            public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
                if (epoch != generation || codec != encoder) {
                    try { codec.releaseOutputBuffer(index, false); } catch (IllegalStateException ignored) {}
                    return;
                }
                try {
                    if (info.size > 0) {
                        ByteBuffer buffer = codec.getOutputBuffer(index);
                        if (buffer != null) {
                            buffer.position(info.offset);
                            buffer.limit(info.offset + info.size);
                            byte[] data = new byte[info.size];
                            buffer.get(data);
                            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                publish((info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 ? 1 : 0, info.presentationTimeUs, data);
                                frames++;
                                bytes += data.length;
                            }
                        }
                    }
                } catch (Exception e) {
                    fail(UiText.choose(activity, "Encoding error: ", "Kódolási hiba: ") + e.getMessage());
                } finally {
                    try { codec.releaseOutputBuffer(index, false); } catch (IllegalStateException ignored) {}
                }
            }
            public void onOutputFormatChanged(MediaCodec codec, MediaFormat f) {
                if (epoch != generation || codec != encoder) return;
                ByteBuffer sps = f.getByteBuffer("csd-0"), pps = f.getByteBuffer("csd-1");
                if (sps == null) {
                    fail(UiText.choose(activity, "Missing H.264 configuration.", "Hiányzó H.264 konfiguráció."));
                    return;
                }
                byte[] data = new byte[sps.remaining() + (pps == null ? 0 : pps.remaining())];
                int n = sps.remaining();
                sps.get(data, 0, n);
                if (pps != null) pps.get(data, n, pps.remaining());
                publish(2, 0, data);
            }
            public void onError(MediaCodec codec, MediaCodec.CodecException e) {
                if (epoch == generation && codec == encoder) fail(UiText.choose(activity, "Encoder: ", "Kódoló: ") + e.getDiagnosticInfo());
            }
        };
        created.setCallback(codecCallback, handler);
        // Try High Profile + low-latency first; gracefully fall back on older chipsets that reject extra keys.
        try {
            created.configure(buildFormat(width, height, fps, bitrate, true, codecCaps), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (Exception ignored) {
            created.reset();
            created.setCallback(codecCallback, handler);
            created.configure(buildFormat(width, height, fps, bitrate, false, codecCaps), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        }
        encoderSurface = created.createInputSurface();
        created.start();
    }

    @SuppressWarnings("deprecation")
    private void createSession(int epoch, boolean withPreview) throws Exception {
        final int revision = ++sessionRevision;
        final boolean rebuilding = session != null;
        CaptureRequest previous = request == null ? null : request.build();
        if (session != null) {
            try { session.stopRepeating(); } catch (Exception ignored) {}
            try { session.abortCaptures(); } catch (Exception ignored) {}
            session.close();
            session = null;
        }
        if (previewSurface != null) { previewSurface.release(); previewSurface = null; }
        // Recreate MediaCodec + InputSurface on session rebuilds so Qualcomm/Exynos HALs never suffer UBWC stride corruption.
        if (rebuilding || encoderSurface == null) {
            startEncoder(epoch);
        }
        request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
        request.addTarget(encoderSurface);
        List<Surface> surfaces = new ArrayList<>();
        surfaces.add(encoderSurface);
        StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (withPreview && phonePreviewEnabled && preview != null && preview.isAvailable() && map != null) {
            Size[] sizes = map.getOutputSizes(android.graphics.SurfaceTexture.class);
            Size best = null;
            if (sizes != null) for (Size s : sizes) {
                long duration = map.getOutputMinFrameDuration(android.graphics.SurfaceTexture.class, s);
                if (s.getWidth() <= 1280 && s.getHeight() <= 720 && Math.abs(s.getWidth() / (double) s.getHeight() - 16.0 / 9) < .03
                    && (duration > 0 ? 1e9 / duration + .5 >= fps : fps <= 30)
                    && (best == null || s.getWidth() > best.getWidth())) best = s;
            }
            // Fallback for older 4:3 or non-standard preview aspect ratios.
            if (best == null && sizes != null) for (Size s : sizes) {
                if (s.getWidth() <= 1280 && s.getHeight() <= 720 && (best == null || s.getWidth() * s.getHeight() > best.getWidth() * best.getHeight())) best = s;
            }
            if (best != null && preview.getSurfaceTexture() != null) {
                preview.getSurfaceTexture().setDefaultBufferSize(best.getWidth(), best.getHeight());
                previewWidth = best.getWidth();
                previewHeight = best.getHeight();
                updatePreviewTransform();
                previewSurface = new Surface(preview.getSurfaceTexture());
                surfaces.add(previewSurface);
                request.addTarget(previewSurface);
            }
        }
        Range<Integer> targetRange = fpsRange(characteristics, fps);
        if (targetRange != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetRange);
        setContinuousFocus();
        applyCaptureTuning();
        if (previous != null) {
            copySetting(previous, CaptureRequest.SCALER_CROP_REGION);
            if (Build.VERSION.SDK_INT >= 30) copySetting(previous, CaptureRequest.CONTROL_ZOOM_RATIO);
            copySetting(previous, CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION);
            copySetting(previous, CaptureRequest.FLASH_MODE);
            copySetting(previous, CaptureRequest.CONTROL_AF_MODE);
            copySetting(previous, CaptureRequest.CONTROL_AF_REGIONS);
            copySetting(previous, CaptureRequest.LENS_FOCUS_DISTANCE);
            copySetting(previous, CaptureRequest.CONTROL_AE_MODE);
            copySetting(previous, CaptureRequest.SENSOR_SENSITIVITY);
            copySetting(previous, CaptureRequest.SENSOR_EXPOSURE_TIME);
            copySetting(previous, CaptureRequest.CONTROL_AE_LOCK);
            copySetting(previous, CaptureRequest.CONTROL_AWB_LOCK);
        } else {
            applyProOverrides();
        }
        CameraCaptureSession.StateCallback callback = new CameraCaptureSession.StateCallback() {
            public void onConfigured(CameraCaptureSession s) {
                if (epoch != generation || revision != sessionRevision) { s.close(); return; }
                session = s;
                try {
                    repeat();
                    phase = "streaming";
                    if (startNs == 0) { startNs = System.nanoTime(); frames = 0; bytes = 0; }
                    keyFrame();
                } catch (Exception e) { fail(e.getMessage()); }
            }
            public void onConfigureFailed(CameraCaptureSession s) {
                s.close();
                if (epoch != generation || revision != sessionRevision) return;
                if (previewSurface != null) {
                    previewSurface.release();
                    previewSurface = null;
                    try { createSession(epoch, false); } catch (Exception e) { fail(e.getMessage()); }
                } else {
                    fail(UiText.choose(activity, "Phone rejected this video mode. Try lower resolution or frame rate.", "A telefon elutasította ezt a videómódot. Próbálj alacsonyabb felbontást vagy fps-t."));
                }
            }
            public void onClosed(CameraCaptureSession s) {
                android.graphics.SurfaceTexture texture = retiredTextures.remove(s);
                if (texture != null) texture.release();
                if (revision != sessionRevision) {
                    for (android.graphics.SurfaceTexture t : pendingTextures) t.release();
                    pendingTextures.clear();
                }
            }
        };
        if (Build.VERSION.SDK_INT >= 28) {
            android.hardware.camera2.params.SessionConfiguration config = new android.hardware.camera2.params.SessionConfiguration(
                android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR,
                surfaces.stream().map(android.hardware.camera2.params.OutputConfiguration::new).collect(java.util.stream.Collectors.toList()),
                handler::post, callback);
            config.setSessionParameters(request.build());
            camera.createCaptureSession(config);
        } else {
            camera.createCaptureSession(surfaces, callback, handler);
        }
    }

    private <T> void copySetting(CaptureRequest previous, CaptureRequest.Key<T> key) {
        T value = previous.get(key);
        if (value != null) request.set(key, value);
    }

    private void setContinuousFocus() {
        int[] modes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (modes == null) return;
        int selected = CaptureRequest.CONTROL_AF_MODE_OFF;
        for (int m : modes) if (m == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) selected = m;
        for (int m : modes) if (m == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) selected = m;
        request.set(CaptureRequest.CONTROL_AF_MODE, selected);
        request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
    }

    private final CameraCaptureSession.CaptureCallback telemetryCallback = new CameraCaptureSession.CaptureCallback() {
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult result) {
            Float fd = result.get(CaptureResult.LENS_FOCUS_DISTANCE);
            if (fd != null && Float.isFinite(fd)) liveFocusDistance = fd;
            Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
            if (iso != null && iso > 0) liveIso = iso;
            Long exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            if (exp != null && exp > 0) liveShutterNs = exp;
        }
    };

    private boolean supportsManualFocus() {
        if (characteristics == null) return false;
        int[] af = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        boolean afOff = af != null && Arrays.stream(af).anyMatch(v -> v == CaptureRequest.CONTROL_AF_MODE_OFF);
        float minDist = Optional.ofNullable(characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)).orElse(0f);
        return afOff && minDist > 0f;
    }

    private boolean supportsManualExposure() {
        if (characteristics == null) return false;
        int[] caps = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        boolean hasManual = caps != null && Arrays.stream(caps).anyMatch(v -> v == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR);
        int[] aeModes = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES);
        boolean aeOff = aeModes != null && Arrays.stream(aeModes).anyMatch(v -> v == CaptureRequest.CONTROL_AE_MODE_OFF);
        return (hasManual || aeOff)
            && characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) != null
            && characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) != null;
    }

    private void applyProOverrides() {
        if (request == null || characteristics == null) return;
        if (manualFocusActive && supportsManualFocus()) {
            float maxD = Optional.ofNullable(characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)).orElse(0f);
            manualFocusDistance = Math.max(0f, Math.min(maxD, manualFocusDistance));
            request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            request.set(CaptureRequest.CONTROL_AF_REGIONS, null);
            request.set(CaptureRequest.LENS_FOCUS_DISTANCE, manualFocusDistance);
        }
        if (manualExposureActive && supportsManualExposure()) {
            Range<Integer> isoRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            Range<Long> expRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            int fallbackIso = isoRange.clamp(Math.min(400, Math.max(isoRange.getLower(), 200)));
            int targetIso = manualIso > 0 ? manualIso : (liveIso > 0 ? liveIso : fallbackIso);
            long maxExp = Math.min(expRange.getUpper(), 100_000_000L);
            long defaultExp = liveShutterNs > 0 ? liveShutterNs : (1_000_000_000L / Math.max(24, fps));
            long targetExp = manualShutterNs > 0 ? manualShutterNs : defaultExp;
            manualIso = isoRange.clamp(targetIso);
            manualShutterNs = Math.max(expRange.getLower(), Math.min(maxExp, targetExp));
            request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            request.set(CaptureRequest.CONTROL_AE_LOCK, false);
            request.set(CaptureRequest.SENSOR_SENSITIVITY, manualIso);
            request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, manualShutterNs);
            Long maxDur = characteristics.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION);
            long frameDur = Math.max(manualShutterNs, 1_000_000_000L / Math.max(15, fps));
            if (maxDur != null && maxDur > 0) frameDur = Math.min(frameDur, maxDur);
            try { request.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDur); } catch (Exception ignored) {}
        } else {
            request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            if (Boolean.TRUE.equals(characteristics.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE))) {
                request.set(CaptureRequest.CONTROL_AE_LOCK, aeLock);
            }
        }
        if (Boolean.TRUE.equals(characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE))) {
            request.set(CaptureRequest.CONTROL_AWB_LOCK, awbLock);
        }
    }

    private void repeat() throws CameraAccessException {
        session.setRepeatingRequest(request.build(), telemetryCallback, handler);
    }

    private void control(JSONObject body) throws Exception {
        // Settings that may also be adjusted before starting video.
        boolean needsSessionRebuild = false;
        if (body.has("quality")) {
            String q = body.getString("quality");
            if (!q.equals("eco") && !q.equals("balanced") && !q.equals("studio")) throw new IllegalArgumentException("Invalid quality preset");
            quality = q;
            if (encoder != null && phase.equals("streaming")) {
                MediaCodecInfo.VideoCapabilities caps = encoder.getCodecInfo().getCapabilitiesForType("video/avc").getVideoCapabilities();
                bitrate = caps.getBitrateRange().clamp(computeBitrate(width, fps, quality));
                Bundle params = new Bundle();
                params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate);
                try { encoder.setParameters(params); } catch (IllegalStateException ignored) {}
            }
        }
        if (body.has("mirror")) {
            mirror = body.getBoolean("mirror");
            updatePreviewTransform();
        }
        if (body.has("rotationOverride")) {
            int r = body.getInt("rotationOverride");
            if (r != -1 && r != 0 && r != 90 && r != 180 && r != 270) throw new IllegalArgumentException("Invalid rotation");
            rotationOverride = r;
            rotation = computeRotation();
            updatePreviewTransform();
        }
        if (body.has("phonePreview")) {
            boolean want = body.getBoolean("phonePreview");
            if (want != phonePreviewEnabled) {
                phonePreviewEnabled = want;
                needsSessionRebuild = true;
            }
        }
        if (body.has("stabilization")) {
            stabilization = body.getBoolean("stabilization");
        }
        if (body.has("whiteBalance")) {
            whiteBalance = body.getString("whiteBalance");
        }

        boolean hasLiveOnly = body.has("zoom") || body.has("exposure") || body.has("torch") || body.has("autofocus") || body.has("focusX")
            || body.has("focusDistance") || body.has("manualExposure") || body.has("iso") || body.has("shutterNs")
            || body.has("aeLock") || body.has("awbLock") || body.has("lockAll");
        if (!phase.equals("streaming") || request == null || session == null) {
            if (hasLiveOnly) throw new IllegalStateException(UiText.choose(activity, "Start video first.", "Először indítsd el az élőképet."));
            return;
        }
        if (needsSessionRebuild && camera != null) {
            createSession(generation, phonePreviewEnabled);
            return;
        }
        if (body.has("stabilization") || body.has("whiteBalance")) {
            applyCaptureTuning();
        }
        if (body.has("zoom")) {
            float value = (float) body.getDouble("zoom");
            if (!Float.isFinite(value)) throw new IllegalArgumentException(UiText.choose(activity, "Invalid zoom", "Érvénytelen zoom"));
            Range<Float> range = Build.VERSION.SDK_INT >= 30 ? characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) : null;
            if (Build.VERSION.SDK_INT >= 30 && range != null) {
                zoom = range.clamp(value);
                request.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
            } else {
                zoom = Math.max(1, Math.min(Optional.ofNullable(characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)).orElse(1f), value));
                Rect sensor = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                int w = Math.round(sensor.width() / zoom), h = Math.round(sensor.height() / zoom);
                request.set(CaptureRequest.SCALER_CROP_REGION, new Rect(sensor.centerX() - w / 2, sensor.centerY() - h / 2, sensor.centerX() + w / 2, sensor.centerY() + h / 2));
            }
        }
        if (body.has("exposure")) {
            Range<Integer> range = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            if (range != null) request.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, range.clamp(body.getInt("exposure")));
        }
        if (body.has("torch")) {
            if (!Boolean.TRUE.equals(characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) {
                throw new IllegalArgumentException(UiText.choose(activity, "This camera has no torch.", "Ennek a kamerának nincs vakuja."));
            }
            request.set(CaptureRequest.FLASH_MODE, body.getBoolean("torch") ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
        }
        if (body.optBoolean("autofocus", false)) {
            manualFocusActive = false;
            setContinuousFocus();
            request.set(CaptureRequest.CONTROL_AF_REGIONS, null);
        }
        if (body.has("focusDistance")) {
            double fd = body.getDouble("focusDistance");
            if (!Double.isFinite(fd)) throw new IllegalArgumentException(UiText.choose(activity, "Invalid focus distance", "Érvénytelen fókusztávolság"));
            if (fd < 0) {
                manualFocusActive = false;
                setContinuousFocus();
                request.set(CaptureRequest.CONTROL_AF_REGIONS, null);
            } else {
                if (!supportsManualFocus()) {
                    throw new IllegalArgumentException(UiText.choose(activity, "This lens does not support manual focus.", "Ez az objektív nem támogatja a manuális fókuszt."));
                }
                manualFocusActive = true;
                manualFocusDistance = (float) fd;
                applyProOverrides();
            }
        }
        if (body.has("manualExposure")) {
            boolean wantManual = body.getBoolean("manualExposure");
            if (wantManual && !supportsManualExposure()) {
                throw new IllegalArgumentException(UiText.choose(activity, "This lens does not support manual ISO/shutter.", "Ez az objektív nem támogatja a manuális ISO/zársebességet."));
            }
            manualExposureActive = wantManual;
            if (wantManual) {
                if (manualIso <= 0) manualIso = liveIso;
                if (manualShutterNs <= 0) manualShutterNs = liveShutterNs;
            }
            applyProOverrides();
        }
        if (body.has("iso")) {
            if (!supportsManualExposure()) throw new IllegalArgumentException(UiText.choose(activity, "Manual ISO not supported on this lens.", "A manuális ISO nem támogatott ezen az objektíven."));
            manualExposureActive = true;
            manualIso = body.getInt("iso");
            if (manualShutterNs <= 0) manualShutterNs = liveShutterNs;
            applyProOverrides();
        }
        if (body.has("shutterNs")) {
            if (!supportsManualExposure()) throw new IllegalArgumentException(UiText.choose(activity, "Manual shutter not supported on this lens.", "A manuális zársebesség nem támogatott ezen az objektíven."));
            manualExposureActive = true;
            manualShutterNs = body.getLong("shutterNs");
            if (manualIso <= 0) manualIso = liveIso;
            applyProOverrides();
        }
        if (body.has("aeLock")) {
            aeLock = body.getBoolean("aeLock");
            if (aeLock) manualExposureActive = false;
            applyProOverrides();
        }
        if (body.has("awbLock")) {
            awbLock = body.getBoolean("awbLock");
            applyProOverrides();
        }
        if (body.has("lockAll")) {
            boolean lock = body.getBoolean("lockAll");
            if (lock) {
                if (supportsManualFocus()) {
                    manualFocusActive = true;
                    manualFocusDistance = liveFocusDistance;
                } else {
                    // Fallback for LEGACY/LIMITED phones without LENS_FOCUS_DISTANCE: lock autofocus with AF_MODE_AUTO.
                    int[] af = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                    if (af != null && Arrays.stream(af).anyMatch(v -> v == CaptureRequest.CONTROL_AF_MODE_AUTO)) {
                        request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                        request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                        try { session.capture(request.build(), null, handler); } catch (Exception ignored) {}
                        request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                    }
                }
                if (supportsManualExposure()) {
                    manualExposureActive = true;
                    manualIso = liveIso;
                    manualShutterNs = liveShutterNs;
                    aeLock = false;
                } else if (Boolean.TRUE.equals(characteristics.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE))) {
                    aeLock = true;
                }
                if (Boolean.TRUE.equals(characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE))) {
                    awbLock = true;
                }
                applyProOverrides();
            } else {
                manualFocusActive = false;
                manualExposureActive = false;
                aeLock = false;
                awbLock = false;
                setContinuousFocus();
                request.set(CaptureRequest.CONTROL_AF_REGIONS, null);
                Range<Integer> expComp = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
                if (expComp != null) request.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 0);
                applyProOverrides();
            }
        }
        repeat();
        if (body.has("focusX")) {
            manualFocusActive = false;
            int[] af = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            if (af == null || Arrays.stream(af).noneMatch(v -> v == CaptureRequest.CONTROL_AF_MODE_AUTO)) {
                throw new IllegalArgumentException(UiText.choose(activity, "This lens has fixed focus.", "Ez az objektív fix fókuszú."));
            }
            Rect crop = request.get(CaptureRequest.SCALER_CROP_REGION);
            if (crop == null || (Build.VERSION.SDK_INT >= 30 && request.get(CaptureRequest.CONTROL_ZOOM_RATIO) != null)) {
                crop = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            }
            int cw = crop.width(), ch = Math.round(cw * height / (float) width);
            if (ch > crop.height()) { ch = crop.height(); cw = Math.round(ch * width / (float) height); }
            Rect visible = new Rect(crop.centerX() - cw / 2, crop.centerY() - ch / 2, crop.centerX() + cw / 2, crop.centerY() + ch / 2);
            int side = Math.max(16, Math.min(cw, ch) / 12);
            double fx = body.getDouble("focusX"), fy = body.getDouble("focusY");
            if (!Double.isFinite(fx) || !Double.isFinite(fy)) {
                throw new IllegalArgumentException(UiText.choose(activity, "Invalid focus point", "Érvénytelen fókuszpont"));
            }
            int x = visible.left + (int) (Math.max(0, Math.min(1, fx)) * cw);
            int y = visible.top + (int) (Math.max(0, Math.min(1, fy)) * ch);
            x = Math.max(visible.left, Math.min(x - side / 2, visible.right - side));
            y = Math.max(visible.top, Math.min(y - side / 2, visible.bottom - side));
            request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
            if (Optional.ofNullable(characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF)).orElse(0) > 0) {
                request.set(CaptureRequest.CONTROL_AF_REGIONS, new MeteringRectangle[]{new MeteringRectangle(x, y, side, side, 1000)});
            }
            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
            session.capture(request.build(), null, handler);
            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
            repeat();
        }
    }

    private void keyFrame() {
        if (encoder == null) return;
        long wait = lastKeyFrameNs + KEY_FRAME_GAP_NS - System.nanoTime();
        if (lastKeyFrameNs != 0 && wait > 0) {
            if (!keyFramePending) {
                keyFramePending = true;
                handler.postDelayed(() -> { keyFramePending = false; keyFrame(); }, wait / 1_000_000L + 1);
            }
            return;
        }
        lastKeyFrameNs = System.nanoTime();
        try {
            Bundle params = new Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            encoder.setParameters(params);
        } catch (IllegalStateException ignored) {}
    }

    private void updatePreviewTransform() {
        final int displayRot = displayRotation();
        final int sensor = characteristics == null ? 0 : Optional.ofNullable(characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION)).orElse(0);
        final int pw = previewWidth, ph = previewHeight;
        final boolean flip = mirror;
        TextureView target = preview;
        if (target == null) return;
        main.post(() -> {
            if (target != preview) return;
            int vw = target.getWidth(), vh = target.getHeight();
            if (vw == 0 || vh == 0 || pw == 0 || ph == 0) return;
            // Camera2 SurfaceTexture already applies SENSOR_ORIENTATION before TextureView stretches to (vw, vh).
            boolean sensorTurn = sensor % 180 != 0;
            float bufW = sensorTurn ? ph : pw;
            float bufH = sensorTurn ? pw : ph;
            int previewAngle = (360 - displayRot) % 360;
            boolean dispTurn = previewAngle % 180 != 0;
            float shownW = dispTurn ? bufH : bufW;
            float shownH = dispTurn ? bufW : bufH;
            float fit = Math.min(vw / shownW, vh / shownH);
            android.graphics.Matrix matrix = new android.graphics.Matrix();
            matrix.setScale(bufW / vw, bufH / vh);
            matrix.postTranslate(-bufW / 2f, -bufH / 2f);
            if (previewAngle != 0) matrix.postRotate(previewAngle);
            matrix.postScale(flip ? -fit : fit, fit);
            matrix.postTranslate(vw / 2f, vh / 2f);
            target.setTransform(matrix);
        });
    }

    private JSONObject status() throws JSONException {
        if (characteristics != null) {
            int next = computeRotation();
            if (rotation != next) { rotation = next; updatePreviewTransform(); }
        }
        double elapsed = startNs == 0 ? 0 : (System.nanoTime() - startNs) / 1e9;
        int batteryPct = -1;
        boolean charging = false;
        double batteryTempC = 0;
        try {
            Intent batt = activity.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (batt != null) {
                int lvl = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (lvl >= 0 && scale > 0) batteryPct = Math.round(lvl * 100f / scale);
                int plugged = batt.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                charging = plugged != 0;
                int temp = batt.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
                batteryTempC = temp / 10.0;
            }
        } catch (Exception ignored) {}
        return new JSONObject()
            .put("phase", phase).put("error", error).put("cameraId", cameraId).put("mode", mode)
            .put("width", width).put("height", height).put("targetFps", fps).put("rotation", rotation)
            .put("sensorOrientation", characteristics == null ? 0 : Optional.ofNullable(characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION)).orElse(0))
            .put("rotationOverride", rotationOverride).put("mirror", mirror)
            .put("quality", quality).put("stabilization", stabilization).put("whiteBalance", whiteBalance)
            .put("phonePreview", previewSurface != null).put("phonePreviewEnabled", phonePreviewEnabled)
            .put("zoom", zoom)
            .put("exposure", request == null ? 0 : Optional.ofNullable(request.get(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION)).orElse(0))
            .put("torch", request != null && Objects.equals(request.get(CaptureRequest.FLASH_MODE), CaptureRequest.FLASH_MODE_TORCH))
            .put("autofocus", !manualFocusActive && (request == null || !Objects.equals(request.get(CaptureRequest.CONTROL_AF_MODE), CaptureRequest.CONTROL_AF_MODE_AUTO)))
            .put("manualFocus", manualFocusActive)
            .put("focusDistance", manualFocusActive ? manualFocusDistance : liveFocusDistance)
            .put("manualExposure", manualExposureActive)
            .put("iso", manualExposureActive ? manualIso : liveIso)
            .put("shutterNs", manualExposureActive ? manualShutterNs : liveShutterNs)
            .put("aeLock", aeLock)
            .put("awbLock", awbLock)
            .put("frames", frames)
            .put("measuredFps", phase.equals("streaming") && elapsed > 0 ? frames / elapsed : 0)
            .put("mbps", phase.equals("streaming") && elapsed > 0 ? bytes * 8 / elapsed / 1e6 : 0)
            .put("bitrate", bitrate)
            .put("batteryPct", batteryPct).put("charging", charging).put("batteryTempC", batteryTempC);
    }

    private void fail(String message) {
        stop();
        error = message == null ? UiText.choose(activity, "Unknown camera error", "Ismeretlen kamerahiba") : message;
        phase = "error";
    }

    private void stop() {
        generation++;
        sessionRevision++;
        main.post(() -> { try { orientationListener.disable(); } catch (Exception ignored) {} });
        physicalDisplayRotation = -1;
        if (session != null) { session.close(); session = null; }
        if (camera != null) { camera.close(); camera = null; }
        stopEncoder();
        if (previewSurface != null) { previewSurface.release(); previewSurface = null; }
        request = null;
        manualFocusActive = false;
        manualExposureActive = false;
        aeLock = false;
        awbLock = false;
        manualIso = 0;
        manualShutterNs = 0L;
        liveFocusDistance = 0f;
        liveIso = 0;
        liveShutterNs = 0L;
        phase = "idle";
        frames = 0;
        bytes = 0;
        startNs = 0;
        video.reset();
        if (wifiVideo != null) wifiVideo.reset();
    }

    public void close() {
        handler.post(() -> { stop(); video.close(); thread.quitSafely(); });
    }
}
