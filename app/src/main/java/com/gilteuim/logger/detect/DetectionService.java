package com.gilteuim.logger.detect;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

import com.gilteuim.logger.BuildConfig;
import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.collect.DeviceInfo;
import com.gilteuim.logger.collect.Prefs;
import com.gilteuim.logger.collect.SensorRecorder;
import com.gilteuim.logger.collect.SessionFiles;
import com.gilteuim.logger.collect.WifiScanner;
import com.gilteuim.logger.core.SplitRole;
import com.gilteuim.logger.core.TimeConv;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.data.FloorEntity;
import com.gilteuim.logger.data.RideCandidateEntity;
import com.gilteuim.logger.data.SessionEntity;
import com.gilteuim.logger.detect.engine.LobbyReIdEngine;
import com.gilteuim.logger.detect.engine.ModelSpec;
import com.gilteuim.logger.detect.engine.RealTimeDetector;
import com.gilteuim.logger.ui.HomeActivity;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 실시간 탑승 감지 FGS(location).
 * - 기존 CollectionService 와 완전히 분리되어 수집 모드에 회귀를 주지 않는다.
 * - 2초 출력 주기로 Java 추론을 실행하고, 탑승 후보가 확정되면 Room 에 저장 + 확인 알림을 발행한다.
 * - 15분 무이동 시 자동 종료하며, 선택(기본 켬) 시 수집기와 동일한 포맷으로 원자료를 보존한다.
 */
public class DetectionService extends Service {
    private static final String TAG = "GilTeuimDetect";

    public static final String ACTION_START = "com.gilteuim.logger.detect.START";
    public static final String ACTION_STOP = "com.gilteuim.logger.detect.STOP";
    public static final String ACTION_GEOFENCE_EXIT = "com.gilteuim.logger.detect.GEOFENCE_EXIT";
    public static final String ACTION_REFRESH_TEMPLATES = "com.gilteuim.logger.detect.REFRESH_TEMPLATES";

    public static final String EXTRA_BUILDING_ID = "building_id";
    public static final String EXTRA_START_FLOOR = "start_floor";
    public static final String EXTRA_TRIGGER = "trigger"; // "manual", "geofence", "tile"
    public static final String EXTRA_STOP_REASON = "stop_reason";

    static final String CHANNEL = "detect_fgs";
    static final int NOTIF_ID = 1004;
    private static final long WAKELOCK_TIMEOUT_MS = 120L * 60_000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Object detectorLock = new Object();
    /** 활성 감지 중 진입한 겹치는 지오펜스 건물 ID 목록(현재 건물 EXIT 시 남아 있으면 이어서 감지 시작). */
    private final java.util.LinkedHashSet<Long> queuedGeofenceBuildings = new java.util.LinkedHashSet<>();
    private volatile boolean allowGeofenceHandoff = false;

    private AppDao dao;
    private BuildingEntity building;
    private ModelSpec model;
    private RealTimeDetector detector;
    private SensorRecorder recorder;
    private WifiScanner wifi;
    private SessionEntity rawSession;
    private SessionFiles rawFiles;
    private PowerManager.WakeLock wakeLock;

    private boolean foregroundStarted;
    private boolean wakeLockUsed;
    private volatile boolean stopping;
    private VisitTracker visits;
    private int visitId;
    // A Stop can arrive after an EXIT or idle timeout has already started draining samples.
    private boolean explicitStop;
    private boolean saveRaw;
    private String trigger = "manual";
    private long latencyUs;
    private long startElapsedNs;
    private int candidateCount;

