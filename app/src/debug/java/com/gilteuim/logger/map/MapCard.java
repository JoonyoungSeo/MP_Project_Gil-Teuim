package com.gilteuim.logger.map;

import android.content.Intent;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.data.FacilityEntity;
import com.gilteuim.logger.data.RideCandidateEntity;
import com.gilteuim.logger.detect.RideNotifier;
import com.gilteuim.logger.ui.BuildingDetailActivity;
import com.gilteuim.logger.ui.FacilitiesActivity;
import com.gilteuim.logger.ui.RideConfirmActivity;
import com.google.android.material.button.MaterialButton;

import java.text.DateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;

final class MapCard {
    private final MapActivity host;
    private final LinearLayout content;
    private final TextView title;
    private final TextView action;
    private final DateFormat time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, Locale.KOREA);

    MapCard(MapActivity host) {
        this.host = host;
        content = host.findViewById(R.id.map_content);
        title = host.findViewById(R.id.map_title);
        action = host.findViewById(R.id.map_action);
    }

    void header(String text, String control, Runnable click, boolean editing) {
        content.removeAllViews();
        content.setVisibility(editing ? View.GONE : View.VISIBLE);
        host.findViewById(R.id.map_editor).setVisibility(editing ? View.VISIBLE : View.GONE);
        title.setText(host.getString(R.string.map_sheet_title, text));
        title.setContentDescription(text + ", " + host.getString(R.string.map_sheet));
        action.setText(control);
        action.setOnClickListener(v -> click.run());
    }

    void list(int count, int pending) {
        header("등록한 곳 " + count, host.getString(R.string.map_add), host::addAtCenter, false);
        line(count == 0 ? "조건에 맞는 곳이 없어요." : "지도를 길게 눌러 새 장소를 추가할 수 있어요.", false);
        if (pending > 0) {
            button("확인할 탑승 " + pending + "건", () -> host.startActivity(new Intent(host, FacilitiesActivity.class)));
        }
    }

    void item(MapState.Place p, MapState.Status status) {
        MaterialButton row = button(p.building.name + "\n" + label(p, status) + " · "
                + (p.located() ? meters(p) : "위치 미등록") + "\n" + counts(p.counts),
                () -> host.onSelect(p.building.id));
        row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
    }

    void detail(MapState.Place p, MapState.Status status, RideCandidateEntity ride) {
        long id = p.building.id;
        header(p.building.name, "목록", host::showList, false);
        line(label(p, status) + " · " + (p.located() ? meters(p) : "위치 미등록"), true);
        if (p.approximate()) line("대략적인 위치예요. 실제 위치가 다르면 지도를 길게 눌러 옮겨 주세요.", false);
        if (ride != null && ride.buildingId == id) highlight(p, ride);
        line(counts(p.counts), false);
        boolean running = status == MapState.Status.ACTIVE;
        String text = running ? host.getString(R.string.detect_stop)
                : AppState.detecting ? AppState.detectBuildingName + " 감지 중" : host.getString(R.string.detect_start_now);
        if (p.browsable(AppState.detecting ? AppState.detectBuildingId : -1)) {
            button(text, () -> host.toggle(id)).setEnabled(!AppState.detectStopping && (running || !AppState.detecting));
        }
        if (p.building.geofenceEnabled && status == MapState.Status.OFF) {
            line("자동 감지를 쓰려면 위치를 켜고 위치 권한을 ‘항상 허용’으로 바꿔 주세요.", false);
        } else if (status == MapState.Status.WAITING || (running && "geofence".equals(AppState.detectTrigger))) {
            line("이곳을 나가면 탑승 기록을 한 번에 알려드려요.", false);
        }
        button(p.located() ? host.getString(R.string.map_edit) : "지도 중심에 위치 지정", () -> host.edit(p));
        button("시설 기록", () -> host.startActivity(new Intent(host, BuildingDetailActivity.class)
                .putExtra(BuildingDetailActivity.EXTRA_BUILDING_ID, id)));
        line("층과 승강장별 시설", true);
        if (p.groups.isEmpty()) line("탑승을 확인하면 여기에 시설이 표시돼요.", false);
        for (Map.Entry<String, MapState.Counts> e : p.groups.entrySet()) {
            line(e.getKey() + "\n" + counts(e.getValue()), false);
        }
        line("최근 탑승", true);
        for (RideCandidateEntity c : p.rides) {
            boolean pending = "pending".equals(c.status);
            String summary = time.format(new Date(c.detectedWallMs)) + " · "
                    + kind(pending ? c.predictedKind : c.confirmedKind) + " " + RideNotifier.formatFloorMove(c);
            if (pending) button("확인 필요 · " + summary, () -> confirm(c));
            else line(summary, false);
        }
        if (p.rides.isEmpty()) line("아직 탑승 기록이 없어요.", false);
    }

    private void highlight(MapState.Place place, RideCandidateEntity ride) {
        if ("rejected".equals(ride.status)) {
            line("타지 않았다고 답한 기록이에요.", true);
            return;
        }
        FacilityEntity facility = place.match(ride);
        boolean pending = "pending".equals(ride.status);
        String label = kind(pending ? ride.predictedKind : ride.confirmedKind);
        if (facility != null) label += " · " + facility.name + " · " + MapState.location(facility);
        if (pending) button("탑승 확인·수정\n" + label, () -> confirm(ride));
        else line("확인 완료 · " + label, true);
        line(RideNotifier.buildSummaryText(host, ride), false);
    }

    private void confirm(RideCandidateEntity ride) {
        host.startActivity(RideConfirmActivity.review(host, ride));
    }

    private String kind(String kind) {
        return host.getString("escalator".equals(kind) ? R.string.kind_escalator : R.string.kind_elevator);
    }

    private String meters(MapState.Place p) {
        return "반경 " + Math.round(MapState.radius(p.building.geofenceRadiusM)) + " m";
    }

    private String counts(MapState.Counts c) {
        return host.getString(R.string.facility_counts_fmt, c.elevators, c.escalators);
    }

    private String label(MapState.Place p, MapState.Status status) {
        if (status == MapState.Status.OFF && p.building.geofenceEnabled) return "자동 감지 설정 확인";
        return host.getString(switch (status) {
            case ACTIVE -> R.string.map_active;
            case WAITING -> R.string.map_wait;
            case OFF -> R.string.map_off;
        });
    }

    private void line(String text, boolean bold) {
        TextView view = new TextView(host);
        view.setText(text);
        view.setTextSize(bold ? 17 : 15);
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setPadding(0, host.dp(7), 0, host.dp(7));
        content.addView(view);
    }

    private MaterialButton button(String text, Runnable onClick) {
        MaterialButton button = new MaterialButton(host);
        button.setText(text);
        button.setAllCaps(false);
        button.setMinHeight(host.dp(52));
        button.setOnClickListener(v -> onClick.run());
        content.addView(button, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        return button;
    }
}
