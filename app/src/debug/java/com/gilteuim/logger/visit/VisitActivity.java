package com.gilteuim.logger.visit;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.gilteuim.logger.R;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.RideCandidateEntity;
import com.gilteuim.logger.detect.RideNotifier;
import com.gilteuim.logger.ui.BaseActivity;
import com.gilteuim.logger.ui.RideConfirmActivity;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public final class VisitActivity extends BaseActivity {
    private int visit;
    private boolean saving;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_visit);
        setSupportActionBar(findViewById(R.id.toolbar));
        enableUp();
        visit = getIntent().getIntExtra(VisitNotice.VISIT, 0);
        if (visit < RideNotifier.FIRST_VISIT_ID) finish();
    }

    @Override protected void onResume() {
        super.onResume();
        if (!isFinishing()) render();
    }

    private void render() {
        List<RideCandidateEntity> rides = AppDatabase.get(this).dao().pendingVisit(visit);
        if (rides.isEmpty()) {
            RideNotifier.cancel(this, visit);
            Toast.makeText(this, "확인할 기록이 더 없어요.", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        ((TextView) findViewById(R.id.visit_question)).setText(VisitNotice.question(rides));
        ((TextView) findViewById(R.id.visit_summary)).setText(VisitNotice.summary(rides));
        LinearLayout cards = findViewById(R.id.visit_rides);
        cards.removeAllViews();
        SimpleDateFormat time = new SimpleDateFormat("M월 d일 a h:mm:ss", Locale.KOREA);
        for (RideCandidateEntity ride : rides) {
            View card = getLayoutInflater().inflate(R.layout.item_pending_candidate, cards, false);
            ((TextView) card.findViewById(R.id.cand_title)).setText(VisitNotice.kind(ride));
            String floors = RideNotifier.formatFloorMove(ride);
            String detected = getString(R.string.visit_time, time.format(new Date(ride.detectedWallMs)));
            ((TextView) card.findViewById(R.id.cand_detail)).setText(floors.isEmpty()
                    ? detected : getString(R.string.visit_time_floors, detected, floors));
            card.findViewById(R.id.btn_cand_yes).setOnClickListener(v -> respond(ride.id, true));
            card.findViewById(R.id.btn_cand_no).setOnClickListener(v -> respond(ride.id, false));
            card.findViewById(R.id.btn_cand_edit).setOnClickListener(v -> {
                if (!saving) startActivity(new Intent(this, RideConfirmActivity.class)
                        .putExtra(RideConfirmActivity.EXTRA_CANDIDATE_ID, ride.id));
            });
            cards.addView(card);
        }
    }

    private void respond(long ride, boolean yes) {
        if (saving) return;
        saving = true;
        VisitAnswer.IO.execute(() -> {
            VisitAnswer.save(getApplicationContext(), visit, ride, yes);
            runOnUiThread(() -> {
                saving = false;
                if (!isFinishing() && !isDestroyed()) render();
            });
        });
    }
}