    private final Runnable ticker = new Runnable() {
        private int n = 0;
        @Override public void run() {
            if (!AppState.detecting || stopping) return;
            long nowNs = SystemClock.elapsedRealtimeNanos();
            synchronized (detectorLock) {
                if (detector != null) {
                    AppState.detectWindows = detector.windowsEvaluated();
                    AppState.detectLastInferMs = detector.lastInferenceMs();
                    AppState.detectMaxInferMs = detector.maxInferenceMs();
                    double[] lp = detector.lastProbs();
                    AppState.detectProbEv = lp.length > 1 ? lp[1] : 0.0;
                    AppState.detectProbEs = lp.length > 2 ? lp[2] : 0.0;
                    if (detector.isIdleTimedOut(nowNs, RealTimeDetector.DEFAULT_IDLE_TIMEOUT_NS)) {
                        Log.i(TAG, "15분 무이동 감지로 자동 종료합니다.");
                        finishDetection("idle_15m", false);
                        return;
                    }
                }
            }
            if (foregroundStarted) {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(NOTIF_ID, buildNotification());
            }
            if (++n % 10 == 0 && rawSession != null && dao != null) {
                dao.touch(rawSession.sessionId, nowNs);
            }
            if (n % 30 == 0) {
                Log.i(TAG, String.format(Locale.US,
                        "detect heartbeat: wins=%d candidates=%d lastInfer=%.2fms maxInfer=%.2fms",
                        AppState.detectWindows, candidateCount, AppState.detectLastInferMs, AppState.detectMaxInferMs));
            }
            main.postDelayed(this, 1000);
        }
    };

