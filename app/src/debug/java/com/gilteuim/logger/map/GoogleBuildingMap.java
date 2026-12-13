package com.gilteuim.logger.map;

import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import android.widget.FrameLayout;

import androidx.core.graphics.ColorUtils;

import com.gilteuim.logger.R;
import com.google.android.gms.maps.CameraUpdateFactory;
import com.google.android.gms.maps.GoogleMap;
import com.google.android.gms.maps.MapView;
import com.google.android.gms.maps.model.BitmapDescriptor;
import com.google.android.gms.maps.model.BitmapDescriptorFactory;
import com.google.android.gms.maps.model.Circle;
import com.google.android.gms.maps.model.CircleOptions;
import com.google.android.gms.maps.model.LatLng;
import com.google.android.gms.maps.model.MapStyleOptions;
import com.google.android.gms.maps.model.Marker;
import com.google.android.gms.maps.model.MarkerOptions;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Defers camera and overlays until both the SDK and the view are ready. */
final class GoogleBuildingMap implements BuildingMap {
    private final MapView view;
    private final float dp;
    private final boolean dark;
    private final Map<Long, Overlay> overlays = new HashMap<>();
    private record Overlay(Pin pin, boolean selected, Circle circle, Marker marker) {
        void remove() {
            circle.remove();
            marker.remove();
        }
    }

    private GoogleMap google;
    private List<Pin> pins = new ArrayList<>();
    private Position target, user;
    private double requestedZoom;
    private long selected;
    private int top, bottom;
    private boolean destroyed;
    private Marker userMarker;

