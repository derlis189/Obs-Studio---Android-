// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Context;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.Handler;
import android.util.Log;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

/** Reconciles the visible OBS camera sources on the service's main thread. */
final class CameraGroup {
    private static final String TAG = "ObsCameraGroup";

    private static final class Request {
        final String spec;
        final float zoom;
        final int exposure;
        final boolean standby;

        Request(JSONObject request) throws org.json.JSONException {
            spec = request.getString("spec");
            zoom = (float) request.optDouble("zoom", 1);
            exposure = request.optInt("exposure");
            standby = request.optBoolean("standby", false);
        }
    }

    private static final class Plan {
        final Map<String, Request> devices = new LinkedHashMap<>();
        final Map<String, String> selectors = new LinkedHashMap<>();

        boolean hasSameSessions(Plan other) {
            if (!devices.keySet().equals(other.devices.keySet())) return false;
            for (Map.Entry<String, Request> e : devices.entrySet()) {
                if (!CameraController.captureIdentity(e.getValue().spec).equals(
                        CameraController.captureIdentity(other.devices.get(e.getKey()).spec))) return false;
            }
            return true;
        }
    }

    private final Context context;
    private final Handler main;
    private final Executor stopWorker;
    private final BooleanSupplier canOpen;
    private final Consumer<Boolean> onActive;
    private final Map<String, CameraController> controllers = new LinkedHashMap<>();
    private final Set<String> opened = new LinkedHashSet<>();
    private final Set<String> configured = new LinkedHashSet<>();
    private final Runnable reconcileTask = () -> reconcile(false);
    private final Runnable timeoutTask = () -> failed(this.epoch, "tiempo de apertura agotado");
    private String desired = "[]";
    private String lastUnavailable = "";
    private Plan live = new Plan();
    private int epoch;
    private int retryCount;
    private boolean forceSingle;
    private boolean running;
    private boolean waitingRetry;
    private volatile boolean healthy;
    private boolean availabilityRegistered;
    private final CameraManager.AvailabilityCallback availability = new CameraManager.AvailabilityCallback() {
        @Override public void onCameraAvailable(String id) {
            if ((!running || waitingRetry) && !"[]".equals(desired) && canOpen.getAsBoolean()) {
                main.removeCallbacks(reconcileTask);
                main.post(reconcileTask);
            }
        }
    };

    CameraGroup(Context context, Handler main, Executor stopWorker,
                BooleanSupplier canOpen, Consumer<Boolean> onActive) {
        this.context = context;
        this.main = main;
        this.stopWorker = stopWorker;
        this.canOpen = canOpen;
        this.onActive = onActive;
    }

    void update(String requests) {
        Set<String> nextSelectors = selectorsOf(requests);
        if (requests.equals(desired) && nextSelectors.size() <= 1) return;
        boolean changedSelection = !selectorsOf(desired).equals(nextSelectors);
        desired = requests;
        if (!availabilityRegistered && !"[]".equals(desired)) {
            CameraManager manager = context.getSystemService(CameraManager.class);
            if (manager != null) { manager.registerAvailabilityCallback(availability, main); availabilityRegistered = true; }
        }
        if (changedSelection) {
            forceSingle = false;
            retryCount = 0;
        }
        main.removeCallbacks(reconcileTask);
        if (hasActiveRequest(requests)) {
            if (!changedSelection && running && !waitingRetry && !controllers.isEmpty()) {
                // Wake a running standby camera synchronously (0 ms) so transition frame 0 is live.
                reconcile(false);
            } else if (changedSelection && running) {
                // Brief coalesce on camera-to-camera transition so OBS_TRANSITION_SOURCE_B is settled
                // and rapid taps do not thrash concurrent dual-camera opens.
                main.postDelayed(reconcileTask, 35);
            } else {
                // Open newly visible camera immediately without artificial debounce.
                main.post(reconcileTask);
            }
        } else {
            // Coalesce rapid cut/scene-switch hide+show before entering standby or closing.
            main.postDelayed(reconcileTask, 120);
        }
    }

    private static boolean hasActiveRequest(String requests) {
        try {
            JSONArray array = new JSONArray(requests);
            for (int i = 0; i < array.length(); ++i) {
                if (!array.getJSONObject(i).optBoolean("standby", false)) return true;
            }
        } catch (org.json.JSONException ignored) {}
        return false;
    }

