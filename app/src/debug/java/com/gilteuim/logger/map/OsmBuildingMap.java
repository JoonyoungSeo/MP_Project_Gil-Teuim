package com.gilteuim.logger.map;

import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.widget.FrameLayout;

import com.gilteuim.logger.BuildConfig;

import org.osmdroid.api.IGeoPoint;
import org.osmdroid.config.IConfigurationProvider;
import org.osmdroid.tileprovider.tilesource.XYTileSource;
import org.osmdroid.util.GeoPoint;
import org.osmdroid.views.CustomZoomButtonsController;
import org.osmdroid.views.MapView;
import org.osmdroid.views.Projection;
import org.osmdroid.views.overlay.Overlay;
import org.osmdroid.views.overlay.TilesOverlay;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

final class OsmBuildingMap implements BuildingMap {
    private final MapView map;
    private final Listener listener;
    private final float dp;
    private final TextPaint label = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final List<Pin> pins = new ArrayList<>();
    private Position user;
    private long selected;

    OsmBuildingMap(FrameLayout container, Listener listener) {
        this.listener = listener;
        dp = container.getResources().getDisplayMetrics().density;
        label.setTextSize(12 * dp * container.getResources().getConfiguration().fontScale);
        label.setTextAlign(Paint.Align.CENTER);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setColor(Color.WHITE);

        IConfigurationProvider config = org.osmdroid.config.Configuration.getInstance();
        config.setUserAgentValue("GilTeuim/" + BuildConfig.VERSION_NAME + " (" + BuildConfig.APPLICATION_ID
                + "; https://github.com/JoonyoungSeo/MP_Project_Gil-Teuim)");
        File base = new File(container.getContext().getCacheDir(), "osm");
        config.setOsmdroidBasePath(base);
        config.setOsmdroidTileCache(new File(base, "tiles"));
        config.setExpirationExtendedDuration(TimeUnit.DAYS.toMillis(7));
        map = new MapView(container.getContext());
        map.setTileSource(new XYTileSource("GilTeuimOSM", 0, 19, 256, ".png",
                new String[]{"https://tile.openstreetmap.org/"}));
        map.setMultiTouchControls(true);
        map.setTilesScaledToDpi(true);
        map.setVerticalMapRepetitionEnabled(false);
        map.getZoomController().setVisibility(CustomZoomButtonsController.Visibility.NEVER);
        if ((container.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES) {
            map.getOverlayManager().getTilesOverlay().setColorFilter(TilesOverlay.INVERT_COLORS);
        }
        map.getOverlays().add(new Buildings());
        container.addView(map);
    }

    @Override public void render(List<Pin> items, long selected) {
        pins.clear();
        pins.addAll(items);
        this.selected = selected;
        // Last painted is first hit-tested, including overlapping sites.
        Collections.sort(pins, (a, b) -> Boolean.compare(a.id() == selected, b.id() == selected));
        map.invalidate();
    }

    @Override public void focus(Position position, double zoom, int offsetY) {
        map.setMapCenterOffset(0, offsetY);
        map.getController().setZoom(zoom);
        map.getController().setCenter(point(position));
    }

    @Override public Position at(int y) { return position(map.getWidth() / 2, y); }
    @Override public double zoom() { return map.getZoomLevelDouble(); }
    @Override public void locate(Position position) { user = position; map.invalidate(); }
    @Override public void resume() { map.onResume(); }
    @Override public void pause() { map.onPause(); }
    @Override public void destroy() { map.onDetach(); }

    private GeoPoint point(Position p) { return new GeoPoint(p.lat(), p.lon()); }

    private Position position(int x, int y) {
        IGeoPoint p = map.getProjection().fromPixels(x, y);
        return new Position(p.getLatitude(), p.getLongitude());
    }

    private final class Buildings extends Overlay {
        @Override public void draw(Canvas canvas, Projection projection) {
            for (Pin pin : pins) {
                Point p = projection.toPixels(point(pin.center()), null);
                float radius = projection.metersToPixels(pin.radius(), pin.center().lat(), map.getZoomLevelDouble());
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(pin.color());
                paint.setAlpha(38);
                canvas.drawCircle(p.x, p.y, radius, paint);
                paint.setAlpha(230);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth((pin.id() == selected ? 3 : 1.5f) * dp);
                canvas.drawCircle(p.x, p.y, radius, paint);
            }
            paint.setStyle(Paint.Style.FILL);
            if (user != null) {
                Point p = projection.toPixels(point(user), null);
                paint.setColor(Color.WHITE);
                canvas.drawCircle(p.x, p.y, 10 * dp, paint);
                paint.setColor(0xff207bfa);
                canvas.drawCircle(p.x, p.y, 7 * dp, paint);
            }
            for (Pin pin : pins) {
                Point p = projection.toPixels(point(pin.center()), null);
                RectF r = bounds(p, pin);
                if (!canvas.quickReject(r)) {
                    paint.setColor(Color.WHITE);
                    canvas.drawCircle(p.x, p.y, 8 * dp, paint);
                    canvas.drawRoundRect(r, 12 * dp, 12 * dp, paint);
                    paint.setColor(pin.color());
                    canvas.drawCircle(p.x, p.y, 5 * dp, paint);
                    r.inset(2 * dp, 2 * dp);
                    canvas.drawRoundRect(r, 10 * dp, 10 * dp, paint);
                    String name = TextUtils.ellipsize(pin.name(), label, r.width() - 12 * dp,
                            TextUtils.TruncateAt.END).toString();
                    canvas.drawText(name, p.x, r.centerY() - label.descent(), label);
                    canvas.drawText(pin.badge(), p.x, r.centerY() - label.ascent(), label);
                }
            }
        }

        private RectF bounds(Point p, Pin pin) {
            float half = Math.max(Math.min(72 * dp, label.measureText(pin.name()) / 2),
                    label.measureText(pin.badge()) / 2) + 10 * dp;
            return new RectF(p.x - half, p.y - Math.max(48 * dp, 2 * label.getFontSpacing() + 14 * dp),
                    p.x + half, p.y - 6 * dp);
        }

        @Override public boolean onSingleTapConfirmed(MotionEvent e, MapView view) {
            for (int i = pins.size() - 1; i >= 0; i--) {
                Pin pin = pins.get(i);
                Point p = view.getProjection().toPixels(point(pin.center()), null);
                RectF hit = bounds(p, pin);
                hit.bottom = p.y + 12 * dp;
                if (hit.contains(e.getX(), e.getY())) {
                    listener.onSelect(pin.id());
                    return true;
                }
            }
            listener.onBackgroundTap();
            return true;
        }

        @Override public boolean onLongPress(MotionEvent e, MapView view) {
            listener.onLongPress(position((int) e.getX(), (int) e.getY()));
            return true;
        }
    }
}