    GoogleBuildingMap(FrameLayout container, Listener listener) {
        view = new MapView(container.getContext());
        dp = view.getResources().getDisplayMetrics().density;
        dark = (view.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        container.addView(view);
        // MapActivity saves the geographic camera state for both map providers.
        view.onCreate(null);
        view.getMapAsync(map -> {
            if (destroyed) return;
            google = map;
            map.getUiSettings().setMapToolbarEnabled(false);
            map.getUiSettings().setTiltGesturesEnabled(false);
            map.getUiSettings().setRotateGesturesEnabled(false);
            if (dark) map.setMapStyle(MapStyleOptions.loadRawResourceStyle(view.getContext(), R.raw.gil_map_dark));
            map.setOnCameraMoveStartedListener(reason -> {
                if (reason == GoogleMap.OnCameraMoveStartedListener.REASON_GESTURE) target = null;
            });
            map.setOnMapClickListener(point -> listener.onBackgroundTap());
            map.setOnMapLongClickListener(point -> listener.onLongPress(position(point)));
            map.setOnMarkerClickListener(marker -> {
                if (marker.getTag() instanceof Long id && id > 0) listener.onSelect(id);
                return true;
            });
            applyPadding();
            move();
            drawPins();
            if (user != null) locate(user);
        });
        view.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (google != null && (b - t != ob - ot || r - l != or - ol)) {
                applyPadding();
                move();
            }
        });
    }

    @Override public void viewport(int top, int bottom) {
        if (this.top == top && this.bottom == bottom) return;
        this.top = top;
        this.bottom = bottom;
        applyPadding();
    }

    private void applyPadding() {
        if (!ready()) return;
        // Keep Google's attribution above the sheet and center the camera in the visible area.
        int available = Math.max(0, view.getHeight() - Math.round(48 * dp));
        int below = Math.min(bottom, available);
        google.setPadding(0, Math.min(top, available - below), 0, below);
    }

    @Override public boolean ready() {
        return google != null && view.getWidth() > 0 && view.getHeight() > 0;
    }

    @Override public void focus(Position position, double zoom, int offsetY) {
        // Map padding supplies the offset, even while the bottom sheet is moving.
        target = position;
        requestedZoom = zoom;
        move();
    }

    private void move() {
        if (!ready() || target == null) return;
        google.moveCamera(CameraUpdateFactory.newLatLngZoom(latLng(target), (float) requestedZoom));
    }

    @Override public void settled() {
        // Padding changes while the sheet animates. Only follow an explicit focus,
        // never reverse a manual pan or zoom.
        move();
    }

    @Override public Position cameraCenter(int height) {
        return ready() ? position(google.getCameraPosition().target) : at(height / 2);
    }

    @Override public Position at(int y) {
        if (!ready()) return target != null ? target : MapState.STATIONS.get("bupyeong_stn");
        return position(google.getProjection().fromScreenLocation(new Point(view.getWidth() / 2, y)));
    }

    @Override public double zoom() {
        return ready() ? google.getCameraPosition().zoom : requestedZoom;
    }

    @Override public void render(List<Pin> items, long selected) {
        this.selected = selected;
        pins = new ArrayList<>(items);
        if (google != null) drawPins();
    }

    private void drawPins() {
        Map<Long, Overlay> removed = new HashMap<>(overlays);
        for (Pin pin : pins) {
            Overlay old = removed.remove(pin.id());
            boolean highlight = pin.id() == selected;
            if (old != null && old.selected() == highlight && old.pin().equals(pin)) continue;
            if (old != null) old.remove();
            LatLng center = latLng(pin.center());
            int stroke = dark ? ColorUtils.blendARGB(pin.color(), Color.WHITE, 0.38f) : pin.color();
            Circle circle = google.addCircle(new CircleOptions().center(center).radius(pin.radius())
                    .strokeWidth((highlight ? 3 : 2) * dp).strokeColor(stroke)
                    .fillColor(ColorUtils.setAlphaComponent(stroke, highlight ? 60 : 40)));
            Marker marker = google.addMarker(new MarkerOptions().position(center).title(pin.name())
                    .snippet(pin.badge()).icon(badge(pin, highlight)).anchor(0.5f, 1f).zIndex(highlight ? 2 : 1));
            if (marker == null) {
                circle.remove();
                overlays.remove(pin.id());
                continue;
            }
            marker.setTag(pin.id());
            overlays.put(pin.id(), new Overlay(pin, highlight, circle, marker));
        }
        for (Map.Entry<Long, Overlay> entry : removed.entrySet()) {
            entry.getValue().remove();
            overlays.remove(entry.getKey());
        }
    }

    private BitmapDescriptor badge(Pin pin, boolean highlight) {
        TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextAlign(Paint.Align.CENTER);
        text.setColor(Color.WHITE);
        text.setTextSize(12 * dp * Math.min(1.4f, view.getResources().getConfiguration().fontScale));
        String name = TextUtils.ellipsize(pin.name(), text, 170 * dp, TextUtils.TruncateAt.END).toString();
        float line = text.getFontSpacing();
        int w = Math.round(Math.max(text.measureText(name), text.measureText(pin.badge())) + 24 * dp);
        int h = Math.round(2 * line + 26 * dp);
        Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.WHITE);
        float edge = (highlight ? 3 : 2) * dp;
        canvas.drawRoundRect(0, 0, w, h - 9 * dp, 14 * dp, 14 * dp, paint);
        canvas.drawCircle(w / 2f, h - 6 * dp, 6 * dp, paint);
        paint.setColor(pin.color());
        canvas.drawRoundRect(edge, edge, w - edge, h - 9 * dp - edge, 12 * dp, 12 * dp, paint);
        canvas.drawCircle(w / 2f, h - 6 * dp, 4 * dp, paint);
        float baseline = (h - 9 * dp - line - text.descent() - text.ascent()) / 2;
        canvas.drawText(name, w / 2f, baseline, text);
        canvas.drawText(pin.badge(), w / 2f, baseline + line, text);
        return BitmapDescriptorFactory.fromBitmap(bitmap);
    }

    @Override public void locate(Position position) {
        user = position;
        if (google == null) return;
        if (userMarker != null) userMarker.remove();
        userMarker = google.addMarker(new MarkerOptions().position(latLng(position)).title("내 위치")
                .icon(BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_AZURE)));
    }

    private LatLng latLng(Position p) { return new LatLng(p.lat(), p.lon()); }
    private Position position(LatLng p) { return new Position(p.latitude, p.longitude); }
    @Override public void start() { view.onStart(); }
    @Override public void resume() { view.onResume(); }
    @Override public void pause() { view.onPause(); }
    @Override public void stop() { view.onStop(); }
    @Override public void lowMemory() { view.onLowMemory(); }
    @Override public void destroy() {
        destroyed = true;
        google = null;
        view.onDestroy();
    }
}
