package org.obsandroid.port;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

public final class CaptureService extends Service {
    static final String CAMERA = "org.obsandroid.port.CAMERA", MIC = "org.obsandroid.port.MIC", SCREEN = "org.obsandroid.port.SCREEN",
        STOP = "org.obsandroid.port.STOP", SWITCH_CAMERA = "org.obsandroid.port.SWITCH_CAMERA", ZOOM = "org.obsandroid.port.ZOOM", EXPOSURE = "org.obsandroid.port.EXPOSURE",
        CAMERA_CONFIG = "org.obsandroid.port.CAMERA_CONFIG", CAMERA_RECOVER = "org.obsandroid.port.CAMERA_RECOVER",
        CAMERA_RECONFIGURE = "org.obsandroid.port.CAMERA_RECONFIGURE",
        MIC_CONFIG = "org.obsandroid.port.MIC_CONFIG", UVC_CONFIG = "org.obsandroid.port.UVC_CONFIG",
        STOP_SCREEN = "org.obsandroid.port.STOP_SCREEN", SCREEN_AUDIO = "org.obsandroid.port.SCREEN_AUDIO", STREAM_KEEPALIVE = "org.obsandroid.port.STREAM_KEEPALIVE",
        QUICK_ACTION = "org.obsandroid.port.QUICK_ACTION",
        SESSION_KEEPALIVE = "org.obsandroid.port.SESSION_KEEPALIVE";
    static volatile boolean cameraActive, cameraDesired, microphoneActive, screenActive, screenProducing, uvcActive, qtBroadcastActive, sessionBgActive;
    private static volatile boolean nativeShutdownRequested;
    private static volatile CaptureService instance;
    private CameraController camera;
    private CameraGroup cameraGroup;
    private volatile boolean routedCameraMode;
    private final Object producerLock = new Object();
    private final java.util.Map<String, AudioCaptureController> microphones = new java.util.LinkedHashMap<>();
    private ScreenController screen;
    private UsbUvcController uvc;
    private boolean front;
    private String currentCameraId = "default";
    private float currentZoom = 1.0f;
    private int currentExposure = 0;
    private String currentUvcDevice = "default";
    private PowerManager.WakeLock wakeLock;
    private static final long WAKELOCK_TIMEOUT_MS = 30L * 60_000L;
    private static final long WAKELOCK_RENEW_MS = 20L * 60_000L;
    private static final int MAX_CAMERA_RETRY_ATTEMPTS = 6;
    private final Runnable wakeLockRenewRunnable = this::renewWakeLockIfNeeded;
    private AudioDeviceCallback audioHotplugCb;
    private boolean audioHotplugPrimed;
    private boolean foregroundStarted;
    private boolean specialUseTimedOut;
    private int activeForegroundTypes;
    private int cameraRetryAttempt;
    private final java.util.Map<String, Integer> micFailures = new java.util.HashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable cameraRetryRunnable = this::attemptCameraReconnect;

    private static final long PREVIEW_GRACE_MS = 6000;
    private static volatile boolean visibleStudio = true;
    private static volatile boolean backgroundPreview;

    static boolean cameraIdle() {
        return StudioIdle.active() || backgroundPreview;
    }

    private static void backgroundPreview(boolean value) {
        if (backgroundPreview == value) return;
        backgroundPreview = value;
        pacePreview(cameraIdle());
    }
    private volatile boolean sleeping;
    private boolean sleepingUvc;
    private final java.util.LinkedHashSet<String> sleepingMics = new java.util.LinkedHashSet<>();
    private final Runnable idleCheck = this::checkIdle;

    // Only a remote start from suspended preview needs a readiness barrier.
    private static volatile InputWake pendingWake;
    private static final class InputWake {
        final java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(1);
        boolean camera, microphone;
        synchronized void received(boolean video) {
            if (video) camera = false;
            else microphone = false;
            if (!camera && !microphone) ready.countDown();
        }
    }

    static void inputSubmitted(boolean video) {
        InputWake wake = pendingWake;
        if (wake != null) wake.received(video);
    }

    static void prepareOutput() {
        StudioIdle.outputStarting();
        CaptureService service = instance;
        if (service == null || nativeShutdownRequested) return;
        boolean onMain = Looper.myLooper() == Looper.getMainLooper();
        InputWake wake = service.sleeping && !onMain ? new InputWake() : null;
        Runnable resume = () -> {
            if (service != instance || nativeShutdownRequested) {
                if (wake != null) wake.ready.countDown();
                return;
            }
            service.main.removeCallbacks(service.idleCheck);
            backgroundPreview(false);
            setStudioIdle(false);
            if (wake != null) {
                wake.camera = service.sleeping && cameraDesired;
                wake.microphone = service.sleeping && microphoneActive && !service.sleepingMics.isEmpty();
                if (wake.camera || wake.microphone) {
                    pendingWake = wake;
                    service.main.postDelayed(() -> { if (pendingWake == wake) pendingWake = null; }, 1500);
                } else wake.ready.countDown();
            }
            service.wakeInputs();
            if (!visibleStudio) service.main.postDelayed(service.idleCheck, PREVIEW_GRACE_MS);
        };
        if (onMain) resume.run();
        else service.main.post(resume);
        if (wake == null) return;
        try {
            if (!wake.ready.await(1200, java.util.concurrent.TimeUnit.MILLISECONDS))
                Log.w("ObsCaptureService", "Remote start before all suspended inputs resumed");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            if (pendingWake == wake) pendingWake = null;
        }
    }

    static void studioVisible(boolean visible) {
        visibleStudio = visible;
        backgroundPreview(!visible && !outputBusy() && !FloatingSceneOverlay.isExpanded());
        if (visible) setStudioIdle(false);
        CaptureService service = instance;
        if (service == null) return;
        service.main.removeCallbacks(service.idleCheck);
        if (visible) service.wakeInputs();
        else service.main.postDelayed(service.idleCheck, PREVIEW_GRACE_MS);
    }

    static void pacePreview(boolean idle) {
        CaptureService service = instance;
        if (service == null || service.sleeping || nativeShutdownRequested) return;
        if (service.routedCameraMode && service.cameraGroup != null) service.cameraGroup.pacePreview(idle);
        else if (service.camera != null) service.camera.pacePreview(idle);
    }

