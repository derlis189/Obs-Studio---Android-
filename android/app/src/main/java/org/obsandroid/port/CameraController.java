package org.obsandroid.port;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.Face;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.SensorManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import android.view.OrientationEventListener;
import android.view.WindowManager;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

final class CameraController {
    private static volatile CameraController sFaceCamera;
    private static final int GPU_READER_MAX_IMAGES = 6;
    static final int CAPTURE_MODE_SURFACE_TEXTURE = 0;
    static final int CAPTURE_MODE_YUV_CPU = 1;
    static final int CAPTURE_MODE_PRIVATE_AHB = 2;
    private final String routedId;
    private final boolean concurrent;
    private final CountDownLatch deviceClosed = new CountDownLatch(1);
    private volatile boolean openRequested;
    private Runnable onDeviceOpened;
    private Runnable pendingConfiguration;
    private final Context context;
    private final Runnable failure;
    private final HandlerThread thread = new HandlerThread("OBS-Camera2");
    private Handler handler;
    private volatile boolean stopped;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private SurfaceTexture surfaceTexture;
    private Surface surfaceTextureSurface;
    private int activeWidth;
    private int activeHeight;
    private CameraCharacteristics characteristics;
    private CaptureRequest.Builder request;
    private final OrientationEventListener orientationListener;
    private String requestedDeviceId;
    private String physicalCameraId;
    private int requestedHeight = 1080;
    private int requestedFps = 30;
    private int requestedCaptureMode = CAPTURE_MODE_SURFACE_TEXTURE;
    private int activeCaptureMode = CAPTURE_MODE_SURFACE_TEXTURE;
    private boolean surfaceTextureFallbackTriggered;
    private int surfaceTextureConsecutiveFailures;
    private int activeImageFormat = ImageFormat.YUV_420_888;
    private int activeFps = 30;
    private Range<Integer> normalRate, idleRate, liveRate;
    private long nextRateCheck;
    private static final long STANDBY_REFRESH_INTERVAL_NS = 500_000_000L; // 2 fps GPU heartbeat while hidden
    private boolean liveAt30;
    private boolean slowed;
    private volatile boolean hiddenStandby;
    private volatile long nextStandbyNs;
    private volatile boolean hasDeliveredFrame;
    private String lastConfigSpec;
    private float lastConfigZoom = Float.NaN;
    private int lastConfigExposure = Integer.MIN_VALUE;

    void setStandby(boolean standby) {
        if (hiddenStandby == standby) return;
        hiddenStandby = standby;
        // Clear cached accelerometer orientation across standby transitions so returning
        // with the phone lying flat consults Display.getRotation() instead of stale angle.
        deviceOrientationDegrees = -1;
        if (standby) {
            orientationListener.disable();
        } else {
            nextStandbyNs = 0L;
            nextPreviewNs = 0L;
            if (!stopped && orientationListener.canDetectOrientation()) orientationListener.enable();
        }
        pacePreview(standby || CaptureService.cameraIdle());
    }

