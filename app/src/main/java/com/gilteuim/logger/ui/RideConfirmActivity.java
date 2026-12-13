package com.gilteuim.logger.ui;

import android.content.Intent;
import android.os.Bundle;
import android.widget.ArrayAdapter;
import android.widget.TextView;
import android.widget.Toast;

import com.gilteuim.logger.R;
import com.gilteuim.logger.collect.AppState;
import com.gilteuim.logger.core.TimeConv;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.FloorEntity;
import com.gilteuim.logger.data.LobbyEntity;
import com.gilteuim.logger.data.RideCandidateEntity;
import com.gilteuim.logger.detect.DetectionService;
import com.gilteuim.logger.detect.FacilityManager;
import com.gilteuim.logger.detect.RideNotifier;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.textfield.MaterialAutoCompleteTextView;
import com.google.android.material.textfield.TextInputEditText;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 확인 알림 본문을 탭하거나 건물 상세의 [수정] 버튼을 누르면 열리는 탑승 확인·수정 화면.
 * 층·로비·수단을 수정하거나 새 로비 이름을 입력한 뒤 Room 시설 기록으로 확정 저장한다.
 */
public class RideConfirmActivity extends BaseActivity {
    public static final String EXTRA_CANDIDATE_ID = "candidate_id";

    public static Intent review(android.content.Context context, RideCandidateEntity ride) {
        if (context.getApplicationContext() instanceof com.gilteuim.logger.detect.VisitTracker
                && ride.notificationId >= RideNotifier.FIRST_VISIT_ID) {
            return new Intent().setClassName(context, "com.gilteuim.logger.visit.VisitActivity")
                    .putExtra("visit_id", ride.notificationId);
        }
        return new Intent(context, RideConfirmActivity.class).putExtra(EXTRA_CANDIDATE_ID, ride.id);
    }

    private AppDao dao;
    private RideCandidateEntity cand;
    private ChipGroup kindGroup;
    private MaterialAutoCompleteTextView fromFloorView, toFloorView, lobbyView;
    private TextInputEditText facNameView;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_ride_confirm);
        setSupportActionBar(findViewById(R.id.toolbar));
        enableUp();

        dao = AppDatabase.get(this).dao();
        kindGroup = findViewById(R.id.confirm_kind_group);
        fromFloorView = findViewById(R.id.confirm_from_floor);
        toFloorView = findViewById(R.id.confirm_to_floor);
        lobbyView = findViewById(R.id.confirm_lobby);
        facNameView = findViewById(R.id.confirm_facility_name);

        bindCandidate(getIntent().getLongExtra(EXTRA_CANDIDATE_ID, -1));

        findViewById(R.id.btn_confirm_save).setOnClickListener(v -> onConfirmSave());
        findViewById(R.id.btn_confirm_reject).setOnClickListener(v -> onReject());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        bindCandidate(intent.getLongExtra(EXTRA_CANDIDATE_ID, -1));
    }

    private void bindCandidate(long id) {
        cand = dao.candidate(id);
        if (cand == null) {
            Toast.makeText(this, getString(R.string.missing_ride), Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        String kind = (cand.confirmedKind != null && !cand.confirmedKind.isEmpty() && !"rejected".equals(cand.confirmedKind))
                ? cand.confirmedKind : cand.predictedKind;
        kindGroup.check("escalator".equals(kind) ? R.id.chip_es : R.id.chip_ev);

        String kst = TimeConv.kst(cand.detectedWallMs);
        String timeStr = kst.length() >= 19 ? kst.substring(5, 19).replace('T', ' ') : kst;
        ((TextView) findViewById(R.id.confirm_meta_title)).setText(
                cand.buildingName + " · " + ("escalator".equals(cand.predictedKind) ? getString(R.string.ride_escalator) : getString(R.string.ride_lift)));
        String note = String.format(Locale.KOREA, "감지 시각 %s · 신뢰도 %d%%",
                timeStr, (int) Math.round(cand.confidence * 100.0));
        if (cand.deltaFloors != 0) {
            note += String.format(Locale.KOREA, " · 기압 추정 %+d층", cand.deltaFloors);
        }
        if (cand.isNewLobby) {
            note += getString(R.string.lobby_note);
        }
        ((TextView) findViewById(R.id.confirm_meta_sub)).setText(note);

        List<String> floors = new ArrayList<>();
        for (FloorEntity f : dao.floors(cand.buildingId)) floors.add(f.label);
        List<String> lobbies = new ArrayList<>();
        for (LobbyEntity l : dao.lobbies(cand.buildingId)) lobbies.add(l.name);

        fromFloorView.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, floors));
        toFloorView.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, floors));
        lobbyView.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, lobbies));

        fromFloorView.setText(cand.fromFloor == null ? "" : cand.fromFloor, false);
        toFloorView.setText(cand.toFloor == null ? "" : cand.toFloor, false);
        lobbyView.setText(cand.lobbyName == null ? "" : cand.lobbyName, false);
    }

    private void onConfirmSave() {
        if (cand == null) return;
        String kind = kindGroup.getCheckedChipId() == R.id.chip_es ? "escalator" : "elevator";
        String fromF = String.valueOf(fromFloorView.getText()).trim();
        String toF = String.valueOf(toFloorView.getText()).trim();
        String lobby = String.valueOf(lobbyView.getText()).trim();
        String facName = String.valueOf(facNameView.getText()).trim();

        com.gilteuim.logger.data.FacilityEntity fac = FacilityManager.confirmCandidate(this, cand.id, kind, fromF, toF, lobby, facName);
        RideNotifier.cancel(this, cand.notificationId);
        if (fac != null) {
            if (AppState.detecting && AppState.detectBuildingId == cand.buildingId) {
                startService(new Intent(this, DetectionService.class)
                        .setAction(DetectionService.ACTION_REFRESH_TEMPLATES));
            }
            Toast.makeText(this, getString(R.string.saved_ride), Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, getString(R.string.handled_ride), Toast.LENGTH_SHORT).show();
        }
        finish();
    }

    private void onReject() {
        if (cand == null) return;
        boolean ok = FacilityManager.rejectCandidate(this, cand.id);
        RideNotifier.cancel(this, cand.notificationId);
        Toast.makeText(this, ok ? getString(R.string.dismissed_ride) : getString(R.string.handled_ride), Toast.LENGTH_SHORT).show();
        finish();
    }
}
