package com.gilteuim.logger.core;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;

/** 비정상 종료 복구용: CSV 의 행 수와 지정 열(ns)의 최댓값. 빈 칸·잘린 마지막 행은 안전하게 무시. */
public final class CsvStats {
    private CsvStats() {}

    /** @return {헤더를 뺀 행 수, 지정 열들의 최댓값(없으면 0)} */
    public static long[] scan(File f, int... cols) {
        long n = 0, max = 0;
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String line = br.readLine(); // header
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                String[] p = line.split(",", -1);
                for (int c : cols) {
                    if (c >= p.length || p[c].isEmpty()) continue;
                    try { max = Math.max(max, Long.parseLong(p[c])); } catch (NumberFormatException ignored) { }
                }
                n++;
            }
        } catch (IOException ignored) { }
        return new long[]{n, max};
    }
}
