package com.gilteuim.logger.collect;

import com.gilteuim.logger.core.LabelTiming;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/** 전경 가시성 추적 + 수집 서비스 상태 공유(UI 폴링용). */
public final class AppState {
    private AppState() {}

    private static volatile int visible = 0;
    public static boolean isForeground() { return visible > 0; }

    // 수집 서비스가 갱신 (UI 는 읽기만)
    public static volatile boolean collecting = false;
    public static volatile String sessionId = null;
    public static volatile long startElapsedNs = 0;
    public static volatile long rowsTotal = 0;
    public static volatile long wifiRows = 0;
    public static volatile int scanCount = 0;
    // 세션 내 선택값과 현재 라벨의 고정값을 구분한다.
    public static int labelDelay, labelTrim;
    public static volatile String openEventKind;
    public static volatile LabelTiming openTiming;
    public static volatile long markBlockedUntilNs;
    /** 마킹/되돌리기가 일어날 때마다 증가 — 화면이 진행률을 다시 계산할 신호. */
    public static volatile int marksVersion = 0;
    /** 되돌릴 수 있는 직전 마킹의 종류(없으면 null). */
    public static volatile String undoKind = null;
    /** 진행 중 세션의 건물 코드·휴대 방식(수집 화면의 진행률·추천용). */
    public static volatile String sessionBuildingCode = null;
    public static volatile String sessionCarry = null;
    public static volatile long gapCount = 0;
    public static volatile boolean reduced = false;
    /** 종료가 수락되어 마무리 중(마킹·로비 도착 버튼 비활성화용). */
    public static volatile boolean stopping = false;
    public static volatile String lobbyMarkMsg = "";
    /** 서비스가 세션을 중단한 이유(저장 실패 등). UI 가 표시하고 비운다. */
    public static volatile String errorMsg = null;
    public static volatile int lobbyMarkCount = 0;

    // 실시간 감지 서비스 상태 (UI / 빠른 설정 타일 읽기 전용)
    public static volatile boolean detectForegroundStarted = false;
    public static volatile boolean detecting = false;
    public static volatile boolean detectStopping = false;
    public static volatile long detectBuildingId = -1;
    public static volatile String detectBuildingName = "";
    public static volatile String detectTrigger = "";
    public static volatile long detectStartElapsedNs = 0;
    public static volatile int detectWindows = 0;
    public static volatile int detectCandidates = 0;
    public static volatile double detectLastInferMs = 0;
    public static volatile double detectMaxInferMs = 0;
    public static volatile double detectProbEv = 0;
    public static volatile double detectProbEs = 0;
    public static volatile String detectSessionId = null;
    public static volatile String detectStatusMsg = "";

    public static void install(Application app) {
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityStarted(@NonNull Activity a) { visible++; }
            @Override public void onActivityStopped(@NonNull Activity a) { visible = Math.max(0, visible - 1); }
            @Override public void onActivityCreated(@NonNull Activity a, @Nullable Bundle b) { }
            @Override public void onActivityResumed(@NonNull Activity a) { }
            @Override public void onActivityPaused(@NonNull Activity a) { }
            @Override public void onActivitySaveInstanceState(@NonNull Activity a, @NonNull Bundle b) { }
            @Override public void onActivityDestroyed(@NonNull Activity a) { }
        });
    }
}