    @Nullable @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (getApplication() instanceof VisitTracker tracker) visits = tracker;
        String a = intent == null ? null : intent.getAction();
        if (ACTION_START.equals(a)) {
            if (visits != null && !visits.currentRequest(intent)) {
                if (!AppState.detecting && !stopping) stopSelf(startId);
                return START_NOT_STICKY;
            }
            if (!AppState.detecting && !stopping) {
                startDetection(intent);
            } else if (visits == null && "geofence".equals(intent.getStringExtra(EXTRA_TRIGGER))) {
                long bId = intent.getLongExtra(EXTRA_BUILDING_ID, -1L);
                if (bId > 0 && (building == null || bId != building.id)) {
                    synchronized (queuedGeofenceBuildings) { queuedGeofenceBuildings.add(bId); }
                    Log.i(TAG, "Queued overlapping geofence ENTER for building #" + bId);
                }
            }
        } else if (ACTION_GEOFENCE_EXIT.equals(a)) {
            long bId = intent.getLongExtra(EXTRA_BUILDING_ID, -1L);
            synchronized (queuedGeofenceBuildings) { queuedGeofenceBuildings.remove(bId); }
            if (AppState.detecting && building != null && bId == building.id) {
                allowGeofenceHandoff = true;
                finishDetection("geofence_exit", false);
            }
        } else if (ACTION_STOP.equals(a)) {
            String reason = intent.getStringExtra(EXTRA_STOP_REASON);
            if (!"geofence_exit".equals(reason)) {
                explicitStop = true;
                allowGeofenceHandoff = false;
                synchronized (queuedGeofenceBuildings) { queuedGeofenceBuildings.clear(); }
            }
            finishDetection(reason == null ? "user_stop" : reason, false);
        } else if (ACTION_REFRESH_TEMPLATES.equals(a)) {
            refreshTemplatesAsync();
        }
        if (!AppState.detecting && !foregroundStarted && !stopping) stopSelf(startId);
        return START_NOT_STICKY;
    }

    private void startDetection(Intent in) {
        explicitStop = false;
        Context c = getApplicationContext();
        // 수집 또는 진단이 실행 중이면 충돌 방지를 위해 시작하지 않음
        if (AppState.collecting || com.gilteuim.logger.diag.DiagState.running) {
            AppState.detectStatusMsg = getString(R.string.detect_blocked_busy);
            stopSelf();
            return;
        }
        dao = AppDatabase.get(c).dao();
        long bId = in.getLongExtra(EXTRA_BUILDING_ID, Prefs.sp(c).getLong(Prefs.K_LAST_BUILDING, -1));
        building = bId > 0 ? dao.building(bId) : null;
        if (building == null && (visits == null || bId <= 0)) {
            List<BuildingEntity> all = dao.buildings();
            if (!all.isEmpty()) building = all.get(0);
        }
        if (building == null) {
            AppState.detectStatusMsg = getString(R.string.need_building);
            stopSelf();
            return;
        }

        trigger = in.getStringExtra(EXTRA_TRIGGER);
        if (trigger == null || trigger.isEmpty()) trigger = "manual";
        String startFloor = in.getStringExtra(EXTRA_START_FLOOR);
        if (startFloor == null) startFloor = "";

        ensureChannel();
        RideNotifier.ensureChannels(c);
        boolean locOk = DeviceInfo.hasLocationPermission(c);
        if (locOk) {
            try {
                ServiceCompat.startForeground(this, NOTIF_ID, buildNotificationBare(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
                foregroundStarted = true;
            } catch (Exception e) {
                Log.w(TAG, "location FGS start failed; falling back or prompting", e);
                foregroundStarted = false;
                if ("geofence".equals(trigger)) {
                    RideNotifier.showGeofenceStartPrompt(c, building);
                    stopSelf();
                    return;
                }
            }
        } else if ("geofence".equals(trigger)) {
            RideNotifier.showGeofenceStartPrompt(c, building);
            stopSelf();
            return;
        }

        try {
            model = ModelLoader.load(c);
        } catch (Exception e) {
            Log.e(TAG, "Model load failed", e);
            AppState.detectStatusMsg = visits != null ? "탑승 감지를 시작하지 못했어요." : "모델 로드 실패: " + e.getMessage();
            stopAll();
            return;
        }

        List<String> floorLabels = new ArrayList<>();
        for (FloorEntity fe : dao.floors(building.id)) floorLabels.add(fe.label);
        List<LobbyReIdEngine.LobbyTemplate> templates = FacilityManager.loadTemplates(dao, building.id);

        saveRaw = Prefs.detectSaveRaw(c);
        latencyUs = Prefs.latencyUs(c);
        startElapsedNs = SystemClock.elapsedRealtimeNanos();
        if (visits != null) {
            visitId = visits.begin(building.id, () -> finishDetection("geofence_exit", false));
        }
        synchronized (detectorLock) {
            detector = new RealTimeDetector(model);
            detector.setBuildingContext(building.hpaPerFloor, startFloor, floorLabels, templates);
            detector.markSessionStart(startElapsedNs);
        }
        long startWallMs = System.currentTimeMillis();
        candidateCount = 0;

        if (saveRaw) {
            String sid = UUID.randomUUID().toString();
            File base = getExternalFilesDir("sessions");
            if (base == null) base = new File(getFilesDir(), "sessions");
            File dir = new File(base, sid);
            try {
                rawFiles = new SessionFiles(dir);
                SessionEntity s = new SessionEntity();
                s.sessionId = sid;
                s.buildingId = building.id;
                s.buildingName = building.name;
                s.buildingCode = building.code != null ? building.code : SplitRole.customCode(building.id);
                // 감지 모드 세션은 연구용 정답 데이터와 구분되도록 split_role="dev" 로 기록
                s.splitRole = SplitRole.DEV;
                s.startFloor = startFloor;
                s.startLobby = "";
                s.carry = Prefs.sp(c).getString(Prefs.K_LAST_CARRY, "hand_view");
                s.folderPath = dir.getAbsolutePath();
                s.status = "recording";
                s.reducedMode = !locOk;
                s.startWallMs = startWallMs;
                s.startElapsedNs = startElapsedNs;
                s.lastFlushElapsedNs = startElapsedNs;
                rawSession = s;
                AppState.detectSessionId = sid;
                dao.insertSession(s);
            } catch (IOException e) {
                Log.w(TAG, "Raw session file open failed; continuing detection without raw recording", e);
                rawFiles = null;
                rawSession = null;
                saveRaw = false;
            }
        }

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null && Prefs.wakeLock(c)) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gilteuim:detect");
            wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
            wakeLockUsed = true;
        }

        recorder = new SensorRecorder((SensorManager) getSystemService(SENSOR_SERVICE),
                rawFiles != null ? rawFiles.sensors : null, latencyUs, false);
        recorder.sampleListener = this::onSensorSample;
        recorder.start();

        if (locOk) {
            wifi = new WifiScanner(c, rawFiles != null ? rawFiles.wifi : null,
                    rawFiles != null ? rawFiles.scans : null);
            wifi.obsListener = this::onWifiObs;
            wifi.start();
        }

        if (rawSession != null) writeDetectSessionJson("recording", null);

        stopping = false;
        AppState.detectForegroundStarted = foregroundStarted;
        AppState.detecting = true;
        AppState.detectStopping = false;
        AppState.detectBuildingId = building.id;
        AppState.detectBuildingName = building.name;
        AppState.detectTrigger = trigger;
        AppState.detectStartElapsedNs = startElapsedNs;
        AppState.detectWindows = 0;
        AppState.detectCandidates = 0;
        AppState.detectLastInferMs = 0;
        AppState.detectMaxInferMs = 0;
        AppState.detectStatusMsg = "";

        DetectTileService.requestRefresh(c);
        main.post(ticker);
        Log.i(TAG, "Detection started: building=" + building.name + " trigger=" + trigger + " saveRaw=" + saveRaw
                + " model=" + model.modelName + "(" + model.classifierType + ", dummy=" + model.isDummyModel + ")");
    }

    private void onSensorSample(int sensorIdx, long tEventNs, long tRecvNs, float v0, float v1, float v2, float v3) {
        if (stopping) return;
        RealTimeDetector.WindowResult res;
        synchronized (detectorLock) {
            if (detector == null || stopping) return;
            res = detector.onSensorSample(sensorIdx, tEventNs, tRecvNs, v0, v1, v2, v3);
            // Enqueue before the stop barrier so the tail can never overtake a completed window.
            if (res != null && res.finalizedCandidate != null) handleCandidateAsync(res.finalizedCandidate);
        }
        if (res != null) {
            if (res.inferenceMs > 500.0) {
                Log.w(TAG, String.format(Locale.US, "Slow inference: %.2f ms (budget 2000 ms)", res.inferenceMs));
            }
        }
    }

    private void onWifiObs(long tRecvNs, long tSeenUs, String apId, int rssiDbm) {
        if (stopping) return;
        synchronized (detectorLock) {
            if (detector != null) detector.onWifiObservation(tRecvNs, tSeenUs, apId, rssiDbm);
        }
    }

    private void handleCandidateAsync(RealTimeDetector.RideCandidate rc) {
        final BuildingEntity b = building;
        final String sid = rawSession != null ? rawSession.sessionId : "";
        worker.execute(() -> persistAndNotifyCandidate(b, sid, rc));
    }

    private void persistAndNotifyCandidate(BuildingEntity b, String sid, RealTimeDetector.RideCandidate rc) {
        if (b == null || dao == null) return;
        RideCandidateEntity e = new RideCandidateEntity();
        e.candidateUid = UUID.randomUUID().toString();
        e.sessionId = sid;
        e.buildingId = b.id;
        e.buildingName = b.name;
        e.predictedKind = rc.kind;
        e.confirmedKind = "";
        e.status = "pending";
        e.tStartNs = rc.tStartNs;
        e.tEndNs = rc.tEndNs;
        e.detectedWallMs = System.currentTimeMillis();
        e.confidence = Double.isFinite(rc.confidence) ? rc.confidence : 0.0;
        e.fromFloor = rc.fromFloor;
        e.toFloor = rc.toFloor;
        e.deltaFloors = rc.deltaFloors;
        e.direction = rc.direction;
        e.lobbyName = rc.lobbyName;
        e.isNewLobby = rc.isNewLobby;
        e.matchedFacilityId = rc.matchedFacilityId;
        e.apIdsCsv = FacilityManager.joinCsv(rc.freshTopAps);
        e.magMedian = FacilityManager.finiteOrNull(rc.magMedian);
        e.magIqr = FacilityManager.finiteOrNull(rc.magIqr);
        e.deltaPressureHpa = FacilityManager.finiteOrNull(rc.deltaPressureHpa);
        e.notificationId = visitId;
        e.id = dao.insertCandidate(e);
        if (visits == null) {
            e.notificationId = RideNotifier.notificationIdFor(e.id);
            dao.updateCandidate(e);
        }

        candidateCount++;
        AppState.detectCandidates = candidateCount;
        Log.i(TAG, String.format(Locale.US,
                "RideCandidate #%d: kind=%s conf=%.2f floors=%s->%s (d=%d) lobby=%s new=%b aps=%d",
                e.id, e.predictedKind, e.confidence, e.fromFloor, e.toFloor,
                e.deltaFloors, e.lobbyName, e.isNewLobby, rc.freshTopAps.size()));
        if (visits == null) RideNotifier.showRideConfirmation(getApplicationContext(), e);
    }

    private void refreshTemplatesAsync() {
        final BuildingEntity b = building;
        if (b == null || dao == null) return;
        worker.execute(() -> {
            List<String> floorLabels = new ArrayList<>();
            for (FloorEntity fe : dao.floors(b.id)) floorLabels.add(fe.label);
            BuildingEntity freshB = dao.building(b.id);
            double hpa = freshB != null ? freshB.hpaPerFloor : b.hpaPerFloor;
            List<LobbyReIdEngine.LobbyTemplate> tmpls = FacilityManager.loadTemplates(dao, b.id);
            synchronized (detectorLock) {
                if (detector != null) {
                    detector.updateBuildingTemplates(hpa, floorLabels, tmpls);
                }
            }
        });
    }

    private synchronized void finishDetection(String reason, boolean sync) {
        if (!AppState.detecting || stopping) return;
        synchronized (detectorLock) { stopping = true; }
        AppState.detectStopping = true;
        Runnable work = () -> {
            doFinish(reason);
            main.post(this::stopAll);
        };
        if (sync && visits == null) work.run();
        else worker.execute(work);
    }

    private void doFinish(String reason) {
        if (wifi != null) runOnMainAndWait(() -> wifi.stop());
        if (recorder != null) recorder.stop();

        long endNs = SystemClock.elapsedRealtimeNanos();
        RealTimeDetector.RideCandidate tail = null;
        synchronized (detectorLock) {
            if (detector != null) tail = visits == null ? detector.flush() : detector.flush(endNs);
        }
        if (tail != null) {
            persistAndNotifyCandidate(building, rawSession != null ? rawSession.sessionId : "", tail);
        }

        if (rawFiles != null && rawSession != null) {
            rawFiles.flushAll();
            rawFiles.closeAll();
            rawSession.endElapsedNs = endNs;
            rawSession.lastFlushElapsedNs = endNs;
            boolean failed = (recorder != null && recorder.writeError != null)
                    || (wifi != null && wifi.writeFailed);
            rawSession.status = failed ? "aborted" : "completed";
            if (recorder != null) {
                long[] r = recorder.rows;
                rawSession.accRows = r[0]; rawSession.gyrRows = r[1]; rawSession.magRows = r[2];
                rawSession.grvRows = r[3]; rawSession.prsRows = r[4];
                rawSession.gapOver500msCount = recorder.totalGaps();
                rawSession.maxGapMs = (long) recorder.maxGapMs();
            }
            rawSession.wifiRows = wifi == null ? 0 : wifi.wifiRows;
            rawSession.scanRows = wifi == null ? 0 : wifi.scanRecords;
            String terminalStatus = rawSession.status;
            // 알림 확인 쓰기와 같은 잠금 안에서 최신 Room 이벤트 스냅샷을 직렬화해 events.csv 에 쓴다.
            boolean eventsOk = FacilityManager.writeSessionEventsLocked(getApplicationContext(), rawSession.sessionId);
            boolean jsonOk = writeDetectSessionJson(terminalStatus, reason);
            if (!eventsOk || !jsonOk) {
                // 필수 파일 저장 실패 시 완료 상태를 확정하지 않고 recording 으로 남겨 다음 실행 때 복구가 재시도되도록 한다.
                rawSession.status = "recording";
                dao.updateSession(rawSession);
            } else {
                rawSession.status = terminalStatus;
                dao.updateSession(rawSession);
            }
        }
        Log.i(TAG, String.format(Locale.US,
                "Detection stopped: reason=%s wins=%d candidates=%d maxInfer=%.2fms",
                reason, AppState.detectWindows, candidateCount, AppState.detectMaxInferMs));
    }

    private void stopAll() {
        main.removeCallbacks(ticker);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        AppState.detecting = false;
        AppState.detectForegroundStarted = false;
        AppState.detectStopping = false;
        AppState.detectSessionId = null;
        stopping = false;
        rawSession = null;
        rawFiles = null;
        synchronized (detectorLock) { detector = null; }

        if (visits != null && visitId != 0) {
            Intent next = visits.sessionFinished(visitId, explicitStop);
            visitId = 0;
            recorder = null;
            wifi = null;
            if (next != null && !worker.isShutdown()) {
                startDetection(next);
                return;
            }
        }

        long nextBldgId = -1L;
        if (allowGeofenceHandoff) {
            allowGeofenceHandoff = false;
            synchronized (queuedGeofenceBuildings) {
                java.util.Iterator<Long> it = queuedGeofenceBuildings.iterator();
                while (it.hasNext()) {
                    long candId = it.next();
                    it.remove();
                    BuildingEntity b = dao != null ? dao.building(candId) : null;
                    if (b != null && b.geofenceEnabled) {
                        nextBldgId = candId;
                        break;
                    }
                }
            }
        }
        if (nextBldgId > 0) {
            Log.i(TAG, "Handing off detection to overlapping entered building #" + nextBldgId);
            Intent next = new Intent(this, DetectionService.class)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_BUILDING_ID, nextBldgId)
                    .putExtra(EXTRA_TRIGGER, "geofence");
            startDetection(next);
            return;
        }

        if (foregroundStarted) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        foregroundStarted = false;
        DetectTileService.requestRefresh(getApplicationContext());
        stopSelf();
    }

    @Override public void onDestroy() {
        if (AppState.detecting && !stopping) {
            try { finishDetection("destroyed", true); } catch (Throwable ignored) { }
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        worker.shutdown();
        super.onDestroy();
    }

    private void runOnMainAndWait(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) { r.run(); return; }
        CountDownLatch l = new CountDownLatch(1);
        main.post(() -> { try { r.run(); } finally { l.countDown(); } });
        boolean interrupted = false;
        while (true) {
            try { l.await(); break; } catch (InterruptedException e) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void ensureChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL, getString(R.string.channel_detect), NotificationManager.IMPORTANCE_LOW));
        }
    }

    private Notification buildNotificationBare() {
        return baseNotif(getString(R.string.detect_notif_starting)).build();
    }

    private Notification buildNotification() {
        long sec = Math.max(0L, (SystemClock.elapsedRealtimeNanos() - startElapsedNs) / 1_000_000_000L);
        String t = String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60);
        String bName = building == null ? "" : building.name;
        String text = visits != null ? getString(R.string.visit_elapsed, t, candidateCount)
                : getString(R.string.detect_notif_text, bName, t, candidateCount, AppState.detectLastInferMs);
        return baseNotif(text).build();
    }

    private NotificationCompat.Builder baseNotif(String text) {
        Intent target = RideNotifier.destination(this, building == null ? -1 : building.id, HomeActivity.class);
        PendingIntent open = PendingIntent.getActivity(this, 10, target,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent stop = new Intent(this, DetectionService.class).setAction(ACTION_STOP)
                .putExtra(EXTRA_STOP_REASON, "notif_stop");
        PendingIntent stopPi = PendingIntent.getService(this, 11, stop,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_collect)
                .setContentTitle("debug".equals(BuildConfig.BUILD_TYPE) && building != null
                        ? building.name + "에서 탑승 감지 중" : getString(R.string.detect_notif_title))
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(open)
                .addAction(0, getString(R.string.detect_stop), stopPi);
    }

    private boolean writeDetectSessionJson(String status, @Nullable String stopReason) {
        if (rawSession == null || rawFiles == null) return false;
        try {
            Context c = getApplicationContext();
            JSONObject o = new JSONObject();
            o.put("schema_version", 1);
            o.put("session_mode", "detect");
            o.put("detect_trigger", trigger);
            if (stopReason != null) o.put("stop_reason", stopReason);
            if (model != null) {
                o.put("model_name", model.modelName);
                o.put("model_classifier_type", model.classifierType);
                o.put("model_freeze_hash", model.freezeHash);
                o.put("model_is_dummy", model.isDummyModel);
            }
            o.put("inference_windows", AppState.detectWindows);
            o.put("max_inference_ms", AppState.detectMaxInferMs);
            o.put("session_id", rawSession.sessionId);
            o.put("building_id", rawSession.buildingCode);
            o.put("building_row_id", rawSession.buildingId);
            o.put("split_role", rawSession.splitRole);
            o.put("building_name", rawSession.buildingName);
            o.put("start_floor", rawSession.startFloor);
            o.put("start_lobby", rawSession.startLobby);
            o.put("carry", rawSession.carry);
            o.put("start_kst", TimeConv.kst(rawSession.startWallMs));
            o.put("start_wall_ms", rawSession.startWallMs);
            o.put("start_elapsed_ns", rawSession.startElapsedNs);
            o.put("end_elapsed_ns", rawSession.endElapsedNs == 0 ? JSONObject.NULL : rawSession.endElapsedNs);
            o.put("end_status", status);
            o.put("device", DeviceInfo.device(c));
            o.put("wake_lock_used", wakeLockUsed);
            o.put("foreground_service", foregroundStarted);
            o.put("reduced_mode_no_wifi", rawSession.reducedMode);
            o.put("permissions", DeviceInfo.permissions(c));
            o.put("max_report_latency_us", latencyUs);
            JSONArray sensors = new JSONArray();
            SensorManager sm = (SensorManager) getSystemService(SENSOR_SERVICE);
            for (int i = 0; i < SensorRecorder.TYPES.length; i++) {
                JSONObject so = DeviceInfo.sensorProps(sm, SensorRecorder.TYPES[i], SensorRecorder.NAMES[i]);
                so.put("requested_period_us", SensorRecorder.PERIOD_US[i]);
                so.put("max_report_latency_us", latencyUs);
                so.put("register_ok", recorder != null && recorder.available[i]);
                sensors.put(so);
            }
            o.put("sensors", sensors);
            o.put("sync_beeps", new JSONArray());
            long totalSensors = rawSession.accRows + rawSession.gyrRows + rawSession.magRows + rawSession.grvRows + rawSession.prsRows;
            o.put("rows", new JSONObject().put("sensors", totalSensors)
                    .put("wifi", rawSession.wifiRows).put("scans", rawSession.scanRows));
            o.put("gap_over_500ms_count", rawSession.gapOver500msCount);
            o.put("max_gap_ms", rawSession.maxGapMs);

            File f = new File(rawFiles.dir, "session.json");
            File tmp = new File(rawFiles.dir, "session.json.tmp");
            try (OutputStreamWriter w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
                w.write(o.toString(2));
            }
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (JSONException | IOException e) {
            Log.w(TAG, "session.json write failed", e);
            return false;
        }
    }
}
