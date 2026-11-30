package com.gilteuim.logger.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import com.google.android.material.color.MaterialColors;

import java.util.ArrayList;
import java.util.List;

/** 기압(상단)·가속도 크기(하단) 그래프 + 이벤트 띠. 가로 드래그 이동, 핀치 줌, 탭으로 이벤트 선택. */
public class TimelineView extends View {
    public static final class Band {
        public String eventId;
        public String kind;
        public double t0, t1; // 세션 시작 기준 초
    }

    public interface Listener { void onBandTapped(String eventId); }

    private double[] prsT = new double[0], prsV = new double[0];
    private double[] accT = new double[0], accV = new double[0];
    private double duration = 60;
    private double viewStart = 0, viewSpan = 60;
    private final List<Band> bands = new ArrayList<>();
    private String selectedId;
    private Listener listener;

    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint();
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint();
    private final GestureDetector gd;
    private final ScaleGestureDetector sgd;

    public TimelineView(Context c, AttributeSet a) {
        super(c, a);
        float d = getResources().getDisplayMetrics().density;
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(1.5f * d);
        text.setTextSize(11 * d);
        grid.setStrokeWidth(1f);
        grid.setColor(0x33888888);
        gd = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                viewStart += dx / getWidth() * viewSpan;
                clamp();
                invalidate();
                return true;
            }
            @Override public boolean onSingleTapUp(MotionEvent e) {
                double t = viewStart + e.getX() / getWidth() * viewSpan;
                Band best = null;
                for (Band b : bands) if (t >= b.t0 && t <= b.t1) best = b;
                if (best != null && listener != null) listener.onBandTapped(best.eventId);
                return true;
            }
        });
        sgd = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector s) {
                double focusT = viewStart + s.getFocusX() / getWidth() * viewSpan;
                viewSpan = Math.max(2, Math.min(duration, viewSpan / s.getScaleFactor()));
                viewStart = focusT - s.getFocusX() / getWidth() * viewSpan;
                clamp();
                invalidate();
                return true;
            }
        });
    }

    public void setListener(Listener l) { listener = l; }

    public void setData(double[] pT, double[] pV, double[] aT, double[] aV, double durationSec) {
        prsT = pT; prsV = pV; accT = aT; accV = aV;
        duration = Math.max(10, durationSec);
        viewStart = 0;
        viewSpan = Math.min(duration, 120);
        invalidate();
    }

    public void setBands(List<Band> b, String selected) {
        bands.clear();
        bands.addAll(b);
        selectedId = selected;
        invalidate();
    }

    public void zoom(double factor) {
        double c = viewStart + viewSpan / 2;
        viewSpan = Math.max(2, Math.min(duration, viewSpan / factor));
        viewStart = c - viewSpan / 2;
        clamp();
        invalidate();
    }

    public void pan(double fraction) { viewStart += viewSpan * fraction; clamp(); invalidate(); }

    public void centerOn(double t) { viewStart = t - viewSpan / 2; clamp(); invalidate(); }

    public double centerTime() { return viewStart + viewSpan / 2; }

    private void clamp() {
        if (viewStart + viewSpan > duration) viewStart = duration - viewSpan;
        if (viewStart < 0) viewStart = 0;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        sgd.onTouchEvent(e);
        if (!sgd.isInProgress()) gd.onTouchEvent(e);
        return true;
    }

    static int kindColor(String k) {
        if (k == null) return Color.GRAY;
        switch (k) {
            case "elevator": return 0xFF1E88E5;
            case "escalator": return 0xFF43A047;
            case "moving_walk": return 0xFF00ACC1;
            case "stairs": return 0xFFF4511E;
            case "wait": return 0xFF8E24AA;
            case "pass": return 0xFFFDD835;
            default: return 0xFF757575;
        }
    }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        int onSurface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface);
        text.setColor(onSurface);
        float pad = 4 * getResources().getDisplayMetrics().density;
        float half = h / 2f;
        drawSeries(c, prsT, prsV, 0, half - pad, w, 0xFF1565C0, "hPa");
        drawSeries(c, accT, accV, half + pad, h - pad, w, 0xFFC62828, "|a| m/s²");
        // 시간 눈금
        double step = niceStep(viewSpan / 6);
        for (double t = Math.ceil(viewStart / step) * step; t < viewStart + viewSpan; t += step) {
            float x = (float) ((t - viewStart) / viewSpan * w);
            c.drawLine(x, 0, x, h, grid);
            c.drawText(String.format("%.0fs", t), x + 2, h - 2, text);
        }
        // 이벤트 띠
        for (Band b : bands) {
            float x0 = (float) ((b.t0 - viewStart) / viewSpan * w);
            float x1 = (float) ((b.t1 - viewStart) / viewSpan * w);
            if (x1 < 0 || x0 > w) continue;
            boolean sel = b.eventId.equals(selectedId);
            fill.setColor(kindColor(b.kind));
            fill.setAlpha(sel ? 110 : 55);
            c.drawRect(x0, 0, Math.max(x1, x0 + 2), h, fill);
            if (sel) {
                line.setColor(kindColor(b.kind));
                line.setStrokeWidth(4);
                c.drawLine(x0, 0, x0, h, line);
                c.drawLine(x1, 0, x1, h, line);
                line.setStrokeWidth(1.5f * getResources().getDisplayMetrics().density);
            }
            c.drawText(b.kind, Math.max(x0, 0) + 4, 14 * getResources().getDisplayMetrics().density, text);
        }
    }

    private static double niceStep(double raw) {
        double[] s = {0.5, 1, 2, 5, 10, 15, 30, 60, 120, 300, 600};
        for (double v : s) if (v >= raw) return v;
        return 900;
    }

    private void drawSeries(Canvas c, double[] t, double[] v, float top, float bottom, int w, int color, String label) {
        if (t.length == 0) { text.setAlpha(120); c.drawText(label + " (데이터 없음)", 6, top + 30, text); text.setAlpha(255); return; }
        int i0 = lowerBound(t, viewStart), i1 = Math.min(t.length, lowerBound(t, viewStart + viewSpan) + 1);
        i0 = Math.max(0, i0 - 1);
        double mn = Double.MAX_VALUE, mx = -Double.MAX_VALUE;
        for (int i = i0; i < i1; i++) { mn = Math.min(mn, v[i]); mx = Math.max(mx, v[i]); }
        if (mn > mx) return;
        if (mx - mn < 1e-6) { mx += 0.5; mn -= 0.5; }
        line.setColor(color);
        int stride = Math.max(1, (i1 - i0) / (w * 2));
        float px = 0, py = 0;
        boolean first = true;
        for (int i = i0; i < i1; i += stride) {
            float x = (float) ((t[i] - viewStart) / viewSpan * w);
            float y = (float) (bottom - (v[i] - mn) / (mx - mn) * (bottom - top - 16));
            if (!first) c.drawLine(px, py, x, y, line);
            px = x; py = y; first = false;
        }
        c.drawText(String.format("%s  %.2f–%.2f", label, mn, mx), 6, top + 28 > bottom ? bottom : top + 28, text);
    }

    private static int lowerBound(double[] a, double x) {
        int lo = 0, hi = a.length;
        while (lo < hi) { int m = (lo + hi) >>> 1; if (a[m] < x) lo = m + 1; else hi = m; }
        return lo;
    }
}