    private static Set<String> selectorsOf(String requests) {
        Set<String> selectors = new LinkedHashSet<>();
        try {
            JSONArray array = new JSONArray(requests);
            for (int i = 0; i < array.length(); ++i)
                selectors.add(CameraController.selector(array.getJSONObject(i).getString("spec")));
        } catch (org.json.JSONException ignored) {}
        return selectors;
    }

    boolean isHealthy() {
        return healthy;
    }

    void recover() {
        if (!"[]".equals(desired) && (!running || waitingRetry || !healthy)) reopen();
    }

    void reopen() {
        main.removeCallbacks(reconcileTask);
        waitingRetry = false;
        forceSingle = false;
        retryCount = 0;
        reconcile(true);
    }

    void pacePreview(boolean idle) {
        for (CameraController camera : controllers.values()) camera.pacePreview(idle);
    }

    void suspend() {
        main.removeCallbacks(reconcileTask);
        waitingRetry = false;
        replace(new Plan(), false, true);
    }

    void stop() {
        if (availabilityRegistered) { context.getSystemService(CameraManager.class).unregisterAvailabilityCallback(availability); availabilityRegistered = false; }
        desired = "[]";
        suspend();
    }

    private static boolean supports(Set<Set<String>> combinations, Set<String> already, String next) {
        for (Set<String> group : combinations)
            if (group.contains(next) && group.containsAll(already)) return true;
        return false;
    }

