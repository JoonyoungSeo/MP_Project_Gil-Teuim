package com.gilteuim.logger.collect;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

import com.gilteuim.logger.R;
import com.gilteuim.logger.core.EventRevisions;
import com.gilteuim.logger.core.RecoverUtil;
import com.gilteuim.logger.core.LabelTiming;
import com.gilteuim.logger.core.TimeConv;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.EventEntity;
import com.gilteuim.logger.data.SessionEntity;
import com.gilteuim.logger.ui.CollectActivity;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 수집 세션 FGS(location). 위치 권한이 없으면 FGS 없이 화면 켠 축소 모드로 IMU+기압만 수집. */
public class CollectionService extends Service {
    public static final String ACTION_START = "com.gilteuim.logger.START";
    public static final String ACTION_STOP = "com.gilteuim.logger.STOP";
    public static final String ACTION_MARK_START = "com.gilteuim.logger.MARK_START";
    public static final String ACTION_LOBBY_MARK = "com.gilteuim.logger.LOBBY_MARK";
    public static final String ACTION_UNDO_MARK = "com.gilteuim.logger.UNDO_MARK";
    public static final String ACTION_MARK_END = "com.gilteuim.logger.MARK_END";
    public static final String EXTRA_BUILDING_ID = "building_id";
    public static final String EXTRA_BUILDING_CODE = "building_code";
    public static final String EXTRA_SPLIT_ROLE = "split_role";
    public static final String EXTRA_BUILDING_NAME = "building_name";
    public static final String EXTRA_FLOOR = "floor";
    public static final String EXTRA_LOBBY = "lobby";
    public static final String EXTRA_CARRY = "carry";
    public static final String EXTRA_REDUCED = "reduced";
    public static final String EXTRA_KIND = "kind";
    public static final String EXTRA_T_NS = "t_ns";
    public static final String EXTRA_SESSION = "mark_session";
    public static final String EXTRA_VERSION = "mark_version";
    static final String CHANNEL = "collect";
    static final int NOTIF_ID = 1001;
    private static final long WAKELOCK_TIMEOUT_MS = 120L * 60_000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private AppDao dao;
    private SessionEntity session;
    private SessionFiles files;
    private SensorRecorder recorder;
    private WifiScanner wifi;
    private PowerManager.WakeLock wakeLock;
    private boolean foregroundStarted;
    private boolean wakeLockUsed;
    private boolean stopping;
    private String writeError;
    private long latencyUs;
    private EventEntity openEvent;
    private JSONArray labelTimings = new JSONArray(); // jsonLock 보호, 완료된 보정 이력만 기록
    /** 이 세션에서 버튼으로 만든 마킹(최신이 마지막). 되돌리기는 여기서 하나씩 꺼낸다. */
    private final java.util.ArrayList<EventEntity> markStack = new java.util.ArrayList<>();
    private final Runnable ticker = new Runnable() {
        private int n = 0;
        @Override public void run() {
            if (session == null || stopping) return;
            updateState();
            if (foregroundStarted) {
                ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTIF_ID, buildNotification());
            }
            if (++n % 10 == 0) dao.touch(session.sessionId, SystemClock.elapsedRealtimeNanos());
            main.postDelayed(this, 1000);
        }
    };

    @Nullable @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (ACTION_START.equals(a)) {
            if (session == null) startSession(intent);
        } else if (ACTION_STOP.equals(a)) {
            finishSession("completed", false);
        } else if ((ACTION_MARK_START.equals(a) || ACTION_MARK_END.equals(a) || ACTION_UNDO_MARK.equals(a))
                && (session == null || !session.sessionId.equals(intent.getStringExtra(EXTRA_SESSION))
                || AppState.marksVersion != intent.getIntExtra(EXTRA_VERSION, -1))) {
            // 이전 세션 또는 같은 화면에서 중복 전송된 요청은 다음 마킹에 적용하지 않는다.
        } else if (ACTION_MARK_START.equals(a)) {
            markStart(intent.getStringExtra(EXTRA_KIND), intent.getLongExtra(EXTRA_T_NS, SystemClock.elapsedRealtimeNanos()));
        } else if (ACTION_LOBBY_MARK.equals(a)) {
            if (stopping) return START_NOT_STICKY; // 종료가 수락된 뒤에는 어떤 마킹도 받지 않는다
            // 스캔 요청 전용: events.csv 라벨에는 영향 없음
            AppState.lobbyMarkCount++;
            AppState.lobbyMarkMsg = wifi == null ? "reduced_mode_no_wifi" : wifi.requestLobbyMark();
        } else if (ACTION_UNDO_MARK.equals(a)) {
            undoLastMark(SystemClock.elapsedRealtimeNanos());
        } else if (ACTION_MARK_END.equals(a)) {
            markEnd(intent.getLongExtra(EXTRA_T_NS, SystemClock.elapsedRealtimeNanos()));
        }
        if (session == null && !foregroundStarted) stopSelf(startId);
        return START_NOT_STICKY;
    }

    // ---- 시작 ----
    private void startSession(Intent in) {
        Context c = getApplicationContext();
        // 실시간 감지 또는 진단이 실행 중이면 이중 센서·Wi-Fi 세션을 열지 않는다(권한 대화상자 중 지오펜스 진입 경쟁 방지).
        if (AppState.detecting || AppState.detectStopping || com.gilteuim.logger.diag.DiagState.running) {
            AppState.errorMsg = getString(R.string.detect_blocked_collect);
            boolean locOkBusy = DeviceInfo.hasLocationPermission(c) && !in.getBooleanExtra(EXTRA_REDUCED, false);
            if (locOkBusy) {
                try {
                    ensureChannel();
                    ServiceCompat.startForeground(this, NOTIF_ID, buildNotificationBare(),
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
                } catch (Exception ignored) { }
            }
            stopSelf();
            return;
        }
        dao = AppDatabase.get(c).dao();
        // 사용자가 "Wi-Fi 없이 계속"을 고른 경우(EXTRA_REDUCED)에도 FGS·Wi-Fi 없이 축소 모드로 진행
        boolean locOk = DeviceInfo.hasLocationPermission(c) && !in.getBooleanExtra(EXTRA_REDUCED, false);
        AppState.stopping = false;
        ensureChannel();
        if (locOk) {
            // startForegroundService 직후 즉시 startForeground
            try {
                ServiceCompat.startForeground(this, NOTIF_ID, buildNotificationBare(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
                foregroundStarted = true;
            } catch (Exception e) {
                foregroundStarted = false; // 축소 모드로 진행
                locOk = false;
            }
        }
        String id = UUID.randomUUID().toString();
        File base = getExternalFilesDir("sessions");
        if (base == null) base = new File(getFilesDir(), "sessions");
        File dir = new File(base, id);
        SessionEntity s = new SessionEntity();
        s.sessionId = id;
        s.buildingId = in.getLongExtra(EXTRA_BUILDING_ID, 0);
        s.buildingName = in.getStringExtra(EXTRA_BUILDING_NAME);
        s.buildingCode = in.getStringExtra(EXTRA_BUILDING_CODE);
        s.splitRole = in.getStringExtra(EXTRA_SPLIT_ROLE);
        s.startFloor = in.getStringExtra(EXTRA_FLOOR);
        s.startLobby = in.getStringExtra(EXTRA_LOBBY);
        s.carry = in.getStringExtra(EXTRA_CARRY);
        s.folderPath = dir.getAbsolutePath();
        s.status = "recording";
        s.reducedMode = !locOk;
        try {
            files = new SessionFiles(dir);
        } catch (IOException e) {
            stopAll();
            return;
        }
        latencyUs = Prefs.latencyUs(c);
        s.startWallMs = System.currentTimeMillis();
        s.startElapsedNs = SystemClock.elapsedRealtimeNanos();
        s.lastFlushElapsedNs = s.startElapsedNs;
        session = s;
        AppState.labelDelay = AppState.labelTrim = 0;
        AppState.markBlockedUntilNs = 0;
        AppState.openTiming = null;
        AppState.openEventKind = null;
        labelTimings = new JSONArray();
        AppState.sessionId = id; // 복구 스레드가 이 세션을 aborted 로 오인하지 않도록 DB 삽입 전에 공개
        dao.insertSession(s);

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (Prefs.wakeLock(c)) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gilteuim:collect");
            wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
            wakeLockUsed = true;
        }

        recorder = new SensorRecorder((SensorManager) getSystemService(SENSOR_SERVICE), files.sensors, latencyUs, false);
        recorder.errorHook = () -> main.post(this::onWriteFailure);
        recorder.start();
        if (locOk) {
            wifi = new WifiScanner(c, files.wifi, files.scans);
            wifi.errorHook = () -> main.post(this::onWriteFailure);
            wifi.start();
        }
        writeSessionJson("recording");
        AppState.collecting = true;
        AppState.sessionId = id;
        AppState.startElapsedNs = s.startElapsedNs;
        AppState.sessionBuildingCode = s.buildingCode;
        AppState.sessionCarry = s.carry;
        AppState.undoKind = null;
        AppState.marksVersion++;
        AppState.reduced = !locOk;
        if (!foregroundStarted && !locOk) {
            // 축소 모드: FGS 없음. 알림 없이 화면 켠 상태에서 수집.
        }
        main.post(ticker);
        if (Prefs.beep(c)) {
            worker.execute(() -> {
                try { Thread.sleep(2500); } catch (InterruptedException ignored) { }
                if (stopping || session == null) return;
                long ns = SyncBeep.play();
                session.syncStartNs = ns;
                dao.updateSession(session);
                refreshRecordingJson(); // 이후 프로세스가 죽어도 복구본에 동기음 시각이 남도록
            });
        }
    }

    // ---- 마킹 ----
    private synchronized void markStart(String kind, long tNs) {
        if (session == null || stopping || openEvent != null || kind == null) return;
        if (tNs < session.startElapsedNs || tNs < AppState.markBlockedUntilNs) return;
        LabelTiming timing = new LabelTiming(tNs, AppState.labelDelay, AppState.labelTrim);
        EventEntity e = new EventEntity();
        e.eventId = UUID.randomUUID().toString();
        e.sessionId = session.sessionId;
        e.revision = 1;
        e.kind = kind;
        e.tStartNs = timing.startNs;
        e.tEndNs = -1;
        e.carry = session.carry == null ? "" : session.carry;
        e.source = "button";
        // 보정 중에는 미래 시각이나 미완성 행을 Room에 남기지 않는다(강제 종료 복구 포함).
        if (!timing.adjusted()) e.rowId = dao.insertEvent(e);
        openEvent = e;
        markStack.add(e);
        AppState.openTiming = timing;
        AppState.openEventKind = kind;
        AppState.undoKind = kind;
        AppState.marksVersion++;
        if (wifi != null) wifi.requestIfStale();
    }

    private synchronized void markEnd(long tNs) {
        if (session == null || stopping || openEvent == null) return;
        LabelTiming timing = AppState.openTiming;
        if (!timing.canEnd(tNs)) return;
        openEvent.tEndNs = timing.endNs(tNs);
        if (timing.adjusted()) {
            openEvent.rowId = dao.insertEvent(openEvent);
            synchronized (jsonLock) {
                try {
                    labelTimings.put(new JSONObject().put("event_id", openEvent.eventId)
                            .put("revision", openEvent.revision)
                            .put("start_button_ns", timing.pressedNs).put("end_button_ns", tNs)
                            .put("delay_s", timing.delay).put("trim_s", timing.trim));
                } catch (JSONException impossible) {
                    throw new IllegalStateException(impossible);
                }
            }
            worker.execute(this::refreshRecordingJson);
        } else {
            dao.updateEvent(openEvent);
        }
        clearOpen(tNs);
        AppState.marksVersion++;
    }

    private void clearOpen(long nowNs) {
        openEvent = null;
        AppState.openEventKind = null;
        AppState.openTiming = null;
        AppState.markBlockedUntilNs = nowNs + LabelTiming.GUARD_NS;
    }

    /**
     * 직전 마킹 되돌리기. 원본 행은 지우지 않고 revision+1 의 kind=deleted 표식 행을 추가한다
     * (events.csv 포맷·revision 규칙 불변; 진행 중이던 이벤트도 같은 방식으로 취소).
     */
    private synchronized void undoLastMark(long nowNs) {
        if (session == null || stopping || markStack.isEmpty()) return;
        EventEntity last = markStack.remove(markStack.size() - 1);
        if (last != openEvent || !AppState.openTiming.adjusted()) {
            dao.insertEvent(last.tombstone(nowNs));
        }
        clearOpen(nowNs);
        AppState.undoKind = markStack.isEmpty() ? null : markStack.get(markStack.size() - 1).kind;
        AppState.marksVersion++;
    }

    // ---- 쓰기 실패 ----
    private void onWriteFailure() {
        if (session == null || stopping) return;
        postWriteAlert();
        finishSession("aborted", false); // 전체 CSV 재집계가 메인 스레드를 막지 않도록 작업 스레드에서 마무리
    }

    private volatile boolean alertPosted;

    private void postWriteAlert() {
        if (alertPosted) return;
        alertPosted = true;
        AppState.errorMsg = getString(R.string.write_failed_msg);
        NotificationChannel ch = new NotificationChannel("alert", getString(R.string.channel_alert), NotificationManager.IMPORTANCE_HIGH);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(ch);
        nm.notify(1003, new NotificationCompat.Builder(this, "alert").setSmallIcon(R.drawable.ic_stat_collect)
                .setContentTitle(getString(R.string.write_failed_title)).setContentText(getString(R.string.write_failed_msg))
                .setAutoCancel(true).build());
    }

    /** 메인 스레드에서 실행하고 끝날 때까지 기다린다(이미 메인이면 바로 실행). */
    private void runOnMainAndWait(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) { r.run(); return; }
        final java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
        main.post(() -> { try { r.run(); } finally { l.countDown(); } });
        // 타임아웃 없이 완료까지 기다린다: 시간 초과가 "파일을 닫아도 된다"는 허가가 되면 pending 스캔 행이 유실된다.
        // (메인 스레드는 작업 스레드를 기다리지 않으므로 교착 위험 없음)
        boolean interrupted = false;
        while (true) {
            try { l.await(); break; } catch (InterruptedException e) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    // ---- 종료 ----
    /** @param sync true 면 호출 스레드에서 바로 마무리(onDestroy 전용), false 면 작업 스레드에서 마무리 */
    private synchronized void finishSession(String status, boolean sync) {
        if (session == null || stopping) return;
        stopping = true;
        AppState.stopping = true; // UI 가 종료 중 컨트롤을 비활성화
        final String st = status;
        final SessionEntity s = session;
        Runnable work = () -> {
            if (!sync && "completed".equals(st) && Prefs.beep(getApplicationContext())) {
                s.syncEndNs = SyncBeep.play();
                try { Thread.sleep(300); } catch (InterruptedException ignored) { }
            }
            doFinish(st);
            main.post(this::stopAll);
        };
        if (sync) work.run(); else worker.execute(work);
    }

    private void doFinish(String status) {
        long end = SystemClock.elapsedRealtimeNanos();
        // 파일을 닫기 전에 스캐너를 소유 스레드(main)에서 먼저 정지해, 진행 중 스캔의 aborted_at_stop 행이 유실되지 않게 한다.
        if (wifi != null) runOnMainAndWait(() -> wifi.stop());
        recorder.stop();
        synchronized (this) {
            if (openEvent != null) {
                // 0/0은 기존 자동 종료 유지. 보정 라벨은 끝 버튼이 없으면 취소한다.
                if (!AppState.openTiming.adjusted()) {
                    openEvent.tEndNs = end;
                    dao.updateEvent(openEvent);
                }
                openEvent = null;
            }
        }
        files.flushAll();
        files.closeAll();
        session.endElapsedNs = end;
        session.lastFlushElapsedNs = end;
        boolean failed = recorder.writeError != null || (wifi != null && wifi.writeFailed);
        if (failed) {
            status = "aborted";
            postWriteAlert(); // 정지 중 처음 드러난 쓰기 실패도 사용자에게 한 번 알린다(hook 은 stopping 이라 무시됨)
        }
        session.status = status;
        if (failed) {
            // 쓰기 실패: 콜백 수가 아니라 실제로 남은 파일 내용으로 행 수를 다시 센다.
            countRows(session);
            writeError = recorder.writeError != null ? String.valueOf(recorder.writeError.getMessage()) : "wifi/scans write failed";
        } else {
            long[] r = recorder.rows;
            session.accRows = r[0]; session.gyrRows = r[1]; session.magRows = r[2];
            session.grvRows = r[3]; session.prsRows = r[4];
            session.wifiRows = wifi == null ? 0 : wifi.wifiRows;
            session.scanRows = wifi == null ? 0 : wifi.scanRecords;
            session.gapOver500msCount = recorder.totalGaps();
            session.maxGapMs = (long) recorder.maxGapMs();
        }
        // 필수 파일(events.csv, session.json)을 모두 성공적으로 쓴 경우에만 completed 를 확정한다.
        boolean eventsOk = true;
        try {
            SessionFiles.writeEventsLocked(files.dir, () -> dao.events(session.sessionId));
        } catch (IOException e) {
            eventsOk = false;
            if (writeError == null) writeError = "events.csv: " + e.getMessage();
        }
        boolean jsonOk = writeSessionJson(status);
        if (!jsonOk && writeError == null) writeError = "session.json write failed";
        if (!eventsOk || !jsonOk) {
            // 필수 파일을 만들지 못했으면 종료 상태를 확정(commit)하지 않는다. Room 에는 recording 으로 남겨
            // 다음 실행 때 복구를 다시 시도하게 하고(내보내기·삭제는 recording 이라 막힘), 사용자에게 알린다.
            session.status = "recording";
            postWriteAlert();
            dao.updateSession(session);
            return;
        }
        dao.updateSession(session);
    }

    private void stopAll() {
        main.removeCallbacks(ticker);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        AppState.collecting = false;
        AppState.stopping = false;
        AppState.sessionId = null;
        AppState.openEventKind = null;
        AppState.openTiming = null;
        AppState.undoKind = null;
        AppState.sessionBuildingCode = null;
        AppState.sessionCarry = null;
        markStack.clear();
        session = null;
        if (foregroundStarted) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        foregroundStarted = false;
        stopSelf();
    }

    @Override public void onDestroy() {
        if (session != null && !stopping) {
            try { stopping = false; finishSession("aborted", true); } catch (Throwable ignored) { }
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        worker.shutdown();
        super.onDestroy();
    }

    // ---- 상태/알림 ----
    private void updateState() {
        AppState.rowsTotal = recorder.totalRows();
        AppState.wifiRows = wifi == null ? 0 : wifi.wifiRows;
        AppState.scanCount = wifi == null ? 0 : wifi.scanRecords;
        AppState.gapCount = recorder.totalGaps();
    }

    private void ensureChannel() {
        NotificationChannel ch = new NotificationChannel(CHANNEL, getString(R.string.channel_collect), NotificationManager.IMPORTANCE_LOW);
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
    }

    private Notification buildNotificationBare() {
        return base(getString(R.string.notif_starting)).build();
    }

    private Notification buildNotification() {
        long sec = (SystemClock.elapsedRealtimeNanos() - session.startElapsedNs) / 1_000_000_000L;
        String t = String.format("%02d:%02d:%02d", sec / 3600, (sec / 60) % 60, sec % 60);
        return base(getString(R.string.notif_text, t, recorder.totalRows())).build();
    }

    private NotificationCompat.Builder base(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, CollectActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent stop = new Intent(this, CollectionService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_collect)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(open)
                .addAction(0, getString(R.string.notif_stop), stopPi);
    }

    // ---- session.json ----
    private final Object jsonLock = new Object();

    /** 비콘 시각 갱신용: 마무리가 시작된 뒤에는 쓰지 않는다(최종 JSON 을 덮어쓰지 않도록 잠금 안에서 확인). */
    private void refreshRecordingJson() {
        synchronized (jsonLock) {
            if (!stopping && session != null) writeSessionJson("recording");
        }
    }

    /** session.json 을 임시 파일로 쓴 뒤 원자적으로 교체. 성공 여부를 반환한다. */
    private boolean writeSessionJson(String status) {
        synchronized (jsonLock) {
        try {
            Context c = getApplicationContext();
            JSONObject o = new JSONObject();
            o.put("schema_version", 1);
            o.put("session_id", session.sessionId);
            o.put("building_id", session.buildingCode == null ? com.gilteuim.logger.core.SplitRole.customCode(session.buildingId) : session.buildingCode);
            o.put("building_row_id", session.buildingId);
            o.put("split_role", session.splitRole == null ? com.gilteuim.logger.core.SplitRole.TRAIN : session.splitRole);
            o.put("building_name", session.buildingName);
            o.put("start_floor", session.startFloor);
            o.put("start_lobby", session.startLobby);
            o.put("carry", session.carry);
            o.put("start_kst", TimeConv.kst(session.startWallMs));
            o.put("start_wall_ms", session.startWallMs);
            o.put("start_elapsed_ns", session.startElapsedNs);
            o.put("end_elapsed_ns", session.endElapsedNs == 0 ? JSONObject.NULL : session.endElapsedNs);
            o.put("end_status", status);
            o.put("device", DeviceInfo.device(c));
            o.put("wake_lock_used", wakeLockUsed);
            o.put("foreground_service", foregroundStarted);
            o.put("reduced_mode_no_wifi", session.reducedMode);
            o.put("permissions", DeviceInfo.permissions(c));
            o.put("max_report_latency_us", latencyUs);
            JSONArray sensors = new JSONArray();
            SensorManager sm = (SensorManager) getSystemService(SENSOR_SERVICE);
            for (int i = 0; i < SensorRecorder.TYPES.length; i++) {
                JSONObject so = DeviceInfo.sensorProps(sm, SensorRecorder.TYPES[i], SensorRecorder.NAMES[i]);
                so.put("requested_period_us", SensorRecorder.PERIOD_US[i]);
                so.put("max_report_latency_us", latencyUs);
                so.put("register_ok", recorder != null && recorder.available[i]);
                if (recorder != null && session.endElapsedNs != 0) so.put("rows", sessionRows()[i]);
                sensors.put(so);
            }
            o.put("sensors", sensors);
            JSONArray beeps = new JSONArray();
            if (session.syncStartNs != 0) beeps.put(new JSONObject().put("kind", "start").put("t_elapsed_ns", session.syncStartNs));
            if (session.syncEndNs != 0) beeps.put(new JSONObject().put("kind", "end").put("t_elapsed_ns", session.syncEndNs));
            o.put("sync_beeps", beeps);
            o.put("sync_beep_note", "t_elapsed_ns 는 AudioTrack.play() 직전 시각. 출력 지연(수십 ms)은 uncertainty 에 반영할 것.");
            if (labelTimings.length() > 0) o.put("label_timings", labelTimings);
            o.put("label_input_time_note", "라벨 입력(버튼) 시각은 분석 특징에서 제외한다.");
            long[] sr = sessionRows();
            o.put("rows", new JSONObject().put("sensors", sr[0] + sr[1] + sr[2] + sr[3] + sr[4])
                    .put("wifi", session.wifiRows).put("scans", session.scanRows));
            o.put("gap_over_500ms_count", session.endElapsedNs != 0 ? session.gapOver500msCount : (recorder == null ? 0 : recorder.totalGaps()));
            o.put("max_gap_ms", session.endElapsedNs != 0 ? session.maxGapMs : (recorder == null ? 0 : recorder.maxGapMs()));
            if (writeError != null) o.put("write_error", writeError);
            File f = new File(files.dir, "session.json");
            File tmp = new File(files.dir, "session.json.tmp");
            try (java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(tmp), java.nio.charset.StandardCharsets.UTF_8)) {
                w.write(o.toString(2));
            }
            java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (JSONException | IOException e) {
            return false;
        }
        }
    }

    private long[] sessionRows() {
        return new long[]{session.accRows, session.gyrRows, session.magRows, session.grvRows, session.prsRows};
    }

    /** 앱 시작 시 호출: 서비스가 없는데 recording 인 세션 → aborted 처리 + 파일 정리. */
    /** 프로세스 전체에서 복구를 직렬화한다(Home 재생성 등으로 두 번째 복구 스레드가 동시에 같은 세션을 처리하지 않도록). */
    private static final Object RECOVERY_LOCK = new Object();

    /**
     * 서비스가 없는데 recording 인 세션을 복구한다. 필수 파일(events.csv, session.json)을 모두 쓴 뒤에만
     * Room 에 aborted 를 확정하므로, 중간에 죽거나 저장 공간이 부족해도 다음 실행 때 다시 복구된다.
     */
    public static void recoverAborted(Context c) {
        synchronized (RECOVERY_LOCK) {
            // 이전 알림 확인 시 events.csv 재쓰기에 실패한 세션이 있으면 우선 동기화
            com.gilteuim.logger.detect.FacilityManager.flushDirtySessionEvents(c);
            if (AppState.collecting) return;
            AppDao dao = AppDatabase.get(c).dao();
            for (SessionEntity s : dao.recordingSessions()) {
                // 백그라운드 복구 중 새 수집·감지 세션이 시작됐을 수 있으므로 살아 있는 세션은 건드리지 않는다(시작 직후 구간 포함)
                if (AppState.collecting || s.sessionId.equals(AppState.sessionId)
                        || s.sessionId.equals(AppState.detectSessionId)) continue;
                File dir = new File(s.folderPath);
                if (!dir.isDirectory()) { // 폴더가 사라진 세션: 복구할 것이 없으므로 aborted 로 확정(삭제 가능하게)
                    s.status = "aborted";
                    dao.updateSession(s);
                    continue;
                }
                // 남아 있는 데이터에서 종료 시각 복구: 하트비트·센서/Wi-Fi/스캔 마지막 시각·이벤트 시각 중 가장 늦은 값
                long maxSensor = countRows(s);
                List<EventEntity> evs = dao.events(s.sessionId);
                long maxEv = 0;
                for (EventEntity e : evs) {
                    maxEv = Math.max(maxEv, e.tStartNs);
                    if (e.tEndNs > 0) maxEv = Math.max(maxEv, e.tEndNs);
                }
                long end = RecoverUtil.endNs(s.startElapsedNs, s.lastFlushElapsedNs, maxSensor, maxEv);
                for (EventEntity e : evs) {
                    if (e.tEndNs < 0) { // 진행 중이던 이벤트는 복구한 종료 시각에서 닫는다(멱등)
                        e.tEndNs = Math.max(end, e.tStartNs);
                        dao.updateEvent(e);
                    }
                }
                try {
                    SessionFiles.writeEventsLocked(dir, () -> dao.events(s.sessionId));
                    patchRecoveredJson(new File(dir, "session.json"), s, end);
                } catch (Exception e) {
                    continue; // 상태를 바꾸지 않는다 → 다음 실행 때 재시도
                }
                s.endElapsedNs = end;
                s.status = "aborted";
                dao.updateSession(s);
            }
        }
    }

    /** session.json 을 임시 파일 → 원자적 교체로 갱신. 없거나 깨졌으면 Room 값으로 재구성해서 만든다. */
    private static void patchRecoveredJson(File f, SessionEntity s, long end) throws Exception {
        JSONObject o;
        try {
            // 파일이 없거나(초기 쓰기 실패) 읽을 수 없으면 Room 값으로 재구성한다. 그래야 ZIP 필수 파일 검사를 통과한다.
            if (!f.isFile()) throw new JSONException("missing");
            o = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8));
        } catch (JSONException e) {
            o = RecoveredMeta.build(s, end);
        }
        o.put("end_status", "aborted");
        o.put("end_elapsed_ns", end);
        o.put("recovered_from_abort", true);
        JSONArray beeps = new JSONArray(); // Room 에 남은 동기음 시각으로 복원(포켓 녹음 정렬 기준점)
        if (s.syncStartNs != 0) beeps.put(new JSONObject().put("kind", "start").put("t_elapsed_ns", s.syncStartNs));
        if (s.syncEndNs != 0) beeps.put(new JSONObject().put("kind", "end").put("t_elapsed_ns", s.syncEndNs));
        o.put("sync_beeps", beeps);
        long[] rr = {s.accRows, s.gyrRows, s.magRows, s.grvRows, s.prsRows};
        o.put("rows", new JSONObject().put("sensors", rr[0] + rr[1] + rr[2] + rr[3] + rr[4])
                .put("wifi", s.wifiRows).put("scans", s.scanRows));
        o.put("gap_over_500ms_count", s.gapOver500msCount);
        o.put("max_gap_ms", s.maxGapMs);
        JSONArray sensors = o.optJSONArray("sensors");
        if (sensors != null) {
            for (int k = 0; k < sensors.length(); k++) {
                JSONObject so = sensors.getJSONObject(k);
                int idx = java.util.Arrays.asList(SensorRecorder.NAMES).indexOf(so.optString("name_key"));
                if (idx >= 0) so.put("rows", rr[idx]);
            }
        }
        File tmp = new File(f.getParentFile(), "session.json.tmp");
        java.nio.file.Files.write(tmp.toPath(), o.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    /** 비정상 종료 세션: 파일에서 행 수를 다시 센다(통계는 정상 종료 때만 저장되므로). */
    static long countRows(SessionEntity s) {
        long maxEventNs = 0;
        long[] r = new long[5];
        long[] prev = new long[5];
        long gaps = 0, maxGapNs = 0;
        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.io.FileInputStream(new File(s.folderPath, "sensors.csv")), java.nio.charset.StandardCharsets.UTF_8))) {
            String line = br.readLine();
            while ((line = br.readLine()) != null) {
                String[] f = line.split(",", 4);
                if (f.length < 3) continue;
                int i = java.util.Arrays.asList(SensorRecorder.NAMES).indexOf(f[0]);
                if (i < 0) continue;
                r[i]++;
                try {
                    long t = Long.parseLong(f[1]);
                    if (t > maxEventNs) maxEventNs = t;
                    if (prev[i] != 0) {
                        long d = t - prev[i];
                        if (d > 500_000_000L) gaps++;
                        if (d > maxGapNs) maxGapNs = d;
                    }
                    prev[i] = t;
                } catch (NumberFormatException ignored) { }
            }
        } catch (IOException ignored) { }
        s.accRows = r[0]; s.gyrRows = r[1]; s.magRows = r[2]; s.grvRows = r[3]; s.prsRows = r[4];
        s.gapOver500msCount = gaps;
        s.maxGapMs = maxGapNs / 1_000_000L;
        // wifi/scans 는 행마다 즉시 flush 되므로, 센서 flush(1.5 s)나 하트비트보다 늦은 시각이 남아 있을 수 있다
        long[] w = com.gilteuim.logger.core.CsvStats.scan(new File(s.folderPath, "wifi.csv"), 1);
        long[] sc = com.gilteuim.logger.core.CsvStats.scan(new File(s.folderPath, "scans.csv"), 1, 2);
        s.wifiRows = w[0];
        s.scanRows = sc[0];
        return Math.max(maxEventNs, Math.max(w[1], sc[1]));
    }

    public static List<EventEntity> latestEvents(AppDao dao, String sessionId) {
        return EventRevisions.latest(dao.events(sessionId));
    }
}