    void pacePreview(boolean idle) {
        Handler h = handler;
        if (h == null || stopped) return;
        h.post(() -> {
            if (stopped || session == null || request == null || normalRate == null || idleRate == null) return;
            boolean vtuberActive = front && VtuberSourceManager.isFaceTrackingNeeded();
            boolean wantStandby = hiddenStandby && !faceDetectActive && !vtuberActive;
            boolean slow = !manualExposureActive && !faceDetectActive && !vtuberActive
                    && (wantStandby || (idle && CaptureService.cameraIdle()
                        && !FloatingSceneOverlay.isExpanded() && !CaptureService.outputBusy()));
            if (slow == slowed) return;
            Range<Integer> target = slow ? idleRate : (liveAt30 ? liveRate : normalRate);
            try {
                request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, target);
                session.setRepeatingRequest(request.build(), faceDetectActive ? faceCallback : null, handler);
                slowed = slow;
                if (slow) h.postDelayed(() -> {
                    if (!stopped && slowed && reader != null
                            && (hiddenStandby || (CaptureService.cameraIdle() && !CaptureService.outputBusy()))) {
                        try { reader.discardFreeBuffers(); }
                        catch (IllegalStateException closed) { /* Reader replaced during reconfiguration. */ }
                    }
                }, 2000);
                Log.i("ObsCamera", "Preview AE range " + target + " idle=" + slow + " standby=" + wantStandby);
            } catch (Exception error) {
                request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, slowed ? idleRate : (liveAt30 ? liveRate : normalRate));
                Log.w("ObsCamera", "Could not change preview rate", error);
                if (!slow && !stopped) h.postDelayed(() -> pacePreview(false), 250);
            }
        });
    }
    private Integer templateAf;
    private Integer templateAe;
    private Integer templateAwb;
    private boolean manualExposureActive;
    private boolean manualFocusActive;
    private ManualControls manualControls;

    private static final class ManualControls {
        final int focusMillidiopters, exposureUs, iso, awb;
        ManualControls(int focusMillidiopters, int exposureUs, int iso, int awb) {
            this.focusMillidiopters = focusMillidiopters;
            this.exposureUs = exposureUs;
            this.iso = iso;
            this.awb = awb;
        }
    }

    private static int controlsSeparator(String spec) {
        int identityEnd = spec.indexOf('@');
        return identityEnd < 0 ? -1 : spec.indexOf('#', identityEnd);
    }

    static String captureIdentity(String spec) {
        int split = controlsSeparator(spec);
        return split < 0 ? spec : spec.substring(0, split);
    }

    private static ManualControls parseManualControls(String spec) {
        int split = controlsSeparator(spec);
        if (split >= 0) {
            String[] values = spec.substring(split + 1).split(":", -1);
            if (values.length == 4) {
                try {
                    return new ManualControls(Integer.parseInt(values[0]), Integer.parseInt(values[1]),
                        Integer.parseInt(values[2]), Integer.parseInt(values[3]));
                } catch (NumberFormatException ignored) {}
            }
        }
        return new ManualControls(-1, 0, 0, CaptureRequest.CONTROL_AWB_MODE_AUTO);
    }
    private boolean front;
    private volatile boolean cpuReadEnabled;
    private volatile boolean faceDetectActive;
    private volatile float targetZoom = 1.0f;
    private volatile int targetExposure = 0;
    private volatile boolean targetStabilization = false;
    private volatile boolean targetAeLock = false;
    private volatile boolean targetTorch = false;
    private boolean realtime;
    private int rotation;
    private volatile int deviceOrientationDegrees = -1;
    private boolean loggedDataSpace;
    private final AtomicInteger inFlightImages = new AtomicInteger();
    private int readerMaxImages = 8;
    private long lastBusyDropLogMs;
    private long nextPreviewNs;
    private Runnable onOpenedCallback;

    void setOnOpenedCallback(Runnable callback) { this.onOpenedCallback = callback; }
    void setOnDeviceOpenedCallback(Runnable callback) { this.onDeviceOpened = callback; }

    void configureOpenedDevice() {
        if (handler == null) return;
        handler.post(() -> {
            if (stopped || pendingConfiguration == null) return;
            Runnable configure = pendingConfiguration;
            pendingConfiguration = null;
            configure.run();
        });
    }

    CameraController(Context context, boolean front, Runnable failure) {
        this(context, front ? "front" : "default", 1.0f, 0, failure);
    }

    private void decodeControls(int raw) {
        if ((raw & 0x1000) != 0) {
            this.targetExposure = (raw & 0xFF) - 64;
            this.targetStabilization = (raw & 0x100) != 0;
            this.targetAeLock = (raw & 0x200) != 0;
            this.targetTorch = (raw & 0x400) != 0;
        } else {
            this.targetExposure = raw;
        }
    }

    CameraController(Context context, String deviceId, float initialZoom, int initialExposure, Runnable failure) {
        this(context, deviceId, initialZoom, initialExposure, failure, null, false);
    }

    static int parseCaptureMode(String spec) {
        if (spec == null || spec.isEmpty()) return CAPTURE_MODE_SURFACE_TEXTURE;
        String raw = captureIdentity(spec);
        int at = raw.indexOf('@');
        if (at < 0) return CAPTURE_MODE_SURFACE_TEXTURE;
        String[] parts = raw.substring(at + 1).split(":", -1);
        if (parts.length >= 3 && !parts[2].isEmpty()) {
            try {
                int mode = Integer.parseInt(parts[2]);
                if (mode >= CAPTURE_MODE_SURFACE_TEXTURE && mode <= CAPTURE_MODE_PRIVATE_AHB) {
                    return mode;
                }
            } catch (NumberFormatException ignored) {}
        }
        return CAPTURE_MODE_SURFACE_TEXTURE;
    }

    CameraController(Context context, String deviceId, float initialZoom, int initialExposure,
                     Runnable failure, String routedId, boolean concurrent) {
        this.context = context;
        this.routedId = routedId;
        this.concurrent = concurrent;
        String raw = (deviceId == null || deviceId.isEmpty()) ? "default" : deviceId;
        manualControls = parseManualControls(raw);
        this.requestedCaptureMode = parseCaptureMode(raw);
        raw = captureIdentity(raw);
        int at = raw.indexOf('@');
        if (at >= 0) {
            this.requestedDeviceId = raw.substring(0, at);
            if (this.requestedDeviceId.isEmpty()) this.requestedDeviceId = "default";
            String[] parts = raw.substring(at + 1).split(":", -1);
            if (parts.length >= 1 && !parts[0].isEmpty()) {
                try { this.requestedHeight = Integer.parseInt(parts[0]); } catch (NumberFormatException ignored) {}
            }
            if (parts.length >= 2 && !parts[1].isEmpty()) {
                try { this.requestedFps = Integer.parseInt(parts[1]); } catch (NumberFormatException ignored) {}
            }
        } else {
            this.requestedDeviceId = raw;
        }
        if (this.requestedFps != 60) this.requestedFps = 30;
        this.front = "front".equals(this.requestedDeviceId);
        this.targetZoom = Math.max(0.5f, initialZoom);
        decodeControls(initialExposure);
        this.lastConfigSpec = (deviceId == null || deviceId.isEmpty()) ? "default" : deviceId;
        this.lastConfigZoom = this.targetZoom;
        this.lastConfigExposure = initialExposure;
        this.failure = failure;
        this.orientationListener = new OrientationEventListener(context, SensorManager.SENSOR_DELAY_NORMAL) {
            @Override public void onOrientationChanged(int orientation) {
                if (orientation == ORIENTATION_UNKNOWN) return;
                int previous = deviceOrientationDegrees;
                int distance = previous < 0 ? 180 : Math.abs(previous - orientation);
                // Leave a margin around the diagonal so the preview does not flip back and forth.
                if (Math.min(distance, 360 - distance) > 55) {
                    deviceOrientationDegrees = ((orientation + 45) / 90 * 90) % 360;
                }
            }
        };
    }

    private static volatile String sCachedCamerasList = null;
    private static volatile long sCachedCamerasAtMs = 0L;

    static String listCameras(Context context) {
        long now = SystemClock.elapsedRealtime();
        String cached = sCachedCamerasList;
        if (cached != null && now - sCachedCamerasAtMs < 15_000L) {
            return cached;
        }
        StringBuilder sb = new StringBuilder();
        try {
            CameraManager manager = context.getSystemService(CameraManager.class);
            if (manager == null) return "";
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                Integer lens = c.get(CameraCharacteristics.LENS_FACING);
                String facing = "Cámara";
                if (lens != null) {
                    if (lens == CameraCharacteristics.LENS_FACING_BACK) facing = "Cámara trasera";
                    else if (lens == CameraCharacteristics.LENS_FACING_FRONT) facing = "Cámara frontal";
                    else if (lens == CameraCharacteristics.LENS_FACING_EXTERNAL) facing = "Cámara USB externa";
                }
                float[] focals = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                String focalInfo = (focals != null && focals.length > 0)
                    ? String.format(Locale.US, " · %.1fmm", focals[0])
                    : "";
                sb.append(id).append('\t').append(facing).append(" (ID ").append(id).append(focalInfo).append(")").append(lensLabel(c)).append('\n');
                for (String physical : new java.util.TreeSet<>(c.getPhysicalCameraIds())) {
                    try {
                        CameraCharacteristics lensInfo = manager.getCameraCharacteristics(physical);
                        sb.append(id).append('~').append(physical).append('\t').append(facing)
                            .append(" · lente ").append(physical).append(lensLabel(lensInfo)).append('\n');
                    } catch (android.hardware.camera2.CameraAccessException ignored) { }
                }
            }
        } catch (Exception e) {
            Log.w("ObsCamera", "listCameras failed", e);
        }
        String out = sb.toString();
        if (!out.isEmpty()) {
            sCachedCamerasList = out;
            sCachedCamerasAtMs = now;
        }
        return out;
    }

    private static String lensLabel(CameraCharacteristics info) {
        float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        android.util.SizeF sensor = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (focal == null || focal.length == 0 || sensor == null || sensor.getWidth() <= 0 || sensor.getHeight() <= 0) return "";
        double equivalent = focal[0] * Math.hypot(36, 24) / Math.hypot(sensor.getWidth(), sensor.getHeight());
        String type = equivalent < 24 ? "Ultra gran angular" : equivalent <= 35 ? "Gran angular" : "Tele";
        Range<Float> zoom = Build.VERSION.SDK_INT >= 30 ? info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) : null;
        return String.format(Locale.US, " · %s · %.0f mm equiv.%s", type, equivalent,
            zoom != null ? String.format(Locale.US, " · %.1f–%.1fx", zoom.getLower(), zoom.getUpper()) : "");
    }

    void start() {
        thread.start();
        handler = new Handler(thread.getLooper());
        // Register SensorManager orientation listener off the UI thread so cold camera start never hitches UI frames.
        handler.post(() -> {
            if (!stopped && !hiddenStandby && orientationListener.canDetectOrientation()) {
                orientationListener.enable();
            }
        });
        if (routedId != null) {
            handler.post(this::open);
            return;
        }
        EngineRuntime.EXECUTOR.execute(() -> {
            if (stopped) return;
            if (!NativeBridge.enableCapture(0, true)) { failed(new IllegalStateException("OBS camera source unavailable")); return; }
            handler.post(this::open);
        });
    }

    private void applyControls() {
        if (request == null || characteristics == null) return;
        Range<Float> zoomRange = Build.VERSION.SDK_INT >= 30
            ? characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) : null;
        if (zoomRange != null) {
            float lower = concurrent ? Math.max(1f, zoomRange.getLower()) : zoomRange.getLower();
            Float maxDigital = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            float upper = concurrent && maxDigital != null ? Math.min(maxDigital, zoomRange.getUpper()) : zoomRange.getUpper();
            float clamped = Math.max(lower, Math.min(targetZoom, upper));
            request.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped);
        } else {
            Rect active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            Float maximum = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            if (active != null && maximum != null) {
                float zoom = Math.max(1f, Math.min(targetZoom, maximum));
                int halfWidth = Math.round(active.width() / (2f * zoom));
                int halfHeight = Math.round(active.height() / (2f * zoom));
                request.set(CaptureRequest.SCALER_CROP_REGION,
                    new Rect(active.centerX() - halfWidth, active.centerY() - halfHeight,
                             active.centerX() + halfWidth, active.centerY() + halfHeight));
            }
        }
        Range<Integer> aeRange = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        if (aeRange != null) {
            request.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                Math.max(aeRange.getLower(), Math.min(targetExposure, aeRange.getUpper())));
        }
        // Always enable hardware OIS when exposed (zero crop / zero sharpness loss).
        // Only enable digital EIS when the user explicitly turns on stabilization,
        // preferring PREVIEW_STABILIZATION (API 33+) over legacy VDIS crop.
        boolean oisSupported = false;
        int[] oisModes = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        if (oisModes != null) {
            for (int m : oisModes) {
                if (m == CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) { oisSupported = true; break; }
            }
        }
        boolean eisSupported = false;
        boolean previewEisSupported = false;
        int[] videoStab = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
        if (videoStab != null) {
            for (int m : videoStab) {
                if (m == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) eisSupported = true;
                if (Build.VERSION.SDK_INT >= 33
                        && m == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION) {
                    previewEisSupported = true;
                }
            }
        }
        if (oisSupported) {
            request.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
        }
        if (eisSupported || previewEisSupported) {
            int eisMode = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF;
            if (targetStabilization) {
                if (Build.VERSION.SDK_INT >= 33 && previewEisSupported) {
                    eisMode = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION;
                } else if (eisSupported) {
                    eisMode = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON;
                }
            }
            request.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, eisMode);
        }
        applyManualControls();
        // AE Lock
        Boolean aeLockAvail = characteristics.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE);
        if (Boolean.TRUE.equals(aeLockAvail)) {
            request.set(CaptureRequest.CONTROL_AE_LOCK, targetAeLock && !manualExposureActive);
        }
        // Torch / Flash (rear camera only)
        Boolean flashAvail = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
        if (Boolean.TRUE.equals(flashAvail) && !front) {
            request.set(CaptureRequest.FLASH_MODE,
                targetTorch ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
        }
    }

    private void restoreContinuousAf() {
        if (stopped || request == null || session == null || manualFocusActive) return;
        try {
            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
            request.set(CaptureRequest.CONTROL_AF_MODE, templateAf);
            session.setRepeatingRequest(request.build(), faceDetectActive ? faceCallback : null, handler);
        } catch (Exception ignored) {}
    }

    private final Runnable restoreContinuousAfTask = this::restoreContinuousAf;

    /**
     * Triggers Camera2 spot autofocus & auto-exposure metering at normalized canvas
     * coordinates (normX, normY) in [0..1]. Passing negative coordinates resets
     * AF/AE metering regions back to continuous full-frame autofocus.
     */
    void focusAt(float normX, float normY) {
        Handler h = handler;
        if (stopped || h == null) return;
        h.post(() -> {
            if (stopped || request == null || session == null || characteristics == null || manualFocusActive) return;
            try {
                h.removeCallbacks(restoreContinuousAfTask);
                Rect active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                if (active == null || active.width() <= 0 || active.height() <= 0) return;

                Integer maxAf = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
                Integer maxAe = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
                int[] afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);

                if (normX < 0f || normY < 0f) {
                    if (maxAf != null && maxAf > 0) request.set(CaptureRequest.CONTROL_AF_REGIONS, null);
                    if (maxAe != null && maxAe > 0) request.set(CaptureRequest.CONTROL_AE_REGIONS, null);
                    request.set(CaptureRequest.CONTROL_AF_MODE, templateAf);
                    request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                    session.capture(request.build(), null, h);
                    request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                    session.setRepeatingRequest(request.build(), faceDetectActive ? faceCallback : null, h);
                    Log.i("ObsCamera", "Reset camera AF/AE to continuous auto");
                    return;
                }

                // Map normalized display coordinates into sensor coordinates respecting rotation & front mirror.
                float u = Math.max(0.02f, Math.min(0.98f, normX));
                float v = Math.max(0.02f, Math.min(0.98f, normY));
                if (front) u = 1.0f - u;
                int rot = computeDisplayRelativeRotation();
                float sx, sy;
                switch (rot) {
                    case 90:  sx = v;        sy = 1.0f - u; break;
                    case 180: sx = 1.0f - u; sy = 1.0f - v; break;
                    case 270: sx = 1.0f - v; sy = u;        break;
                    default:  sx = u;        sy = v;        break;
                }

                // Use active crop region when digital crop zoom is active, or compute
                // the effective zoomed sensor region when API 30+ CONTROL_ZOOM_RATIO is used.
                Rect base = request.get(CaptureRequest.SCALER_CROP_REGION);
                if (base == null || base.width() <= 0 || base.height() <= 0) {
                    base = active;
                    if (Build.VERSION.SDK_INT >= 30) {
                        Float ratio = request.get(CaptureRequest.CONTROL_ZOOM_RATIO);
                        if (ratio != null && ratio > 1.01f) {
                            int cw = Math.max(4, Math.round(active.width() / ratio));
                            int ch = Math.max(4, Math.round(active.height() / ratio));
                            base = new Rect(
                                active.centerX() - cw / 2,
                                active.centerY() - ch / 2,
                                active.centerX() + cw / 2,
                                active.centerY() + ch / 2);
                        }
                    }
                }
                int cx = base.left + Math.round(sx * base.width());
                int cy = base.top + Math.round(sy * base.height());
                int halfW = Math.max(32, base.width() / 10);
                int halfH = Math.max(32, base.height() / 10);
                int left = Math.max(active.left, Math.min(cx - halfW, active.right - 2));
                int top = Math.max(active.top, Math.min(cy - halfH, active.bottom - 2));
                int right = Math.min(active.right, Math.max(left + 2, cx + halfW));
                int bottom = Math.min(active.bottom, Math.max(top + 2, cy + halfH));
                MeteringRectangle rect = new MeteringRectangle(
                    new Rect(left, top, right, bottom), MeteringRectangle.METERING_WEIGHT_MAX - 1);
                MeteringRectangle[] regions = new MeteringRectangle[]{rect};

                if (maxAe != null && maxAe > 0 && !targetAeLock && !manualExposureActive) {
                    request.set(CaptureRequest.CONTROL_AE_REGIONS, regions);
                }
                boolean hasAutoAf = contains(afModes, CaptureRequest.CONTROL_AF_MODE_AUTO);
                if (maxAf != null && maxAf > 0) {
                    request.set(CaptureRequest.CONTROL_AF_REGIONS, regions);
                }
                if (hasAutoAf) {
                    request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                    request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                    session.setRepeatingRequest(request.build(), faceDetectActive ? faceCallback : null, h);
                    request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                    session.capture(request.build(), null, h);
                    request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                    h.postDelayed(restoreContinuousAfTask, 3500L);
                } else {
                    session.setRepeatingRequest(request.build(), faceDetectActive ? faceCallback : null, h);
                }
                Log.i("ObsCamera", String.format(Locale.US, "Tap-to-focus (%.2f, %.2f) -> sensor (%d,%d,%d,%d)",
                    normX, normY, left, top, right, bottom));
            } catch (Exception e) {
                Log.w("ObsCamera", "Tap-to-focus ignored: " + e.getMessage());
            }
        });
    }

    private void applyManualControls() {
        ManualControls settings = manualControls;
        Float minFocus = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        int[] af = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (settings.focusMillidiopters >= 0 && minFocus != null && minFocus > 0 &&
                contains(af, CaptureRequest.CONTROL_AF_MODE_OFF)) {
            request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            request.set(CaptureRequest.LENS_FOCUS_DISTANCE, Math.min(minFocus, settings.focusMillidiopters / 1000f));
            manualFocusActive = true;
        } else if (manualFocusActive) {
            request.set(CaptureRequest.CONTROL_AF_MODE, templateAf);
            request.set(CaptureRequest.LENS_FOCUS_DISTANCE, null);
            manualFocusActive = false;
        }

        int[] ae = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES);
        int[] capabilities = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        Range<Long> exposureRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Range<Integer> isoRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        long frameNs = 1_000_000_000L / activeFps;
        if (settings.exposureUs > 0 && settings.iso > 0 && exposureRange != null && isoRange != null &&
                contains(capabilities, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) &&
                contains(ae, CaptureRequest.CONTROL_AE_MODE_OFF) && exposureRange.getLower() <= frameNs) {
            long shutterNs = Math.min(frameNs, exposureRange.clamp(settings.exposureUs * 1000L));
            request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            request.set(CaptureRequest.SENSOR_FRAME_DURATION, frameNs);
            request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutterNs);
            request.set(CaptureRequest.SENSOR_SENSITIVITY, isoRange.clamp(settings.iso));
            manualExposureActive = true;
            slowed = false;
        } else if (manualExposureActive) {
            request.set(CaptureRequest.CONTROL_AE_MODE, templateAe);
            request.set(CaptureRequest.SENSOR_FRAME_DURATION, null);
            request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, null);
            request.set(CaptureRequest.SENSOR_SENSITIVITY, null);
            Range<Integer> restoreRange = (liveAt30 && liveRate != null) ? liveRate : normalRate;
            if (restoreRange != null) {
                request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, restoreRange);
            }
            manualExposureActive = false;
            slowed = false;
        }

        int[] awb = characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES);
        if (settings.awb != CaptureRequest.CONTROL_AWB_MODE_AUTO && contains(awb, settings.awb))
            request.set(CaptureRequest.CONTROL_AWB_MODE, settings.awb);
        else if (templateAwb != null)
            request.set(CaptureRequest.CONTROL_AWB_MODE, templateAwb);
    }

    private static boolean contains(int[] values, int target) {
        if (values != null) for (int value : values) if (value == target) return true;
        return false;
    }

    private int computeDisplayRelativeRotation() {
        int displayDeg = deviceOrientationDegrees;
        if (displayDeg < 0) {
            displayDeg = 90;
            try {
                WindowManager wm = context.getSystemService(WindowManager.class);
                if (wm != null && wm.getDefaultDisplay() != null) {
                    int r = wm.getDefaultDisplay().getRotation();
                    if (r == Surface.ROTATION_0) displayDeg = 0;
                    // Display reports counterclockwise angles; the sensor listener reports clockwise.
                    else if (r == Surface.ROTATION_90) displayDeg = 270;
                    else if (r == Surface.ROTATION_180) displayDeg = 180;
                    else if (r == Surface.ROTATION_270) displayDeg = 90;
                }
            } catch (Throwable ignored) {}
        }
        return cameraFrameRotation(rotation, displayDeg, front);
    }

    static int cameraFrameRotation(int sensorDegrees, int deviceClockwiseDegrees, boolean front) {
        // OBS draws the camera buffer clockwise in source coordinates. The front lens
        // faces the opposite way, so its physical rotation contributes the opposite sign.
        int compensation = front ? -deviceClockwiseDegrees : deviceClockwiseDegrees;
        return Math.floorMod(sensorDegrees + compensation, 360);
    }

    private final CameraCaptureSession.CaptureCallback faceCallback = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult result) {
            if (stopped || characteristics == null) return;
            Face[] faces = result.get(CaptureResult.STATISTICS_FACES);
            if (faces != null && faces.length > 0) {
                Rect active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                FaceTrackerManager.onCamera2Faces(faces, active, computeDisplayRelativeRotation(), front);
            }
        }
    };

    private void applyFaceDetectLocked(boolean enable) {
        if (request == null || characteristics == null) return;
        faceDetectActive = false;
        if (!enable) {
            request.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF);
            return;
        }
        int[] fdModes = characteristics.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES);
        if (fdModes == null) return;
        int best = CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF;
        for (int m : fdModes) {
            if (m == CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL) { best = m; break; }
            if (m == CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE) { best = m; }
        }
        if (best != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) {
            request.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, best);
            faceDetectActive = true;
        }
    }

    static void refreshFaceTrackingMode() {
        CameraController inst = sFaceCamera;
        if (inst == null || inst.stopped || inst.handler == null) return;
        inst.handler.post(() -> {
            if (inst.stopped || inst.request == null || inst.session == null) return;
            boolean wantFace = VtuberSourceManager.isFaceTrackingNeeded();
            if (wantFace == inst.faceDetectActive) return;
            inst.applyFaceDetectLocked(wantFace);
            try {
                inst.session.setRepeatingRequest(inst.request.build(), inst.faceDetectActive ? inst.faceCallback : null, inst.handler);
                Log.i("ObsCamera", "Updated face detection mode: active=" + inst.faceDetectActive);
            } catch (Exception ignored) {}
        });
    }

    static String selector(String spec) {
        String identity = captureIdentity(spec);
        int at = identity.indexOf('@');
        return at < 0 ? identity : identity.substring(0, at);
    }

    static String resolveSelection(CameraManager manager, String selection)
            throws android.hardware.camera2.CameraAccessException {
        int physicalSplit = selection.indexOf('~');
        if (physicalSplit > 0) {
            String logical = selection.substring(0, physicalSplit), physical = selection.substring(physicalSplit + 1);
            return manager.getCameraCharacteristics(logical).getPhysicalCameraIds().contains(physical) ? logical : null;
        }
        String[] ids = manager.getCameraIdList();
        for (String id : ids) if (id.equals(selection)) return id;
        final boolean automatic = selection.isEmpty() || "default".equals(selection);
        final boolean rear = automatic || "back".equals(selection);
        if (!rear && !"front".equals(selection)) return null;
        int facing = rear ? CameraCharacteristics.LENS_FACING_BACK : CameraCharacteristics.LENS_FACING_FRONT;
        for (String id : ids) {
            Integer actual = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (actual != null && actual == facing) return id;
        }
        return automatic && ids.length > 0 ? ids[0] : null;
    }

    private Range<Integer>[] cachedFpsRanges;

    private Surface activeCaptureSurface() {
        if (surfaceTextureSurface != null) return surfaceTextureSurface;
        return reader != null ? reader.getSurface() : null;
    }

    private static String captureModeName(int mode) {
        if (mode == CAPTURE_MODE_YUV_CPU) return "YUV_420_888_CPU";
        if (mode == CAPTURE_MODE_PRIVATE_AHB) return "PRIVATE_AHB_GPU";
        return "SURFACE_TEXTURE_GPU";
    }

    @SuppressWarnings("MissingPermission") private void open() {
        if (stopped) return;
        try {
            CameraManager manager = context.getSystemService(CameraManager.class);
            String selected = routedId != null ? routedId : resolveSelection(manager, requestedDeviceId);
            if (selected == null) throw new IllegalStateException("Requested camera is not available");
            int physicalSplit = requestedDeviceId.indexOf('~');
            physicalCameraId = physicalSplit > 0 ? requestedDeviceId.substring(physicalSplit + 1) : null;
            characteristics = manager.getCameraCharacteristics(physicalCameraId != null ? physicalCameraId : selected);
            Integer lensFacing = characteristics.get(CameraCharacteristics.LENS_FACING);
            front = lensFacing != null && lensFacing == CameraCharacteristics.LENS_FACING_FRONT;
            StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) throw new IllegalStateException("Camera output formats unavailable");
            final boolean wantFace = VtuberSourceManager.isFaceTrackingNeeded();
            cpuReadEnabled = front && wantFace;

            // Default to CTS-verified SurfaceTexture (zero-copy GPU via vendor GLConsumer/OES)
            // instead of direct ImageReader(YUV_420_888) -> EGLImage, which swaps U/V (Smurf-blue skin)
            // on Samsung Galaxy S22 Ultra / Honor 200 Pro or produces all-red frames on some SoCs.
            // When CPU YUV planes are required (VTuber front face tracking) or user selects
            // compatibility mode, use pure CPU ImageFormat.YUV_420_888 without USAGE_GPU_SAMPLED_IMAGE.
            int chosenMode = (cpuReadEnabled || surfaceTextureFallbackTriggered)
                ? CAPTURE_MODE_YUV_CPU
                : requestedCaptureMode;
            Size[] sizes = null;
            if (chosenMode == CAPTURE_MODE_SURFACE_TEXTURE) {
                sizes = map.getOutputSizes(SurfaceTexture.class);
                if (sizes == null || sizes.length == 0) chosenMode = CAPTURE_MODE_YUV_CPU;
            } else if (chosenMode == CAPTURE_MODE_PRIVATE_AHB) {
                sizes = Build.VERSION.SDK_INT >= 29 ? map.getOutputSizes(ImageFormat.PRIVATE) : null;
                if (sizes == null || sizes.length == 0) chosenMode = CAPTURE_MODE_YUV_CPU;
            }
            if (chosenMode == CAPTURE_MODE_YUV_CPU) {
                sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
            }
            final boolean eco = ThermalController.isEcoMode();
            final int effectiveHeight = eco || concurrent ? Math.min(requestedHeight, 720) : requestedHeight;
            final int targetFps = eco || concurrent ? 30 : requestedFps;
            final int tgtH = Math.max(480, Math.min(2160, effectiveHeight));
            final int tgtW = Math.round(tgtH * 16f / 9f);
            final int maxW = tgtH >= 1440 ? 3840 : (tgtH >= 1080 ? 1920 : (tgtH >= 720 ? 1280 : 960));
            final int maxH = tgtH >= 1440 ? 2160 : (tgtH >= 1080 ? 1080 : (tgtH >= 720 ? 720 : 540));
            if (sizes == null || sizes.length == 0)
                throw new IllegalStateException("Camera has no supported output sizes");
            Range<Integer>[] ranges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            cachedFpsRanges = ranges;
            final boolean supportsHighRate = targetFps > 30 && ranges != null &&
                Arrays.stream(ranges).anyMatch(range -> range.contains(targetFps));
            Comparator<Size> byRequestedSize = Comparator.comparingLong(size ->
                Math.abs((long) size.getWidth() * size.getHeight() - (long) tgtW * tgtH)
                    + 1000L * Math.abs(size.getWidth() * 9 - size.getHeight() * 16));
            Size[] candidates = Arrays.stream(sizes)
                .filter(size -> size.getWidth() <= maxW && size.getHeight() <= maxH)
                .sorted(byRequestedSize)
                .toArray(Size[]::new);
            final int queryMode = chosenMode;
            final int minHighRateH = Math.round(tgtH * 0.85f);
            // Never silently downgrade a requested higher resolution (e.g. 4K -> 1080p)
            // just because 60 FPS is only advertised at lower sizes.
            Size highRateSize = supportsHighRate ? Arrays.stream(candidates).filter(size -> {
                if (size.getHeight() < minHighRateH) return false;
                long duration = queryMode == CAPTURE_MODE_SURFACE_TEXTURE
                    ? map.getOutputMinFrameDuration(SurfaceTexture.class, size)
                    : map.getOutputMinFrameDuration(
                        queryMode == CAPTURE_MODE_PRIVATE_AHB ? ImageFormat.PRIVATE : ImageFormat.YUV_420_888, size);
                // Allow rounding and nominal rates such as 59.94 FPS.
                return duration > 0 && duration <= 1_001_000_020L / targetFps;
            }).findFirst().orElse(null) : null;
            final int effectiveFps = highRateSize != null ? targetFps : 30;
            Size size = highRateSize != null ? highRateSize
                : candidates.length > 0 ? candidates[0] : Arrays.stream(sizes).min(byRequestedSize).orElseThrow();
            if (targetFps != effectiveFps)
                Log.i("ObsCamera", "Keeping requested resolution " + size + " at 30 FPS (sensor does not advertise " + targetFps + " FPS at this size)");
            Integer timestampSource = characteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
            realtime = timestampSource != null && timestampSource == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
            Integer orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            rotation = orientation == null ? 0 : orientation;

            activeWidth = size.getWidth();
            activeHeight = size.getHeight();
            reader = null;
            surfaceTexture = null;
            surfaceTextureSurface = null;
            activeCaptureMode = chosenMode;
            surfaceTextureConsecutiveFailures = 0;

            if (activeCaptureMode == CAPTURE_MODE_SURFACE_TEXTURE) {
                try {
                    SurfaceTexture st = new SurfaceTexture(false);
                    st.setDefaultBufferSize(activeWidth, activeHeight);
                    st.setOnFrameAvailableListener(this::onSurfaceTextureFrame, handler);
                    surfaceTexture = st;
                    surfaceTextureSurface = new Surface(st);
                    activeImageFormat = ImageFormat.PRIVATE;
                } catch (Exception e) {
                    Log.w("ObsCamera", "SurfaceTexture init failed; falling back to YUV CPU compatibility", e);
                    if (surfaceTextureSurface != null) {
                        try { surfaceTextureSurface.release(); } catch (Throwable ignored) {}
                        surfaceTextureSurface = null;
                    }
                    if (surfaceTexture != null) {
                        try { surfaceTexture.release(); } catch (Throwable ignored) {}
                        surfaceTexture = null;
                    }
                    activeCaptureMode = CAPTURE_MODE_YUV_CPU;
                }
            }
            if (activeCaptureMode == CAPTURE_MODE_PRIVATE_AHB && Build.VERSION.SDK_INT >= 29) {
                try {
                    activeImageFormat = ImageFormat.PRIVATE;
                    readerMaxImages = GPU_READER_MAX_IMAGES;
                    reader = ImageReader.newInstance(activeWidth, activeHeight, ImageFormat.PRIVATE,
                        readerMaxImages, android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE);
                } catch (Exception e) {
                    Log.w("ObsCamera", "PRIVATE ImageReader init failed; falling back to YUV CPU compatibility", e);
                    reader = null;
                    activeCaptureMode = CAPTURE_MODE_YUV_CPU;
                }
            }
            if (activeCaptureMode == CAPTURE_MODE_YUV_CPU) {
                activeImageFormat = ImageFormat.YUV_420_888;
                readerMaxImages = 5;
                reader = ImageReader.newInstance(activeWidth, activeHeight, ImageFormat.YUV_420_888, readerMaxImages);
            }
            if (reader != null) {
                reader.setOnImageAvailableListener(this::frame, handler);
            }
            if (front || sFaceCamera == null) sFaceCamera = this;
            Log.i("ObsCamera", "Opening camera=" + selected + " size=" + size
                + " mode=" + captureModeName(activeCaptureMode)
                + " requestedMode=" + captureModeName(requestedCaptureMode)
                + " front=" + front + " concurrent=" + concurrent + " zoom=" + targetZoom
                + " sensorRotation=" + rotation
                + " faceDetect=" + wantFace + " cpuRead=" + cpuReadEnabled);
            openRequested = true;
            manager.openCamera(selected, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice device) {
                    if (stopped) { device.close(); return; }
                    camera = device;
                    if (onDeviceOpened == null) configureSession(ranges, effectiveFps);
                    else {
                        pendingConfiguration = () -> configureSession(ranges, effectiveFps);
                        onDeviceOpened.run();
                    }
                }
                @Override public void onDisconnected(CameraDevice device) {
                    try { device.close(); } catch (Throwable ignored) {}
                    failed(new IllegalStateException("Camera disconnected"));
                }
                @Override public void onError(CameraDevice device, int code) {
                    try { device.close(); } catch (Throwable ignored) {}
                    failed(new IllegalStateException("Camera error " + code));
                }
                @Override public void onClosed(CameraDevice device) { deviceClosed.countDown(); }
            }, handler);
        } catch (Exception error) {
            deviceClosed.countDown();
            failed(error);
        }
    }

    private static void setFirstSupported(
            CaptureRequest.Builder builder,
            CaptureRequest.Key<Integer> key,
            int[] supported,
            int... preferred) {
        if (supported == null) return;
        for (int candidate : preferred) {
            if (contains(supported, candidate)) {
                builder.set(key, candidate);
                return;
            }
        }
    }

    private void applyQualityCaptureDefaults() {
        if (request == null || characteristics == null) return;
        setFirstSupported(request, CaptureRequest.CONTROL_AF_MODE,
            characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES),
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
            CaptureRequest.CONTROL_AF_MODE_AUTO);
        setFirstSupported(request, CaptureRequest.CONTROL_AE_MODE,
            characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES),
            CaptureRequest.CONTROL_AE_MODE_ON);
        setFirstSupported(request, CaptureRequest.CONTROL_AWB_MODE,
            characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES),
            CaptureRequest.CONTROL_AWB_MODE_AUTO);
        setFirstSupported(request, CaptureRequest.EDGE_MODE,
            characteristics.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES),
            CaptureRequest.EDGE_MODE_FAST,
            CaptureRequest.EDGE_MODE_HIGH_QUALITY);
        setFirstSupported(request, CaptureRequest.NOISE_REDUCTION_MODE,
            characteristics.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES),
            CaptureRequest.NOISE_REDUCTION_MODE_FAST,
            CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY);
        setFirstSupported(request, CaptureRequest.HOT_PIXEL_MODE,
            characteristics.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES),
            CaptureRequest.HOT_PIXEL_MODE_FAST,
            CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY);
        setFirstSupported(request, CaptureRequest.SHADING_MODE,
            characteristics.get(CameraCharacteristics.SHADING_AVAILABLE_MODES),
            CaptureRequest.SHADING_MODE_FAST,
            CaptureRequest.SHADING_MODE_HIGH_QUALITY);
        setFirstSupported(request, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
            characteristics.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES),
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST,
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY);
        setFirstSupported(request, CaptureRequest.TONEMAP_MODE,
            characteristics.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES),
            CaptureRequest.TONEMAP_MODE_FAST,
            CaptureRequest.TONEMAP_MODE_HIGH_QUALITY);
    }

    private volatile boolean configuringSession = false;
    private boolean triedWithoutUseCase = false;

    private void configureSession(Range<Integer>[] ranges, int effectiveFps) {
        configuringSession = true;
        try {
            Surface targetSurface = activeCaptureSurface();
            if (targetSurface == null) throw new IllegalStateException("Camera target surface unavailable");
            request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            request.addTarget(targetSurface);
            request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            applyQualityCaptureDefaults();
            if (ranges != null) {
                final int wantFps = effectiveFps;
                // Prefer fluid broadcast-grade AE ranges:
                // - For 30 fps: [24, 30] first (slight low-light headroom without 15 fps stutter),
                //   then fixed [30, 30], and only fall back to [15, 30] if neither exists.
                // - For 60 fps: [60, 60] first (user explicitly chose 60 fps), then [30, 60].
                Range<Integer> chosenRange = null;
                if (wantFps >= 50) {
                    for (Range<Integer> r : ranges) {
                        if (r.getUpper() == wantFps && r.getLower() == wantFps) { chosenRange = r; break; }
                    }
                    if (chosenRange == null) {
                        for (Range<Integer> r : ranges) {
                            if (r.getUpper() == wantFps && (chosenRange == null || r.getLower() > chosenRange.getLower())) {
                                chosenRange = r;
                            }
                        }
                    }
                } else {
                    Range<Integer> range24to30 = null;
                    Range<Integer> fixed30 = null;
                    Range<Integer> dynamicLow = null;
                    for (Range<Integer> r : ranges) {
                        if (r.getUpper() != wantFps) continue;
                        if (r.getLower() == wantFps) {
                            fixed30 = r;
                        } else if (r.getLower() >= 24) {
                            if (range24to30 == null || r.getLower() < range24to30.getLower()) range24to30 = r;
                        } else {
                            if (dynamicLow == null || r.getLower() > dynamicLow.getLower()) dynamicLow = r;
                        }
                    }
                    chosenRange = range24to30 != null ? range24to30 : (fixed30 != null ? fixed30 : dynamicLow);
                }
                if (chosenRange != null) {
                    request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, chosenRange);
                    Log.i("ObsCamera", "Selected broadcast AE FPS range: " + chosenRange + " (requested=" + wantFps + ")");
                } else {
                    Arrays.stream(ranges).filter(range -> range.contains(wantFps))
                        .min(Comparator.comparingInt(range -> Math.abs(range.getUpper() - wantFps) * 100 + Math.abs(wantFps - range.getLower())))
                        .or(() -> Arrays.stream(ranges).filter(range -> range.contains(30))
                            .min(Comparator.comparingInt(range -> Math.abs(range.getUpper() - 30) * 100 + 30 - range.getLower())))
                        .ifPresent(range -> {
                            request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range);
                            Log.i("ObsCamera", "Selected AE FPS range: " + range + " (requested=" + wantFps + ")");
                        });
                }
            }
            activeFps = effectiveFps;
            normalRate = request.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE);
            liveRate = ranges == null || normalRate == null || normalRate.getUpper() <= 30 ? null :
                    Arrays.stream(ranges).filter(r -> r.getUpper() == 30)
                            .max(Comparator.comparingInt(r -> r.getLower())).orElse(null);
            liveAt30 = false;
            nextRateCheck = 0;
            idleRate = ranges == null ? null : Arrays.stream(ranges)
                    .filter(r -> r.getUpper() == 15)
                    .max(Comparator.comparingInt(r -> r.getLower())).orElse(null);
            slowed = false;
            if (idleRate == null) Log.i("ObsCamera", "No 15 fps AE range, keeping normal rate");
            templateAf = request.get(CaptureRequest.CONTROL_AF_MODE);
            templateAe = request.get(CaptureRequest.CONTROL_AE_MODE);
            templateAwb = request.get(CaptureRequest.CONTROL_AWB_MODE);
            applyFaceDetectLocked(VtuberSourceManager.isFaceTrackingNeeded());
            OutputConfiguration output = new OutputConfiguration(targetSurface);
            if (physicalCameraId != null) output.setPhysicalCameraId(physicalCameraId);
            boolean appliedUseCase = false;
            if (!triedWithoutUseCase && Build.VERSION.SDK_INT >= 33 && characteristics != null) {
                long[] useCases = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES);
                if (useCases != null && useCases.length > 0) {
                    long chosenUseCase = -1L;
                    long[] preferredUseCases = new long[] {
                        android.hardware.camera2.CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD,
                        android.hardware.camera2.CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW,
                        android.hardware.camera2.CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW_VIDEO_STILL
                    };
                    outer:
                    for (long pref : preferredUseCases) {
                        for (long avail : useCases) {
                            if (avail == pref) {
                                chosenUseCase = pref;
                                break outer;
                            }
                        }
                    }
                    if (chosenUseCase >= 0L) {
                        output.setStreamUseCase(chosenUseCase);
                        appliedUseCase = true;
                        Log.i("ObsCamera", "Configured streamUseCase=" + chosenUseCase + " digitalEis=" + targetStabilization);
                    }
                }
            }
            final boolean usedStreamUseCase = appliedUseCase;
            CameraCaptureSession.StateCallback sessionCallback = new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession configured) {
                    configuringSession = false;
                    if (stopped) { configured.close(); return; }
                    session = configured;
                    try {
                        applyControls();
                        session.setRepeatingRequest(request.build(), faceDetectActive ? faceCallback : null, handler);
                        if (hiddenStandby || CaptureService.cameraIdle()) pacePreview(true);
                        Runnable cb = onOpenedCallback;
                        if (cb != null) cb.run();
                    } catch (Exception error) { failed(error); }
                }
                @Override public void onConfigureFailed(CameraCaptureSession configured) {
                    configuringSession = false;
                    configured.close();
                    if (usedStreamUseCase && !triedWithoutUseCase && !stopped && camera != null) {
                        triedWithoutUseCase = true;
                        Log.w("ObsCamera", "Session configure failed with streamUseCase; retrying without streamUseCase");
                        handler.post(() -> {
                            if (!stopped && camera != null) configureSession(ranges, effectiveFps);
                        });
                        return;
                    }
                    if (activeCaptureMode != CAPTURE_MODE_YUV_CPU && !surfaceTextureFallbackTriggered && !stopped && camera != null) {
                        Log.w("ObsCamera", "Session configure failed for mode=" + captureModeName(activeCaptureMode) + "; falling back to YUV CPU");
                        handler.post(() -> reopenInCpuYuvFallback("session_configure_failed"));
                        return;
                    }
                    failed(new IllegalStateException("Camera session failed"));
                }
            };
            camera.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                Arrays.asList(output), command -> handler.post(command), sessionCallback));
        } catch (Exception error) {
            configuringSession = false;
            failed(error);
        }
    }

    private void matchOutputRate() {
        if (liveRate == null || session == null || slowed) return;
        long now = System.nanoTime();
        boolean tracking = faceDetectActive || (front && VtuberSourceManager.isFaceTrackingNeeded());
        if (now < nextRateCheck) return;
        nextRateCheck = now + 1_000_000_000L;
        boolean lower = FrameCadence.cameraAt30(NativeBridge.targetVideoIntervalNs(),
                NativeBridge.hasActiveVideoOutputs(), manualExposureActive, tracking);
        if (lower == liveAt30) return;
        try {
            request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, lower ? liveRate : normalRate);
            session.setRepeatingRequest(request.build(), faceDetectActive ? faceCallback : null, handler);
            liveAt30 = lower;
            Log.i("ObsCamera", "Output AE range " + (lower ? liveRate : normalRate));
        } catch (Exception error) {
            request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, liveAt30 ? liveRate : normalRate);
            Log.w("ObsCamera", "Output rate change rejected", error);
            nextRateCheck = now + 10_000_000_000L;
        }
    }

    private boolean shouldRenderFrameNow() {
        boolean vtuberActive = front && VtuberSourceManager.isFaceTrackingNeeded();
        if (hiddenStandby && !faceDetectActive && !vtuberActive) {
            if (hasDeliveredFrame) {
                long now = System.nanoTime();
                if (now < nextStandbyNs) return false;
                nextStandbyNs = now + STANDBY_REFRESH_INTERVAL_NS;
            } else {
                nextStandbyNs = System.nanoTime() + STANDBY_REFRESH_INTERVAL_NS;
            }
            if (!slowed && idleRate != null && !manualExposureActive) pacePreview(true);
            return true;
        }
        if (CaptureService.cameraIdle() && !manualExposureActive && !faceDetectActive
                && !vtuberActive
                && !FloatingSceneOverlay.isExpanded() && !CaptureService.outputBusy()) {
            long now = System.nanoTime();
            if (now < nextPreviewNs) return false;
            long period = 1_000_000_000L / StudioIdle.PREVIEW_FPS;
            nextPreviewNs = (now - nextPreviewNs >= period ? now : nextPreviewNs) + period;
            return true;
        }
        nextPreviewNs = 0;
        if (slowed) pacePreview(false);
        else matchOutputRate();
        return true;
    }

    private void onSurfaceTextureFrame(SurfaceTexture st) {
        if (stopped || st == null || st != surfaceTexture) return;
        boolean shouldRender = shouldRenderFrameNow();
        int displayRot = computeDisplayRelativeRotation();
        long timestamp = System.nanoTime();
        boolean ok = NativeBridge.cameraSurfaceTextureFrame(
            st, activeWidth, activeHeight, timestamp, displayRot, front, shouldRender, routedId);
        if (ok) {
            surfaceTextureConsecutiveFailures = 0;
            if (shouldRender) {
                hasDeliveredFrame = true;
                CaptureService.inputSubmitted(true);
            }
            return;
        }
        if (!hasDeliveredFrame && !surfaceTextureFallbackTriggered) {
            surfaceTextureConsecutiveFailures++;
            if (surfaceTextureConsecutiveFailures >= 3) {
                Log.w("ObsCamera", "SurfaceTexture zero-copy failed " + surfaceTextureConsecutiveFailures
                    + "x before first frame; falling back to YUV CPU compatibility mode");
                reopenInCpuYuvFallback("surface_texture_render_failed");
            }
        }
    }

    private void reopenInCpuYuvFallback(String reason) {
        if (stopped || surfaceTextureFallbackTriggered || camera == null || characteristics == null) return;
        surfaceTextureFallbackTriggered = true;
        Log.w("ObsCamera", "Switching camera to YUV_420_888 CPU compatibility mode (reason=" + reason + ")");
        try {
            if (surfaceTexture != null) {
                try { surfaceTexture.setOnFrameAvailableListener(null); } catch (Throwable ignored) {}
            }
            if (reader != null) {
                try { reader.setOnImageAvailableListener(null, null); } catch (Throwable ignored) {}
            }
            if (session != null) {
                try { session.stopRepeating(); } catch (Throwable ignored) {}
                try { session.close(); } catch (Throwable ignored) {}
                session = null;
            }
            if (surfaceTexture != null) {
                try { NativeBridge.cameraSurfaceTextureRelease(surfaceTexture, routedId); } catch (Throwable ignored) {}
                try { surfaceTexture.release(); } catch (Throwable ignored) {}
                surfaceTexture = null;
            }
            if (surfaceTextureSurface != null) {
                try { surfaceTextureSurface.release(); } catch (Throwable ignored) {}
                surfaceTextureSurface = null;
            }
            if (reader != null) {
                try { reader.close(); } catch (Throwable ignored) {}
                reader = null;
            }
            StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] yuvSizes = map != null ? map.getOutputSizes(ImageFormat.YUV_420_888) : null;
            if (yuvSizes == null || yuvSizes.length == 0) {
                throw new IllegalStateException("No YUV_420_888 fallback sizes available");
            }
            final int tgtW = Math.max(640, activeWidth);
            final int tgtH = Math.max(480, activeHeight);
            Size fallbackSize = Arrays.stream(yuvSizes)
                .min(Comparator.comparingLong(s ->
                    Math.abs((long) s.getWidth() * s.getHeight() - (long) tgtW * tgtH)
                        + 1000L * Math.abs(s.getWidth() * tgtH - s.getHeight() * tgtW)))
                .orElse(yuvSizes[0]);
            activeWidth = fallbackSize.getWidth();
            activeHeight = fallbackSize.getHeight();
            activeCaptureMode = CAPTURE_MODE_YUV_CPU;
            activeImageFormat = ImageFormat.YUV_420_888;
            readerMaxImages = 5;
            reader = ImageReader.newInstance(activeWidth, activeHeight, ImageFormat.YUV_420_888, readerMaxImages);
            reader.setOnImageAvailableListener(this::frame, handler);
            Log.i("ObsCamera", "Configured YUV_420_888 CPU fallback size=" + fallbackSize);
            configureSession(cachedFpsRanges, activeFps);
        } catch (Exception error) {
            failed(error);
        }
    }

    private void frame(ImageReader source) {
        if (stopped || source != reader) return;
        final int maxAsync = Math.max(1, readerMaxImages - 3);
        try (GpuImageLease lease = GpuImageLease.tryAcquire(source, inFlightImages, maxAsync)) {
            if (lease == null || lease.image == null || stopped) {
                return;
            }
            // Always acquire and close the ImageReader lease. Avoid importing or
            // converting frames that a hidden or preview-only display does not need.
            if (!shouldRenderFrameNow()) {
                return;
            }
            if (!lease.allowAsync()) {
                if (!stopped && inFlightImages.get() > 0) {
                    long nowMs = SystemClock.uptimeMillis();
                    if (nowMs - lastBusyDropLogMs >= 5000) {
                        lastBusyDropLogMs = nowMs;
                        Log.w("ObsCamera", "Dropping transient camera frame while GPU drains (" + inFlightImages.get() + "/" + readerMaxImages + " in-flight)");
                    }
                }
                return;
            }
            Image image = lease.image;
            long timestamp = realtime ? image.getTimestamp() + (System.nanoTime() - SystemClock.elapsedRealtimeNanos()) : System.nanoTime();
            int displayRot = computeDisplayRelativeRotation();
            boolean deliveredZeroCopy = false;
            // ONLY pass ImageFormat.PRIVATE buffers to direct AHB EGLImage import.
            // Never pass ImageFormat.YUV_420_888 AHBs to eglCreateImageKHR because Samsung/Honor/Exynos/Qualcomm
            // HALs frequently store NV21 (CrCb) in YCbCr_420_888, causing U/V swap (Smurf-blue skin) or all-red output.
            if (Build.VERSION.SDK_INT >= 29
                    && activeCaptureMode == CAPTURE_MODE_PRIVATE_AHB
                    && activeImageFormat == ImageFormat.PRIVATE) {
                android.hardware.HardwareBuffer hb = image.getHardwareBuffer();
                if (hb != null) {
                    try {
                        deliveredZeroCopy = lease.submitted(NativeBridge.cameraHardwareBuffer(hb, image.getWidth(), image.getHeight(), timestamp, displayRot, front, true, routedId));
                    } finally {
                        hb.close();
                    }
                }
            }
            if (!deliveredZeroCopy && activeImageFormat != ImageFormat.PRIVATE) {
                Image.Plane[] plane = image.getPlanes();
                boolean full = true, rec709 = false;
                if (Build.VERSION.SDK_INT >= 33) {
                    int space = image.getDataSpace();
                    int range = android.hardware.DataSpace.getRange(space);
                    int standard = android.hardware.DataSpace.getStandard(space);
                    if (range == android.hardware.DataSpace.RANGE_LIMITED) full = false;
                    else if (range == android.hardware.DataSpace.RANGE_FULL) full = true;
                    if (standard == android.hardware.DataSpace.STANDARD_BT709) rec709 = true;
                    else if (standard == android.hardware.DataSpace.STANDARD_BT601_625
                             || standard == android.hardware.DataSpace.STANDARD_BT601_525) rec709 = false;
                    if (!loggedDataSpace) {
                        loggedDataSpace = true;
                        Log.i("ObsCamera", "Camera2 DataSpace=" + space + " range=" + range + " std=" + standard
                            + " -> full=" + full + " rec709=" + rec709);
                    }
                }
                NativeBridge.cameraFrame(plane[0].getBuffer().slice(), plane[1].getBuffer().slice(), plane[2].getBuffer().slice(),
                    plane[0].getRowStride(), plane[1].getRowStride(), plane[2].getRowStride(), plane[1].getPixelStride(), plane[2].getPixelStride(),
                    image.getWidth(), image.getHeight(), timestamp, displayRot, front, full, rec709, routedId);
            }
            hasDeliveredFrame = true;
            CaptureService.inputSubmitted(true);
            if (front && cpuReadEnabled && VtuberSourceManager.isFaceTrackingNeeded()) {
                try { FaceTrackerManager.onFrontCameraYuv(image, true); } catch (Exception ignored) {}
            }
        } catch (IllegalStateException error) {
            if (!stopped) {
                String msg = error.getMessage();
                if (msg != null && (msg.contains("maxImages") || msg.contains("already been acquired") || msg.contains("closed"))) {
                    long nowMs = SystemClock.uptimeMillis();
                    if (nowMs - lastBusyDropLogMs >= 5000) {
                        lastBusyDropLogMs = nowMs;
                        Log.w("ObsCamera", "Ignoring transient ImageReader state: " + msg);
                    }
                } else {
                    failed(error);
                }
            }
        }
    }

    void updateConfig(String spec, float zoom, int exposure) {
        updateConfig(spec, zoom, exposure, hiddenStandby);
    }

    void updateConfig(String spec, float zoom, int exposure, boolean standby) {
        setStandby(standby);
        float clampedZoom = Math.max(0.5f, zoom);
        if (spec != null && spec.equals(lastConfigSpec)
                && Math.abs(clampedZoom - lastConfigZoom) < 1e-4f
                && exposure == lastConfigExposure) {
            return;
        }
        lastConfigSpec = spec;
        lastConfigZoom = clampedZoom;
        lastConfigExposure = exposure;
        Handler captureHandler = handler;
        if (captureHandler == null) return;
        captureHandler.post(() -> {
            if (stopped) return;
            targetZoom = clampedZoom;
            decodeControls(exposure);
            manualControls = parseManualControls(spec);
            if (request != null && session != null) updateRepeatingControls();
        });
    }

    private void updateRepeatingControls() {
        if (configuringSession || session == null || request == null) return;
        try {
            applyControls();
            session.setRepeatingRequest(request.build(), faceDetectActive ? faceCallback : null, handler);
        } catch (Exception error) {
            failed(error);
        }
    }

    void setZoom(float value) {
        targetZoom = Math.max(0.5f, value);
        if (handler == null) return;
        handler.post(() -> {
            if (stopped || request == null || session == null) return;
            updateRepeatingControls();
        });
    }

    void setExposure(int compensation) {
        decodeControls(compensation);
        if (handler == null) return;
        handler.post(() -> {
            if (stopped || request == null || session == null) return;
            updateRepeatingControls();
        });
    }

    private void failed(Exception error) { Log.e("ObsCamera", "Camera2", error); if (!stopped) failure.run(); }

    void stop() {
        stopped = true;
        orientationListener.disable();
        if (sFaceCamera == this) sFaceCamera = null;
        if (handler != null) {
            CountDownLatch closed = new CountDownLatch(1);
            handler.post(() -> {
                try {
                    if (reader != null) {
                        try { reader.setOnImageAvailableListener(null, null); } catch (Throwable ignored) {}
                    }
                    if (surfaceTexture != null) {
                        try { surfaceTexture.setOnFrameAvailableListener(null); } catch (Throwable ignored) {}
                    }
                    // Call stopRepeating + camera.close() directly (skipping redundant abortCaptures +
                    // session.close() double HAL flush that causes ~130ms lock contention).
                    if (session != null) {
                        try { session.stopRepeating(); } catch (Throwable ignored) {}
                        session = null;
                    }
                    if (camera != null) {
                        try { camera.close(); } catch (Throwable ignored) {}
                        camera = null;
                    }
                } finally {
                    closed.countDown();
                }
            });
            try {
                closed.await(2, TimeUnit.SECONDS);
                // Wait for CameraDevice.StateCallback.onClosed() BEFORE closing ImageReader/SurfaceTexture so
                // CameraService disconnects from the consumer surface cleanly (zero abandonLocked!).
                if (openRequested) deviceClosed.await(750, TimeUnit.MILLISECONDS);
            } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
            CountDownLatch readerClosed = new CountDownLatch(1);
            handler.post(() -> {
                try {
                    if (surfaceTexture != null) {
                        try { NativeBridge.cameraSurfaceTextureRelease(surfaceTexture, routedId); } catch (Throwable ignored) {}
                        try { surfaceTexture.release(); } catch (Throwable ignored) {}
                        surfaceTexture = null;
                    }
                    if (surfaceTextureSurface != null) {
                        try { surfaceTextureSurface.release(); } catch (Throwable ignored) {}
                        surfaceTextureSurface = null;
                    }
                    if (reader != null) {
                        long drainDeadline = SystemClock.uptimeMillis() + 120L;
                        while (inFlightImages.get() > 0 && SystemClock.uptimeMillis() < drainDeadline) {
                            try { Thread.sleep(10); } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                        try { reader.close(); } catch (Throwable ignored) {}
                        reader = null;
                    }
                } finally {
                    readerClosed.countDown();
                }
            });
            try { readerClosed.await(500, TimeUnit.MILLISECONDS); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); }
            thread.quitSafely();
        }
        if (routedId == null) EngineRuntime.EXECUTOR.execute(() -> NativeBridge.enableCapture(0, false));
    }

    org.json.JSONObject getDiagnosticSnapshot() {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            o.put("routedId", routedId != null ? routedId : "");
            o.put("requestedDeviceId", requestedDeviceId != null ? requestedDeviceId : "");
            o.put("physicalCameraId", physicalCameraId != null ? physicalCameraId : "");
            o.put("front", front);
            o.put("concurrent", concurrent);
            o.put("requestedHeight", requestedHeight);
            o.put("requestedFps", requestedFps);
            o.put("activeFps", activeFps);
            o.put("requestedCaptureMode", captureModeName(requestedCaptureMode));
            o.put("activeCaptureMode", captureModeName(activeCaptureMode));
            o.put("surfaceTextureFallbackTriggered", surfaceTextureFallbackTriggered);
            o.put("surfaceWidth", activeWidth);
            o.put("surfaceHeight", activeHeight);
            o.put("activeImageFormat", activeImageFormat);
            ImageReader r = reader;
            if (r != null) {
                o.put("readerWidth", r.getWidth());
                o.put("readerHeight", r.getHeight());
            }
            o.put("cameraOpen", camera != null);
            o.put("sessionActive", session != null);
            o.put("hasDeliveredFrame", hasDeliveredFrame);
            o.put("hiddenStandby", hiddenStandby);
            o.put("slowed", slowed);
            o.put("stopped", stopped);
            o.put("inFlightImages", inFlightImages.get());
            o.put("zoom", targetZoom);
            o.put("exposure", targetExposure);
            o.put("stabilization", targetStabilization);
            o.put("aeLock", targetAeLock);
            o.put("torch", targetTorch);
            o.put("manualExposure", manualExposureActive);
            o.put("manualFocus", manualFocusActive);
            o.put("cpuReadEnabled", cpuReadEnabled);
        } catch (Throwable ignored) {}
        return o;
    }
}
