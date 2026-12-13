package com.gilteuim.logger.ui;

import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.gilteuim.logger.R;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.data.Presets;
import com.gilteuim.logger.data.RideCandidateEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 건물 목록 화면: 건물별 확인된 엘리베이터·에스컬레이터 개수, 지오펜스 상태, 미확정 후보 수 표시. */
public class FacilitiesActivity extends BaseActivity {
    private AppDao dao;
    private RecyclerView list;
    private View pendingCard;
    private TextView pendingTitle, pendingSub;
    private final List<BuildingEntity> buildings = new ArrayList<>();
    private Adapter adapter;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_facilities);
        setSupportActionBar(findViewById(R.id.toolbar));
        enableUp();
        dao = AppDatabase.get(this).dao();
        Presets.seed(dao);

        pendingCard = findViewById(R.id.pending_summary_card);
        pendingTitle = findViewById(R.id.pending_summary_title);
        pendingSub = findViewById(R.id.pending_summary_sub);
        list = findViewById(R.id.list_buildings);
        list.setLayoutManager(new LinearLayoutManager(this));
        adapter = new Adapter();
        list.setAdapter(adapter);

        findViewById(R.id.btn_add_building).setOnClickListener(v ->
                BuildingDialog.show(this, null, this::reload));
    }

    @Override protected void onResume() {
        super.onResume();
        reload();
    }

    private void reload() {
        buildings.clear();
        buildings.addAll(dao.buildings());
        adapter.notifyDataSetChanged();

        List<RideCandidateEntity> pending = dao.allPendingCandidates();
        if (pending.isEmpty()) {
            pendingCard.setVisibility(View.GONE);
        } else {
            pendingCard.setVisibility(View.VISIBLE);
            pendingTitle.setText(getString(R.string.pending_visits, pending.size()));
            RideCandidateEntity latest = pending.get(0);
            String kindKr = "escalator".equals(latest.predictedKind) ? "에스컬레이터" : "엘리베이터";
            pendingSub.setText(getString(R.string.pending_latest, latest.buildingName, kindKr));
            pendingCard.setOnClickListener(v -> {
                Intent i = new Intent(this, RideConfirmActivity.class)
                        .putExtra(RideConfirmActivity.EXTRA_CANDIDATE_ID, latest.id);
                startActivity(i);
            });
        }
    }

    private class Adapter extends RecyclerView.Adapter<VH> {
        @NonNull @Override public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_building_facility, parent, false);
            return new VH(v);
        }

        @Override public void onBindViewHolder(@NonNull VH h, int pos) {
            BuildingEntity b = buildings.get(pos);
            int evCount = dao.countFacilities(b.id, "elevator");
            int esCount = dao.countFacilities(b.id, "escalator");
            int pendCount = dao.countPendingForBuilding(b.id);

            h.name.setText(b.name);
            h.counts.setText(getString(R.string.facility_counts_fmt, evCount, esCount));
            if (pendCount > 0) {
                h.pending.setVisibility(View.VISIBLE);
                h.pending.setText(getString(R.string.pending_count, pendCount));
            } else {
                h.pending.setVisibility(View.GONE);
            }
            boolean validCoords = com.gilteuim.logger.geofence.GeofenceManager.isValidCoordinates(b.latitude, b.longitude);
            boolean gfPerm = com.gilteuim.logger.geofence.GeofenceManager.hasGeofencePermissions(FacilitiesActivity.this);
            if (getApplication() instanceof com.gilteuim.logger.detect.VisitTracker) {
                h.geofence.setText(b.geofenceEnabled && validCoords
                        ? (gfPerm ? getString(R.string.visit_radius, b.geofenceRadiusM) : getString(R.string.auto_paused))
                        : getString(R.string.auto_off));
            } else if (b.geofenceEnabled && validCoords && gfPerm) {
                h.geofence.setText(String.format(Locale.US, getString(R.string.auto_registered),
                        b.geofenceRadiusM, b.latitude, b.longitude));
            } else if (b.geofenceEnabled && validCoords) {
                h.geofence.setText(getString(R.string.auto_paused));
            } else if (validCoords) {
                h.geofence.setText(getString(R.string.auto_off));
            } else {
                h.geofence.setText(getString(R.string.auto_none));
            }
            h.itemView.setOnClickListener(v -> startActivity(
                    new Intent(FacilitiesActivity.this, BuildingDetailActivity.class)
                            .putExtra(BuildingDetailActivity.EXTRA_BUILDING_ID, b.id)));
        }

        @Override public int getItemCount() { return buildings.size(); }
    }

    private static class VH extends RecyclerView.ViewHolder {
        final TextView name, counts, pending, geofence;
        VH(@NonNull View v) {
            super(v);
            name = v.findViewById(R.id.item_bldg_name);
            counts = v.findViewById(R.id.item_bldg_counts);
            pending = v.findViewById(R.id.item_bldg_pending);
            geofence = v.findViewById(R.id.item_bldg_geofence);
        }
    }
}