    private Plan readPlan(String sourceRequests) {
        Plan plan = new Plan();
        List<String> unavailable = new ArrayList<>();
        try {
            JSONArray requests = new JSONArray(sourceRequests);
            if (requests.length() == 0) return plan;
            CameraManager manager = context.getSystemService(CameraManager.class);
            if (manager == null) return plan;
            Set<Set<String>> combinations = Build.VERSION.SDK_INT >= 30 && !forceSingle
                ? manager.getConcurrentCameraIds() : Collections.emptySet();
            for (int i = 0; i < requests.length(); ++i) {
                Request request = new Request(requests.getJSONObject(i));
                String selector = CameraController.selector(request.spec);
                String id = CameraController.resolveSelection(manager, selector);
                if (id != null && request.standby && VtuberSourceManager.isFaceTrackingNeeded()) {
                    Integer facing = manager.getCameraCharacteristics(id)
                        .get(android.hardware.camera2.CameraCharacteristics.LENS_FACING);
                    if (facing == null || facing != android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT) {
                        continue; // Yield hidden rear standby so VTuber headless front tracking can run.
                    }
                }
                if (id != null && plan.devices.containsKey(id)
                        && (selector.contains("~") || CameraController.selector(plan.devices.get(id).spec).contains("~"))
                        && !CameraController.selector(plan.devices.get(id).spec).equals(selector)) {
                    unavailable.add(selector); continue; // A logical session cannot select two different physical streams here.
                }
                if (id == null || (!plan.devices.isEmpty() && !plan.devices.containsKey(id)
                        && !supports(combinations, plan.devices.keySet(), id))) {
                    unavailable.add(selector);
                    continue;
                }
                if (!plan.devices.containsKey(id)) plan.devices.put(id, request);
                plan.selectors.put(selector, id);
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not enumerate requested cameras", e);
        }
        String omitted = unavailable.toString();
        if (!unavailable.isEmpty() && !omitted.equals(lastUnavailable)) {
            Log.w(TAG, "Camera selectors unavailable together: " + omitted);
            Toast.makeText(context, "Una cámara no está disponible con la selección actual", Toast.LENGTH_SHORT).show();
        }
        lastUnavailable = omitted;
        return plan;
    }

    private void reconcile(boolean restart) {
        if (!canOpen.getAsBoolean()) return;
        String effective = desired;
        if (!"[]".equals(desired)) {
            try {
                String queried = NativeBridge.queryCameraRequests();
                if (queried != null && queried.startsWith("[")) effective = queried;
            } catch (Throwable ignored) {}
        }
        Plan plan = readPlan(effective);
        if (plan.devices.isEmpty()) {
            waitingRetry = false;
            replace(plan, true, true);
            return;
        }
        if (!restart && running && !waitingRetry && !controllers.isEmpty() && live.hasSameSessions(plan)) {
            if (!live.selectors.equals(plan.selectors)) publish(plan);
            live = plan;
            for (Map.Entry<String, CameraController> e : controllers.entrySet()) {
                Request next = live.devices.get(e.getKey());
                e.getValue().updateConfig(next.spec, next.zoom, next.exposure, next.standby);
            }
            return;
        }
        waitingRetry = false;
        replace(plan, true, false);
    }

    private void replace(Plan plan, boolean notifyActive, boolean clearRoutes) {
        int batch = ++epoch;
        main.removeCallbacks(timeoutTask);
        healthy = false;
        List<CameraController> previous = new ArrayList<>(controllers.values());
        controllers.clear();
        opened.clear();
        configured.clear();
        live = plan;
        running = !plan.devices.isEmpty();
        if (clearRoutes || !running) NativeBridge.setCameraRoutes("{}");
        if (notifyActive) onActive.accept(running);
        if (previous.isEmpty() && !running) return;
        stopWorker.execute(() -> {
            FaceTrackerManager.stopBackgroundFrontCamera();
            for (CameraController camera : previous) camera.stop();
            main.post(() -> {
                if (epoch != batch || !running || !canOpen.getAsBoolean()) return;
                startBatch(batch);
            });
        });
    }

    private void pauseForRetry() {
        ++epoch;
        main.removeCallbacks(timeoutTask);
        healthy = false;
        waitingRetry = true;
        List<CameraController> previous = new ArrayList<>(controllers.values());
        controllers.clear();
        opened.clear();
        configured.clear();
        if (previous.isEmpty()) return;
        stopWorker.execute(() -> {
            for (CameraController camera : previous) camera.stop();
        });
    }

    private void publish(Plan plan) {
        NativeBridge.setCameraRoutes(new JSONObject(plan.selectors).toString());
    }

    private void startBatch(int batch) {
        healthy = false;
        waitingRetry = false;
        publish(live);
        boolean concurrent = live.devices.size() > 1;
        for (Map.Entry<String, Request> e : live.devices.entrySet()) {
            String id = e.getKey();
            Request request = e.getValue();
            CameraController camera = new CameraController(context, request.spec, request.zoom,
                request.exposure, () -> main.post(() -> failed(batch, id)), id, concurrent);
            camera.setStandby(request.standby);
            camera.setOnDeviceOpenedCallback(() -> main.post(() -> {
                if (batch != epoch || !opened.add(id) || opened.size() != controllers.size()) return;
                for (CameraController openedCamera : controllers.values()) openedCamera.configureOpenedDevice();
            }));
            camera.setOnOpenedCallback(() -> main.post(() -> {
                if (batch != epoch || !configured.add(id) || configured.size() != controllers.size()) return;
                main.removeCallbacks(timeoutTask);
                retryCount = 0;
                healthy = true;
                Log.i(TAG, "Active camera sessions " + configured);
            }));
            controllers.put(id, camera);
        }
        main.postDelayed(timeoutTask, 12000);
        for (CameraController camera : controllers.values()) camera.start();
    }

    void focusAt(float normX, float normY) {
        for (CameraController camera : controllers.values()) {
            if (camera != null) camera.focusAt(normX, normY);
        }
    }

    private void failed(int batch, String reason) {
        if (batch != epoch || !running || !canOpen.getAsBoolean()) return;
        Log.w(TAG, "Camera session failed: " + reason + " (retry=" + (retryCount + 1) + ")");
        if (live.devices.size() > 1) {
            forceSingle = true;
            waitingRetry = false;
            reconcile(true);
        } else if ("[]".equals(desired)) {
            waitingRetry = false;
            replace(new Plan(), true, true);
        } else {
            ++retryCount;
            long delayMs = 1000L << Math.min(retryCount - 1, 4);
            pauseForRetry();
            main.removeCallbacks(reconcileTask);
            main.postDelayed(reconcileTask, delayMs);
        }
    }

    JSONObject getDiagnosticSnapshot() {
        JSONObject o = new JSONObject();
        try {
            o.put("running", running);
            o.put("healthy", healthy);
            o.put("waitingRetry", waitingRetry);
            o.put("retryCount", retryCount);
            o.put("forceSingle", forceSingle);
            o.put("desired", desired);
            o.put("lastUnavailable", lastUnavailable != null ? lastUnavailable : "");
            o.put("opened", new JSONArray(new ArrayList<>(opened)));
            o.put("configured", new JSONArray(new ArrayList<>(configured)));
            JSONArray ctrls = new JSONArray();
            for (CameraController c : new ArrayList<>(controllers.values())) {
                if (c != null) ctrls.put(c.getDiagnosticSnapshot());
            }
            o.put("controllers", ctrls);
        } catch (Throwable ignored) {}
        return o;
    }
}
