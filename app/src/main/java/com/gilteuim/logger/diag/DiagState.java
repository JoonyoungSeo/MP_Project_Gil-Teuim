package com.gilteuim.logger.diag;

/** 진단 서비스 상태(UI 폴링). */
public final class DiagState {
    private DiagState() {}
    public static volatile boolean running = false;
    public static volatile String mode = "";
    public static volatile long startElapsedNs = 0;
    public static volatile long plannedSec = 0;
    public static volatile String message = "";
    public static volatile String lastFile = null;
}
