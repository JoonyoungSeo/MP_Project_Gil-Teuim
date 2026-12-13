package com.gilteuim.logger.ui;

import android.content.Context;

import com.gilteuim.logger.R;

import java.util.Locale;

/** 항목·휴대 방식 한국어 라벨(문자열 리소스 기반). */
final class Labels {
    private Labels() {}

    static String kind(Context c, String kind) {
        switch (kind) {
            case "elevator": return c.getString(R.string.kind_elevator);
            case "escalator": return c.getString(R.string.kind_escalator);
            case "stairs": return c.getString(R.string.kind_stairs);
            case "wait": return c.getString(R.string.kind_wait);
            case "pass": return c.getString(R.string.kind_pass);
            case "ordinary": return c.getString(R.string.kind_ordinary);
            case "moving_walk": return c.getString(R.string.kind_moving_walk);
            default: return kind;
        }
    }

    static String carryShort(Context c, String carry) {
        if (carry == null) return "";
        switch (carry) {
            case "hand_view": return c.getString(R.string.carry_short_hand_view);
            case "hand_swing": return c.getString(R.string.carry_short_hand_swing);
            case "pocket": return c.getString(R.string.carry_short_pocket);
            case "bag": return c.getString(R.string.carry_short_bag);
            default: return carry;
        }
    }

    /** 개수 항목은 "3/10", 일반은 "3/10분"(완료량은 내림). */
    static String progress(Context c, boolean ordinary, double done, int target) {
        String frac = String.format(Locale.US, "%d/%d", (int) Math.floor(done + 1e-9), target);
        return ordinary ? c.getString(R.string.unit_min, frac) : frac;
    }

    /** 남은 양 표기: 개수는 "7", 일반은 "7분". */
    static String remaining(Context c, boolean ordinary, double rem) {
        String r = String.format(Locale.US, "%d", (int) Math.ceil(rem - 1e-9));
        return ordinary ? c.getString(R.string.unit_min, r) : r;
    }

    static String splitBadge(String splitRole) { return splitRole; }
}