    static void focusCamera(float normX, float normY) {
        CaptureService service = instance;
        if (service == null || service.sleeping || nativeShutdownRequested) return;
        service.main.post(() -> {
            if (service.sleeping || nativeShutdownRequested) return;
            if (service.routedCameraMode && service.cameraGroup != null) {
                service.cameraGroup.focusAt(normX, normY);
            } else if (service.camera != null) {
                service.camera.focusAt(normX, normY);
            }
        });
    }

    private static volatile boolean sCachedNativeBusy = false;
    private static volatile long sLastNativeBusyCheckMs = 0L;

    static boolean isStudioVisible() { return visibleStudio; }

    static boolean outputBusy() {
        // Note: uvcActive alone is NOT a live output; idle background preview must still suspend
        // USB cameras when neither streaming, recording, nor screen-capturing to save ~5W battery.
        if (qtBroadcastActive || screenProducing || nativeShutdownRequested) return true;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - sLastNativeBusyCheckMs < 400L) return sCachedNativeBusy;
        try {
            boolean busy = NativeBridge.hasActiveVideoOutputs();
            sCachedNativeBusy = busy;
            sLastNativeBusyCheckMs = now;
            return busy;
        } catch (Throwable unavailable) { return true; }
    }

    private static void setStudioIdle(boolean idle) {
        NativeChatManager.setStudioIdle(idle && !FloatingChatOverlay.isShowing());
        LiveGraphicsManager.setStudioIdle(idle);
    }

    private void checkIdle() {
        if (instance != this || visibleStudio || nativeShutdownRequested) return;
        boolean busy = outputBusy() || FloatingSceneOverlay.isExpanded();
        backgroundPreview(!busy);
        setStudioIdle(!busy);
        if (busy) {
            wakeInputs();
        } else if (!sleeping && (cameraDesired || microphoneActive || uvcActive)) {
            // Keep FGS permissions and desired source configuration for background starts.
            sleeping = true;
            main.removeCallbacks(cameraRetryRunnable);
            if (routedCameraMode) cameraGroup.suspend();
            CameraController old = camera;
            camera = null;
            stopCameraAsync(old);
            if (uvcActive && uvc != null) {
                sleepingUvc = true;
                UsbUvcController oldUvc = uvc;
                uvc = null;
                stopUvcAsync(oldUvc);
            }
            java.util.List<AudioCaptureController> toSleep;
            synchronized (producerLock) {
                sleepingMics.addAll(microphones.keySet());
                toSleep = new java.util.ArrayList<>(microphones.values());
                microphones.clear();
            }
            for (AudioCaptureController mic : toSleep) stopMicAsync(mic, false);
            // Queue behind input teardown, once per suspension. Never purge in a live session.
            STOP_EXECUTOR.execute(() -> {
                if (sleeping && !visibleStudio && !outputBusy()) NativeBridge.trimMemory(15);
            });
            foreground();
            Log.i("ObsCaptureService","Idle preview suspended");
        }
        // Back off aggressively while sleeping in background to let Android Doze save battery.
        main.postDelayed(idleCheck, sleeping ? 15000 : PREVIEW_GRACE_MS);
    }

    private void wakeInputs() {
        if (!sleeping || nativeShutdownRequested || instance != this) return;
        sleeping = false;
        foreground();
        if (cameraDesired) {
            if (routedCameraMode) cameraGroup.reopen();
            else attemptCameraReconnect();
        }
        if (sleepingUvc && uvcActive) {
            sleepingUvc = false;
            if (uvc == null) uvc = new UsbUvcController(this, () -> {});
            uvc.updateRequests(currentUvcDevice, false);
        }
        if (microphoneActive) for (String spec : sleepingMics) startMicSpec(spec, null);
        sleepingMics.clear();
        Log.i("ObsCaptureService","Preview inputs resumed");
    }

    static void prepareForNativeShutdown() {
        nativeShutdownRequested = true;
        backgroundPreview = false;
        CaptureService service = instance;
        if (service != null) service.stopAudioAndScreenSynchronously();
    }

    static void resetForNewSession() {
        nativeShutdownRequested = false;
    }

    private void satisfyForegroundBeforeStop() {
        if (android.os.Build.VERSION.SDK_INT < 26) return;
        try {
            Notification n = new Notification.Builder(this, "obs_capture")
                .setSmallIcon(R.drawable.ic_stat_obs)
                .setContentTitle("OBS Studio")
                .setContentText("Finalizando sesión...")
                .build();
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                startForeground(301, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(301, n);
            }
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {}
    }

    private void stopAudioAndScreenSynchronously() {
        microphoneActive = false;
        uvcActive = false;
        sleepingUvc = false;
        java.util.List<AudioCaptureController> old;
        ScreenController oldScreen;
        UsbUvcController oldUvc;
        synchronized (producerLock) {
            old = new java.util.ArrayList<>(microphones.values());
            microphones.clear();
            oldScreen = screen;
            screen = null;
            oldUvc = uvc;
            uvc = null;
        }
        for (AudioCaptureController mic : old) {
            try { mic.stop(false); }
            catch (Throwable error) { Log.e("ObsCaptureService", "Microphone shutdown", error); }
        }
        screenActive = false;
        screenProducing = false;
        if (oldScreen != null) {
            try { oldScreen.stop(); }
            catch (Throwable error) { Log.e("ObsCaptureService", "Screen/audio shutdown", error); }
        }
        if (oldUvc != null) {
            try { oldUvc.stopSynchronously(); }
            catch (Throwable error) { Log.e("ObsCaptureService", "USB UVC shutdown", error); }
        }
        Log.i("ObsCaptureService", "Audio, screen, and UVC producers stopped before OBS shutdown (microphones=" + old.size()
            + ", screen=" + (oldScreen != null) + ", uvc=" + (oldUvc != null) + ")");
    }
    private static final java.util.concurrent.ExecutorService STOP_EXECUTOR =
        IdleWorkers.pool(1, r -> {
            Thread t = new Thread(r, "OBS-CaptureStop");
            t.setDaemon(true);
            return t;
        });

    private static void stopCameraAsync(CameraController c) {
        if (c != null) STOP_EXECUTOR.execute(() -> { try { c.stop(); } catch (Throwable ignored) {} });
    }
    private static void stopMicAsync(AudioCaptureController m, boolean notifyDisable) {
        if (m != null) STOP_EXECUTOR.execute(() -> { try { m.stop(notifyDisable); } catch (Throwable ignored) {} });
    }
    private void stopAllMicsLocked() {
        micFailures.clear();
        java.util.List<AudioCaptureController> old;
        synchronized (producerLock) {
            old = new java.util.ArrayList<>(microphones.values());
            microphones.clear();
        }
        for (int i = 0; i < old.size(); ++i) {
            stopMicAsync(old.get(i), i == old.size() - 1);
        }
    }
    private void restartMicSpec(String spec) {
        AudioCaptureController prev;
        synchronized (producerLock) {
            if (!microphoneActive || !microphones.containsKey(spec)) return;
            prev = microphones.remove(spec);
        }
        startMicSpec(spec, prev);
    }
    private void startMicSpec(String spec, AudioCaptureController oldMic) {
        final AudioCaptureController[] ref = new AudioCaptureController[1];
        AudioCaptureController nextMic = new AudioCaptureController(
            CaptureService.this, null, spec, () -> failed("microphone", ref[0]));
        ref[0] = nextMic;
        synchronized (producerLock) {
            microphones.put(spec, nextMic);
        }
        STOP_EXECUTOR.execute(() -> {
            if (oldMic != null) { try { oldMic.stop(false); } catch (Throwable ignored) {} }
            main.post(() -> {
                boolean active;
                synchronized (producerLock) {
                    active = microphones.get(spec) == nextMic && microphoneActive;
                }
                if (active) nextMic.start();
            });
        });
    }
    private static void stopScreenAsync(ScreenController s) {
        if (s != null) STOP_EXECUTOR.execute(() -> { try { s.stop(); } catch (Throwable ignored) {} });
    }
    private static void stopUvcAsync(UsbUvcController u) {
        if (u != null) STOP_EXECUTOR.execute(() -> { try { u.stop(); } catch (Throwable ignored) {} });
    }
    // Called only on the main looper. Never start a service just to update
    // a projection that Android may already have revoked.
    static void updateProjection(boolean video, boolean audio, int maxDim, boolean keep) {
        updateProjection(video, audio, maxDim, keep, null);
    }

    static void updateProjection(boolean video, boolean audio, int maxDim, boolean keep, String playbackSpec) {
        CaptureService svc = instance;
        if (svc == null || svc.screen == null || !screenActive || nativeShutdownRequested) return;
        if (!video && !audio && !keep) {
            svc.endProjection();
            return;
        }
        screenProducing = video || audio;
        svc.screen.setVideoEnabled(video);
        svc.screen.setAudioEnabled(audio, playbackSpec);
        svc.screen.setMaxDimension(maxDim);
    }

    private void endProjection() {
        ScreenController previous;
        synchronized (producerLock) {
            previous = screen;
            screen = null;
        }
        screenActive = false;
        screenProducing = false;
        stopScreenAsync(previous);
        ScreenCaptureController.captureStopped(false);
        foreground();
    }

    static boolean isCapturing() { return cameraActive || microphoneActive || screenActive || uvcActive || qtBroadcastActive || sessionBgActive; }
    static boolean hasActiveUvc() { return uvcActive; }
    static boolean hasHardwareOrBroadcastForeground() {
        return cameraActive || microphoneActive || screenActive || uvcActive || qtBroadcastActive;
    }
    static void startAction(android.content.Context ctx, Intent intent, boolean requireForeground) {
        if (ctx == null || intent == null) return;
        if (requireForeground && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            try {
                ctx.startForegroundService(intent);
                return;
            } catch (Throwable ignored) {}
        }
        try {
            ctx.startService(intent);
        } catch (Throwable t) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent);
            } else {
                throw t;
            }
        }
    }
    static boolean needsCameraRecovery() {
        CaptureService svc = instance;
        return cameraDesired && (!cameraActive || svc == null
            || (svc.routedCameraMode ? !svc.cameraGroup.isHealthy() : svc.camera == null));
    }
    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        if (!visibleStudio) main.postDelayed(idleCheck, PREVIEW_GRACE_MS);
        cameraGroup = new CameraGroup(this, main, STOP_EXECUTOR, () -> !nativeShutdownRequested && !sleeping && routedCameraMode,
            active -> {
                if (!routedCameraMode || nativeShutdownRequested) return;
                // Retain cameraActive (and FOREGROUND_SERVICE_TYPE_CAMERA) while cameraDesired is true
                // so Android 14-17 allows background camera recovery if HAL disconnects under heavy load.
                boolean nextActive = active || cameraDesired;
                cameraActive = nextActive;
                if (!nextActive) VtuberSourceManager.onMainCameraStateChanged(this, false);
                foreground();
            });
        wakeLock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "obsandroid:capture");
        wakeLock.setReferenceCounted(false);
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("obs_capture", "Captura OBS", NotificationManager.IMPORTANCE_LOW));
        try {
            AudioManager am = getSystemService(AudioManager.class);
            if (am != null) {
                audioHotplugCb = new AudioDeviceCallback() {
                    @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
                        if (!audioHotplugPrimed) {
                            audioHotplugPrimed = true;
                            return;
                        }
                        java.util.List<String> activeSpecs;
                        synchronized (producerLock) {
                            if (!microphoneActive || added == null || microphones.isEmpty()) return;
                            activeSpecs = new java.util.ArrayList<>(microphones.keySet());
                        }
                        java.util.List<String> toRestart = new java.util.ArrayList<>();
                        for (String spec : activeSpecs) {
                            String base = AudioCaptureController.stripSpecSuffix(spec);
                            if ("builtin".equals(base)) continue; // Never hijack explicit phone mic
                            for (AudioDeviceInfo d : added) {
                                if (!d.isSource()) continue;
                                if ("default".equals(base)) {
                                    if ((AudioCaptureController.isUsbOrExternalAudio(d.getType())
                                            || d.getType() == AudioDeviceInfo.TYPE_WIRED_HEADSET)
                                        && !AudioCaptureController.isWebcamAudioDevice(CaptureService.this, d)) {
                                        toRestart.add(spec);
                                        break;
                                    }
                                } else if (AudioCaptureController.matchesDeviceSpec(spec, d)) {
                                    toRestart.add(spec);
                                    break;
                                }
                            }
                        }
                        if (!toRestart.isEmpty()) {
                            main.post(() -> {
                                for (String spec : toRestart) {
                                    Log.i("ObsAudio", "Audio input hot-plugged -> rebinding spec=" + spec);
                                    restartMicSpec(spec);
                                }
                            });
                        }
                    }
                    @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
                        java.util.List<String> activeSpecs;
                        synchronized (producerLock) {
                            if (!microphoneActive || removed == null || microphones.isEmpty()) return;
                            activeSpecs = new java.util.ArrayList<>(microphones.keySet());
                        }
                        java.util.List<String> toRestart = new java.util.ArrayList<>();
                        for (String spec : activeSpecs) {
                            String base = AudioCaptureController.stripSpecSuffix(spec);
                            if ("builtin".equals(base)) continue;
                            for (AudioDeviceInfo d : removed) {
                                if (d.isSource() && AudioCaptureController.isExternalOrHeadsetAudio(d.getType())) {
                                    toRestart.add(spec);
                                    break;
                                }
                            }
                        }
                        if (!toRestart.isEmpty()) {
                            main.post(() -> {
                                for (String spec : toRestart) {
                                    Log.i("ObsAudio", "External audio input removed -> refreshing spec=" + spec);
                                    restartMicSpec(spec);
                                }
                            });
                        }
                    }
                };
                am.registerAudioDeviceCallback(audioHotplugCb, main);
            }
        } catch (Throwable ignored) {}
    }
    private void startCameraControllerLocked(String devId, float zoom, int exposure) {
        main.removeCallbacks(cameraRetryRunnable);
        CameraController oldCam = camera;
        final CameraController[] ref = new CameraController[1];
        CameraController nextCam = new CameraController(this, devId, zoom, exposure, () -> failed("camera", ref[0]));
        nextCam.setOnOpenedCallback(() -> main.post(() -> {
            // A briefly opened but repeatedly failing camera must exhaust the retry budget.
            main.postDelayed(() -> {
                if (camera == nextCam && cameraActive) cameraRetryAttempt = 0;
            }, 30000);
        }));
        ref[0] = nextCam;
        camera = nextCam;
        STOP_EXECUTOR.execute(() -> {
            try { FaceTrackerManager.stopBackgroundFrontCamera(); } catch (Throwable ignored) {}
            if (oldCam != null) { try { oldCam.stop(); } catch (Throwable ignored) {} }
            if (camera == nextCam && cameraActive && cameraDesired && !nativeShutdownRequested) {
                nextCam.start();
            }
        });
    }

    private void attemptCameraReconnect() {
        if (sleeping || !cameraDesired || nativeShutdownRequested) return;
        if (camera != null && cameraActive) return;
        Log.i("ObsCaptureService", "Reconnecting camera (attempt=" + cameraRetryAttempt + ", dev=" + currentCameraId + ")");
        cameraActive = true;
        foreground();
        startCameraControllerLocked(currentCameraId, currentZoom, currentExposure);
    }

    private void foreground() {
        boolean anyWork = isCapturing();
        if (!anyWork) {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            foregroundStarted = false;
            activeForegroundTypes = 0;
            try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) {}
            stopSelf();
            return;
        }
        int specialFlag = (android.os.Build.VERSION.SDK_INT >= 34 && !specialUseTimedOut)
            ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : 0;
        // Include SPECIAL_USE upfront alongside hardware/broadcast FGS types on API 34+ so transitioning
        // to background or toggling broadcast/recording never triggers a background FGS type mutation.
        // Also retain already-acquired CAMERA capability while projection/broadcast is running so
        // scene switches or transient HAL reconnects in the background keep Camera2 access.
        boolean keepCameraType = cameraActive || (foregroundStarted
            && (activeForegroundTypes & ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0
            && (screenActive || qtBroadcastActive || microphoneActive));
        int connectedFlag = (android.os.Build.VERSION.SDK_INT >= 29 && uvcActive)
            ? ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE : 0;
        int types = (keepCameraType ? ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA : 0) |
            (microphoneActive ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0) |
            (screenActive ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION : 0) |
            connectedFlag |
            specialFlag;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, LauncherActivity.class), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, CaptureService.class).setAction(STOP), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String statusText = sleeping ? "Vista previa en reposo" : (qtBroadcastActive)
            ? "Transmisión / grabación OBS activa"
            : (cameraActive || microphoneActive || screenActive || uvcActive)
                ? "Captura activa · cámara, micrófono, USB o pantalla"
                : "Sesión de estudio activa en segundo plano";
        Notification.Builder nb = new Notification.Builder(this, "obs_capture")
            .setSmallIcon(R.drawable.ic_stat_obs)
            .setLargeIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
            .setContentTitle("OBS Studio")
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(open);
        if (cameraActive || microphoneActive || screenActive || uvcActive) {
            nb.addAction(android.R.drawable.ic_media_pause, "Detener captura", stop);
        }
        if (qtBroadcastActive) {
            PendingIntent saveReplay = PendingIntent.getService(this, 3,
                new Intent(this, CaptureService.class).setAction(QUICK_ACTION)
                    .putExtra(ObsQuickTiles.EXTRA_QUICK_ACTION, ObsQuickTiles.ACTION_SAVE_REPLAY),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nb.addAction(android.R.drawable.ic_menu_save, "Guardar Replay", saveReplay);
            PendingIntent toggleRec = PendingIntent.getService(this, 4,
                new Intent(this, CaptureService.class).setAction(QUICK_ACTION)
                    .putExtra(ObsQuickTiles.EXTRA_QUICK_ACTION, ObsQuickTiles.ACTION_TOGGLE_RECORD),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nb.addAction(android.R.drawable.ic_media_ff, "Grabar / Parar", toggleRec);
        }
        if (screenActive) {
            PendingIntent end = PendingIntent.getService(this, 2,
                new Intent(this, CaptureService.class).setAction(STOP_SCREEN),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nb.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Detener pantalla", end);
        }
        Notification notification = nb.build();
        // If already foreground with the exact same FGS types, just update the notification without
        // calling startForeground() again (which on Android 14-16 from background can trigger WIU checks).
        if (foregroundStarted && activeForegroundTypes == types) {
            try {
                NotificationManager nm = getSystemService(NotificationManager.class);
                if (nm != null) nm.notify(301, notification);
            } catch (Throwable ignored) {}
        } else {
            try {
                if (android.os.Build.VERSION.SDK_INT >= 29 && types != 0) {
                    startForeground(301, notification, types);
                } else {
                    startForeground(301, notification);
                }
                foregroundStarted = true;
                activeForegroundTypes = types;
            } catch (Throwable t) {
                Log.w("ObsCaptureService", "startForeground fallback (types=" + types + "): " + t.getMessage());
                if (foregroundStarted && activeForegroundTypes != 0) {
                    // Never downgrade an active CAMERA/MIC/MEDIA_PROJECTION FGS to SPECIAL_USE-only!
                    try {
                        NotificationManager nm = getSystemService(NotificationManager.class);
                        if (nm != null) nm.notify(301, notification);
                    } catch (Throwable ignored) {}
                } else {
                    try {
                        if (android.os.Build.VERSION.SDK_INT >= 34) {
                            startForeground(301, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                            activeForegroundTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
                        } else {
                            startForeground(301, notification);
                            activeForegroundTypes = 0;
                        }
                        foregroundStarted = true;
                    } catch (Throwable t2) {
                        Log.w("ObsCaptureService", "startForeground specialUse fallback failed: " + t2.getMessage());
                        stopSelf();
                        return;
                    }
                }
            }
        }
        main.removeCallbacks(wakeLockRenewRunnable);
        if (!sleeping && wakeLock != null && (cameraActive || microphoneActive || screenActive || uvcActive || qtBroadcastActive)) {
            try {
                wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
                main.postDelayed(wakeLockRenewRunnable, WAKELOCK_RENEW_MS);
            } catch (Throwable ignored) {}
        } else if (wakeLock != null && wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Throwable ignored) {}
        }
    }

    private void renewWakeLockIfNeeded() {
        if (instance != this || nativeShutdownRequested) return;
        if (!sleeping && wakeLock != null && (cameraActive || microphoneActive || screenActive || uvcActive || qtBroadcastActive)) {
            try {
                wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
                main.postDelayed(wakeLockRenewRunnable, WAKELOCK_RENEW_MS);
            } catch (Throwable ignored) {}
        } else if (wakeLock != null && wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Throwable ignored) {}
        }
    }
    private void failed(String source, Object controller) {
        main.post(() -> {
            Log.e("ObsCaptureService", "Capture stopped: " + source);
            if ("camera".equals(source) && (controller == null || controller == camera)) {
                CameraController c = camera;
                camera = null;
                stopCameraAsync(c);
                if (cameraDesired && !nativeShutdownRequested && cameraRetryAttempt < MAX_CAMERA_RETRY_ATTEMPTS) {
                    int shift = Math.min(cameraRetryAttempt, 4);
                    long delayMs = 1000L << shift; // 1s, 2s, 4s, 8s, 16s capped backoff
                    cameraRetryAttempt++;
                    Log.w("ObsCaptureService", "Camera interrupted unexpectedly; scheduling auto-reconnect in " + delayMs + "ms (attempt " + cameraRetryAttempt + ")");
                    main.removeCallbacks(cameraRetryRunnable);
                    main.postDelayed(cameraRetryRunnable, delayMs);
                    // Keep cameraActive=true during bounded retry window so FOREGROUND_SERVICE_TYPE_CAMERA stays alive
                    return;
                }
                cameraActive = false;
            } else if ("microphone".equals(source)) {
                if (controller == null) {
                    microphoneActive = false;
                    stopAllMicsLocked();
                } else {
                    AudioCaptureController m = null;
                    synchronized (producerLock) {
                        String foundKey = null;
                        for (java.util.Map.Entry<String, AudioCaptureController> e : microphones.entrySet()) {
                            if (e.getValue() == controller) { foundKey = e.getKey(); break; }
                        }
                        if (foundKey == null) return; // Stale callback from replaced controller
                        final String key = foundKey;
                        final int retries = micFailures.getOrDefault(key, 0);
                        if (!sleeping && !nativeShutdownRequested && microphoneActive && retries < 3 &&
                                checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                                    == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                            micFailures.put(key, retries + 1);
                            main.postDelayed(() -> {
                                if (instance != this || nativeShutdownRequested || sleeping || !microphoneActive) return;
                                synchronized (producerLock) {
                                    if (microphones.get(key) != controller) return;
                                }
                                restartMicSpec(key);
                                AudioCaptureController replacement = microphones.get(key);
                                main.postDelayed(() -> {
                                    if (microphones.get(key) == replacement) micFailures.remove(key);
                                }, 30000);
                            }, 1000L << retries);
                            return;
                        }
                        micFailures.remove(key);
                        m = microphones.remove(foundKey);
                        microphoneActive = !microphones.isEmpty();
                    }
                    stopMicAsync(m, !microphoneActive);
                }
            } else if ("screen".equals(source) && (controller == null || controller == screen)) {
                screenActive = false;
                screenProducing = false;
                ScreenController s;
                synchronized (producerLock) { s = screen; screen = null; }
                stopScreenAsync(s);
                ScreenCaptureController.captureStopped(false);
            } else if ("uvc".equals(source) && (controller == null || controller == uvc)) {
                uvcActive = false; UsbUvcController u = uvc; uvc = null; stopUvcAsync(u);
            } else {
                return; // Stale callback from a replaced controller
            }
            foreground();
        });
    }
    private void failed(String source) { failed(source, null); }
    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent == null) { stopSelf(); return START_NOT_STICKY; }
        String action = intent.getAction();
        if (nativeShutdownRequested) {
            Log.i("ObsCaptureService", "Ignoring capture command after native shutdown began: " + action);
            satisfyForegroundBeforeStop();
            stopSelf(id);
            return START_NOT_STICKY;
        }
        try {
            if (STOP.equals(action)) {
                satisfyForegroundBeforeStop();
                stopSelf();
                return START_NOT_STICKY;
            }
            if (STREAM_KEEPALIVE.equals(action)) {
                qtBroadcastActive = intent.getBooleanExtra("active", false);
                if (qtBroadcastActive) { backgroundPreview(false); StudioIdle.outputStarting(); setStudioIdle(false); wakeInputs(); }
                else if (!visibleStudio) studioVisible(false);
                foreground();
                ObsQuickTiles.syncFromNativeAsync(this);
                return START_NOT_STICKY;
            }
            if (QUICK_ACTION.equals(action)) {
                final String qa = intent.getStringExtra(ObsQuickTiles.EXTRA_QUICK_ACTION);
                if (!foregroundStarted) {
                    if (isCapturing()) foreground();
                    else satisfyForegroundBeforeStop();
                }
                if (sleeping) wakeInputs();
                if (qa != null && !qa.isEmpty()) {
                    EngineRuntime.EXECUTOR.execute(() -> {
                        try {
                            String payload = new org.json.JSONObject().put("action", qa).toString();
                            if (FlutterStudioActivity.isEngineAlive()) {
                                NativeBridge.flutterExecuteAction(payload);
                                ObsQuickTiles.syncFromNativeAsync(this);
                            } else if (QtObsActivity.getActiveInstance() != null) {
                                NativeBridge.remoteExecuteAction(payload);
                                ObsQuickTiles.syncFromNativeAsync(this);
                            }
                        } catch (Throwable t) {
                            Log.w("ObsCaptureService", "Quick action failed (" + qa + "): " + t.getMessage());
                        }
                    });
                }
                if (!isCapturing()) stopSelf(id);
                return START_NOT_STICKY;
            }
            if (SESSION_KEEPALIVE.equals(action)) {
                sessionBgActive = intent.getBooleanExtra("active", false);
                foreground();
                return START_NOT_STICKY;
            }
            boolean disablingOnly = (CAMERA_CONFIG.equals(action) || MIC_CONFIG.equals(action) || UVC_CONFIG.equals(action))
                && !intent.getBooleanExtra("enabled", true);
            if (sleeping) {
                if (CAMERA_RECOVER.equals(action) && !outputBusy()) {
                    if (!foregroundStarted) satisfyForegroundBeforeStop();
                    return START_NOT_STICKY;
                }
                if (!disablingOnly) wakeInputs();
            }
            if (!visibleStudio && !main.hasCallbacks(idleCheck)) main.postDelayed(idleCheck, PREVIEW_GRACE_MS);
            if (CAMERA_RECOVER.equals(action)) {
                if (routedCameraMode) {
                    if (cameraDesired && !cameraActive) {
                        cameraActive = true;
                        foreground();
                    } else if (!foregroundStarted) {
                        foreground();
                    }
                    cameraGroup.recover();
                    return START_NOT_STICKY;
                }
                if (cameraDesired && (!cameraActive || camera == null)) {
                    cameraRetryAttempt = 0;
                    attemptCameraReconnect();
                } else if (!foregroundStarted) {
                    foreground();
                }
                return START_NOT_STICKY;
            }
            if (CAMERA_RECONFIGURE.equals(action)) {
                if (routedCameraMode) {
                    if (!foregroundStarted) foreground();
                    cameraGroup.reopen();
                    return START_NOT_STICKY;
                }
                if (cameraDesired && cameraActive && camera != null) {
                    cameraRetryAttempt = 0;
                    startCameraControllerLocked(currentCameraId, currentZoom, currentExposure);
                } else if (!foregroundStarted) {
                    foreground();
                }
                return START_NOT_STICKY;
            }
            if (CAMERA_CONFIG.equals(action)) {
                boolean enabled = intent.getBooleanExtra("enabled", true);
                String devId = intent.getStringExtra("deviceId");
                if (devId == null || devId.isEmpty()) devId = "default";
                if (devId.startsWith("[")) {
                    if (!routedCameraMode) {
                        routedCameraMode = true;
                        main.removeCallbacks(cameraRetryRunnable);
                        CameraController old = camera;
                        camera = null;
                        stopCameraAsync(old);
                    }
                    cameraDesired = enabled;
                    if (enabled && !cameraActive) {
                        cameraActive = true;
                        foreground();
                    } else if (!foregroundStarted) {
                        foreground();
                    }
                    cameraGroup.update(enabled ? devId : "[]");
                    return START_NOT_STICKY;
                }
                if (routedCameraMode) {
                    if (!foregroundStarted) foreground();
                    return START_NOT_STICKY;
                }
                float zoom = intent.getFloatExtra("zoom", 1.0f);
                int exposure = intent.getIntExtra("exposure", 0);
                if (!enabled) {
                    cameraDesired = false;
                    cameraActive = false;
                    cameraRetryAttempt = 0;
                    main.removeCallbacks(cameraRetryRunnable);
                    CameraController oldCam = camera; camera = null;
                    stopCameraAsync(oldCam);
                    foreground();
                    VtuberSourceManager.onMainCameraStateChanged(this, false);
                } else if (!cameraActive || camera == null ||
                        !CameraController.captureIdentity(devId).equals(CameraController.captureIdentity(currentCameraId))) {
                    cameraDesired = true;
                    cameraRetryAttempt = 0;
                    currentCameraId = devId;
                    currentZoom = zoom;
                    currentExposure = exposure;
                    cameraActive = true;
                    foreground();
                    startCameraControllerLocked(devId, zoom, exposure);
                } else {
                    cameraDesired = true;
                    if (!devId.equals(currentCameraId) || Math.abs(zoom - currentZoom) > 0.01f ||
                            exposure != currentExposure) {
                        currentCameraId = devId;
                        currentZoom = zoom;
                        currentExposure = exposure;
                        camera.updateConfig(devId, zoom, exposure);
                    }
                }
            } else if (MIC_CONFIG.equals(action)) {
                boolean enabled = intent.getBooleanExtra("enabled", true);
                boolean forceReconnect = intent.getBooleanExtra("forceReconnect", false);
                String devIdStr = intent.getStringExtra("deviceId");
                java.util.Set<String> desiredSpecs = new java.util.LinkedHashSet<>();
                if (enabled && devIdStr != null && !devIdStr.isEmpty()) {
                    for (String line : devIdStr.split("\n")) {
                        String trimmed = line.trim();
                        if (!trimmed.isEmpty()) desiredSpecs.add(trimmed);
                    }
                }
                if (enabled && desiredSpecs.isEmpty()) desiredSpecs.add("default");

                if (!enabled || desiredSpecs.isEmpty()) {
                    microphoneActive = false;
                    stopAllMicsLocked();
                    foreground();
                } else {
                    microphoneActive = true;
                    foreground();
                    // 1) Stop any previously active mic specs no longer requested (or all on explicit reconnect)
                    java.util.List<AudioCaptureController> toStop = new java.util.ArrayList<>();
                    java.util.List<AudioCaptureController> toStart = new java.util.ArrayList<>();
                    synchronized (producerLock) {
                        java.util.Iterator<java.util.Map.Entry<String, AudioCaptureController>> it = microphones.entrySet().iterator();
                        while (it.hasNext()) {
                            java.util.Map.Entry<String, AudioCaptureController> entry = it.next();
                            if (forceReconnect || !desiredSpecs.contains(entry.getKey())) {
                                micFailures.remove(entry.getKey());
                                toStop.add(entry.getValue());
                                it.remove();
                            }
                        }
                        // 2) Start any newly requested mic specs concurrently
                        for (String spec : desiredSpecs) {
                            if (!microphones.containsKey(spec)) {
                                final AudioCaptureController[] ref = new AudioCaptureController[1];
                                AudioCaptureController nextMic = new AudioCaptureController(this, null, spec, () -> failed("microphone", ref[0]));
                                ref[0] = nextMic;
                                microphones.put(spec, nextMic);
                                toStart.add(nextMic);
                            }
                        }
                    }
                    if (!toStop.isEmpty() || !toStart.isEmpty()) {
                        STOP_EXECUTOR.execute(() -> {
                            for (AudioCaptureController oldMic : toStop) {
                                try { oldMic.stop(false); } catch (Throwable ignored) {}
                            }
                            main.post(() -> {
                                if (!microphoneActive) return;
                                for (AudioCaptureController nextMic : toStart) {
                                    boolean present;
                                    synchronized (producerLock) { present = microphones.containsValue(nextMic); }
                                    if (present) nextMic.start();
                                }
                            });
                        });
                    }
                }
            } else if (UVC_CONFIG.equals(action)) {
                boolean enabled = intent.getBooleanExtra("enabled", true);
                boolean forceReconnect = intent.getBooleanExtra("forceReconnect", false);
                String devSpec = intent.getStringExtra("deviceId");
                if (devSpec == null || devSpec.isEmpty()) devSpec = "default";
                if (!enabled || "[]".equals(devSpec.trim())) {
                    uvcActive = false;
                    sleepingUvc = false;
                    currentUvcDevice = "default";
                    UsbUvcController oldUvc;
                    synchronized (producerLock) { oldUvc = uvc; uvc = null; }
                    stopUvcAsync(oldUvc);
                    foreground();
                } else {
                    boolean changed = forceReconnect || !uvcActive || !devSpec.equals(currentUvcDevice);
                    currentUvcDevice = devSpec;
                    uvcActive = true;
                    sleepingUvc = false;
                    foreground();
                    UsbUvcController activeUvc;
                    synchronized (producerLock) {
                        if (uvc == null) {
                            uvc = new UsbUvcController(this, () -> {});
                            changed = true;
                        }
                        activeUvc = uvc;
                    }
                    if (changed && activeUvc != null) {
                        activeUvc.updateRequests(devSpec, forceReconnect);
                    }
                }
            } else if (CAMERA.equals(action) && !routedCameraMode) {
                cameraActive = !cameraActive;
                cameraDesired = cameraActive;
                cameraRetryAttempt = 0;
                main.removeCallbacks(cameraRetryRunnable);
                foreground();
                if (cameraActive) { startCameraControllerLocked(front ? "front" : "default", currentZoom, currentExposure); }
                else { CameraController oldCam = camera; camera = null; stopCameraAsync(oldCam); }
            } else if (MIC.equals(action)) {
                microphoneActive = !microphoneActive;
                foreground();
                if (microphoneActive) {
                    final AudioCaptureController[] ref = new AudioCaptureController[1];
                    AudioCaptureController m = new AudioCaptureController(this, null, "default", () -> failed("microphone", ref[0]));
                    ref[0] = m;
                    synchronized (producerLock) {
                        microphones.put("default", m);
                    }
                    m.start();
                } else {
                    stopAllMicsLocked();
                }
            } else if (SCREEN_AUDIO.equals(action)) {
                if (screenActive && screen != null) {
                    screen.setAudioEnabled(intent.getBooleanExtra("audio", true), intent.getStringExtra("playbackSpec"));
                    int maxDim = intent.getIntExtra("maxDim", 0);
                    if (maxDim >= 720) screen.setMaxDimension(maxDim);
                }
            } else if (STOP_SCREEN.equals(action)) {
                endProjection();
            } else if (SCREEN.equals(action)) {
                Intent consent = intent.getParcelableExtra("consent");
                if (consent == null) throw new IllegalArgumentException("A fresh MediaProjection consent is required");
                final int resultCode = intent.getIntExtra("resultCode", 0);
                final boolean captureVideo = intent.getBooleanExtra("video", true);
                final boolean captureAudio = intent.getBooleanExtra("audio", false);
                final int captureMaxDim = intent.getIntExtra("maxDim", 1920);
                final String playbackSpec = intent.getStringExtra("playbackSpec");
                screenActive = true;
                screenProducing = captureVideo || captureAudio;
                try {
                    foreground();
                    final ScreenController[] ref = new ScreenController[1];
                    ref[0] = new ScreenController(this, () -> failed("screen", ref[0]));
                    final ScreenController replaced;
                    synchronized (producerLock) {
                        replaced = screen;
                        screen = ref[0];
                    }
                    if (replaced != null) {
                        // Hot-replacing an active projection (e.g. switching captured app or mode):
                        // release old VirtualDisplay/AudioRecord off the main thread before starting new one.
                        STOP_EXECUTOR.execute(() -> {
                            try { replaced.stop(false); } catch (Throwable ignored) {}
                            main.post(() -> {
                                boolean stillCurrent;
                                synchronized (producerLock) { stillCurrent = (screen == ref[0]); }
                                if (stillCurrent && screenActive && !nativeShutdownRequested) {
                                    ref[0].start(resultCode, consent, captureVideo, captureAudio, captureMaxDim, playbackSpec);
                                    ScreenCaptureController.started();
                                }
                            });
                        });
                    } else {
                        ref[0].start(resultCode, consent, captureVideo, captureAudio, captureMaxDim, playbackSpec);
                        ScreenCaptureController.started();
                    }
                } catch (RuntimeException error) {
                    ScreenController previous;
                    synchronized (producerLock) { previous = screen; screen = null; }
                    screenActive = false;
                    screenProducing = false;
                    stopScreenAsync(previous);
                    ScreenCaptureController.captureStopped(true);
                    foreground();
                    throw error;
                }
            } else if (SWITCH_CAMERA.equals(action) && !routedCameraMode) {
                front = !front;
                currentCameraId = front ? "front" : "default";
                if (cameraActive) {
                    cameraRetryAttempt = 0;
                    startCameraControllerLocked(currentCameraId, currentZoom, currentExposure);
                }
            } else if (ZOOM.equals(action) && camera != null) {
                currentZoom = intent.getFloatExtra("zoom", 1f);
                camera.setZoom(currentZoom);
            } else if (EXPOSURE.equals(action) && camera != null) {
                currentExposure = intent.getIntExtra("ev", 0);
                camera.setExposure(currentExposure);
            }
        } catch (Exception error) {
            Log.e("ObsCaptureService", "Capture service command error", error);
        }
        if (!foregroundStarted) {
            foreground();
        }
        return START_NOT_STICKY;
    }
    @Override public void onTimeout(int startId) {
        Log.w("ObsCaptureService", "Foreground service timeout (startId=" + startId + "), stopping service cleanly");
        sessionBgActive = false;
        if (!cameraActive && !microphoneActive && !screenActive && !uvcActive && !qtBroadcastActive) {
            stopSelf(startId);
        } else {
            foreground();
        }
    }
    @Override public void onTimeout(int startId, int fgsType) {
        Log.w("ObsCaptureService", "Foreground service type timeout (fgsType=" + fgsType + ", startId=" + startId + ")");
        if ((fgsType & ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0 && cameraActive) {
            cameraActive = false;
            if (routedCameraMode) cameraGroup.suspend();
            CameraController oldCam = camera; camera = null;
            stopCameraAsync(oldCam);
        }
        if ((fgsType & ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0 && microphoneActive) {
            microphoneActive = false;
            stopAllMicsLocked();
        }
        if ((fgsType & ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) != 0 && screenActive) {
            screenActive = false;
            screenProducing = false;
            ScreenCaptureController.captureStopped(false);
            ScreenController oldSc;
            synchronized (producerLock) { oldSc = screen; screen = null; }
            stopScreenAsync(oldSc);
        }
        if ((fgsType & ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) != 0 && uvcActive) {
            uvcActive = false;
            sleepingUvc = false;
            UsbUvcController oldUvc;
            synchronized (producerLock) { oldUvc = uvc; uvc = null; }
            stopUvcAsync(oldUvc);
        }
        if ((fgsType & ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) != 0) {
            sessionBgActive = false;
            specialUseTimedOut = true;
            // On Android 15+/targetSdk 36, keeping FGS alive with only SPECIAL_USE after SPECIAL_USE timed out
            // triggers ForegroundServiceDidNotStopInTimeException. Stop cleanly unless a non-expired HW FGS remains.
            if (!cameraActive && !microphoneActive && !screenActive && !uvcActive) {
                qtBroadcastActive = false;
                stopSelf(startId);
                return;
            }
        }
        if (!cameraActive && !microphoneActive && !screenActive && !uvcActive && !qtBroadcastActive && !sessionBgActive) {
            stopSelf(startId);
        } else {
            foreground();
        }
    }
    @Override public void onDestroy() {
        main.removeCallbacks(idleCheck);
        main.removeCallbacks(cameraRetryRunnable);
        main.removeCallbacks(wakeLockRenewRunnable);
        if (routedCameraMode) {
            routedCameraMode = false;
            cameraGroup.stop();
        }
        cameraDesired = false;
        cameraActive = microphoneActive = screenActive = screenProducing = uvcActive = false;
        qtBroadcastActive = false;
        sessionBgActive = false;
        foregroundStarted = false;
        activeForegroundTypes = 0;
        try {
            AudioManager am = getSystemService(AudioManager.class);
            if (am != null && audioHotplugCb != null) {
                am.unregisterAudioDeviceCallback(audioHotplugCb);
                audioHotplugCb = null;
            }
        } catch (Throwable ignored) {}
        CameraController oldCam = camera; camera = null;
        UsbUvcController oldUvc = uvc; uvc = null;
        stopCameraAsync(oldCam);
        stopAudioAndScreenSynchronously();
        stopUvcAsync(oldUvc);
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) {}
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        // The Qt and Flutter controllers own libobs lifecycle; capture service never shuts it down.
        if (instance == this) { ScreenCaptureController.captureStopped(false); instance = null; }
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }

    static org.json.JSONObject getDiagnosticSnapshot(android.content.Context ctx) {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            o.put("serviceRunning", instance != null);
            o.put("cameraActive", cameraActive);
            o.put("cameraDesired", cameraDesired);
            o.put("microphoneActive", microphoneActive);
            o.put("screenActive", screenActive);
            o.put("screenProducing", screenProducing);
            o.put("uvcActive", uvcActive);
            o.put("qtBroadcastActive", qtBroadcastActive);
            o.put("sessionBgActive", sessionBgActive);
            o.put("visibleStudio", visibleStudio);
            o.put("backgroundPreview", backgroundPreview);
            CaptureService svc = instance;
            if (svc != null) {
                o.put("sleeping", svc.sleeping);
                o.put("routedCameraMode", svc.routedCameraMode);
                o.put("foregroundStarted", svc.foregroundStarted);
                o.put("activeForegroundTypes", svc.activeForegroundTypes);
                o.put("specialUseTimedOut", svc.specialUseTimedOut);
                o.put("cameraRetryAttempt", svc.cameraRetryAttempt);
                o.put("currentCameraId", svc.currentCameraId);
                o.put("currentZoom", svc.currentZoom);
                o.put("currentExposure", svc.currentExposure);
                o.put("currentUvcDevice", svc.currentUvcDevice);
                CameraGroup cg = svc.cameraGroup;
                if (cg != null) o.put("cameraGroup", cg.getDiagnosticSnapshot());
                CameraController singleCam = svc.camera;
                if (singleCam != null) o.put("singleCamera", singleCam.getDiagnosticSnapshot());
                UsbUvcController uvcCtrl;
                org.json.JSONArray micSpecs = new org.json.JSONArray();
                synchronized (svc.producerLock) {
                    uvcCtrl = svc.uvc;
                    for (String k : svc.microphones.keySet()) micSpecs.put(k);
                }
                if (uvcCtrl != null) o.put("usbUvc", uvcCtrl.getDiagnosticSnapshot());
                o.put("activeMicrophones", micSpecs);
                org.json.JSONObject micFailObj = new org.json.JSONObject();
                synchronized (svc.micFailures) {
                    for (java.util.Map.Entry<String, Integer> e : svc.micFailures.entrySet()) {
                        micFailObj.put(e.getKey(), e.getValue());
                    }
                }
                o.put("micFailures", micFailObj);
            }
            if (ctx != null) {
                o.put("micStatus", ObsHost.getMicrophoneStatus("default"));
                o.put("screenStatus", ScreenCaptureController.status());
                o.put("screenStatusDescription", ScreenCaptureController.statusDescription());
                o.put("playbackStatusDescription", ScreenCaptureController.playbackStatusDescription(ctx));
                o.put("playbackActive", AudioCaptureController.isPlaybackCaptureActive());
                o.put("playbackSilenced", AudioCaptureController.isPlaybackCaptureSilenced());
                o.put("playbackBlockedSource", AudioCaptureController.playbackBlockedSource());
                o.put("playbackSummary", AudioCaptureController.playbackActiveSummary(ctx));
            }
        } catch (Throwable ignored) {}
        return o;
    }
}
