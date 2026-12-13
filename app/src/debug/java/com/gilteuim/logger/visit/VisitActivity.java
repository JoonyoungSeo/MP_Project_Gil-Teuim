package com.gilteuim.logger.visit;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.lifecycle.ViewModelProvider;

import com.gilteuim.logger.R;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.RideCandidateEntity;
import com.gilteuim.logger.detect.RideNotifier;
import com.gilteuim.logger.ui.BaseActivity;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

public final class VisitActivity extends BaseActivity {
    private static final String DRAFTS = "drafts";
    private VisitReview review;
    private int visit;
    private boolean single;
    private Set<Long> displayed = Set.of();
    private boolean openingEditor;
    private final ActivityResultLauncher<Intent> editor = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                Intent data = result.getData();
                if (result.getResultCode() != RESULT_OK || data == null) return;
                long id = data.getLongExtra(VisitNotice.RIDE, 0);
                ReviewDraft draft = (ReviewDraft) data.getSerializableExtra(VisitEditor.DRAFT);
                if (draft == null || !draft.confirms() || review.saving) return;
                review.answers.put(id, draft);
                if (data.getBooleanExtra(VisitEditor.SINGLE, false)) {
                    displayed = Set.of(id);
                    submit();
                }
            });

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        visit = getIntent().getIntExtra(VisitNotice.VISIT, 0);
        if (visit < RideNotifier.FIRST_VISIT_ID) { finish(); return; }
        review = new ViewModelProvider(this).get(VisitReview.class);
        Bundle drafts = state == null ? null : state.getBundle(DRAFTS);
        if (drafts != null && review.answers.isEmpty()) {
            for (String key : drafts.keySet()) {
                review.answers.put(Long.parseLong(key), (ReviewDraft) drafts.getSerializable(key));
            }
        }
        openingEditor = state == null && getIntent().hasExtra(VisitNotice.RIDE);
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() { close(); }
        });
        review.result.observe(this, ok -> {
            if (ok == null) return;
            if (ok) {
                boolean later = review.answers.values().stream().allMatch(a -> ReviewDraft.LATER.equals(a.choice()));
                Toast.makeText(this, later ? R.string.review_kept : R.string.review_saved, Toast.LENGTH_SHORT).show();
                finish();
            } else {
                review.saving = false;
                review.result.setValue(null);
                Toast.makeText(this, R.string.review_error, Toast.LENGTH_LONG).show();
                render();
            }
        });
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        Bundle drafts = new Bundle();
        if (review != null) review.answers.forEach((id, answer) -> drafts.putSerializable(id.toString(), answer));
        state.putBundle(DRAFTS, drafts);
        super.onSaveInstanceState(state);
    }

    @Override protected void onResume() {
        super.onResume();
        if (!isFinishing()) render();
    }

    private void close() {
        if (review.saving) return;
        if (review.answers.isEmpty()) { finish(); return; }
        new MaterialAlertDialogBuilder(this).setTitle(R.string.review_discard)
                .setMessage(R.string.review_discard_note)
                .setPositiveButton(R.string.review_close, (d, i) -> finish())
                .setNegativeButton(R.string.review_continue, null).show();
    }

    private void render() {
        List<RideCandidateEntity> rides = AppDatabase.get(this).dao().pendingVisit(visit);
        if (rides.isEmpty()) {
            RideNotifier.cancel(this, visit);
            if (!review.saving) Toast.makeText(this, "확인할 기록이 더 없어요.", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        displayed = rides.stream().map(r -> r.id).collect(Collectors.toSet());
        review.answers.keySet().retainAll(displayed);
        RideCandidateEntity first = rides.get(0);
        // Do not silently turn a batch with one outstanding draft into a one-tap question.
        single = rides.size() == 1 && review.answers.isEmpty();
        View old = findViewById(R.id.visit_scroll);
        int scroll = old == null ? 0 : old.getScrollY();
        setContentView(single ? R.layout.visit_single : R.layout.activity_visit);
        findViewById(R.id.visit_close).setOnClickListener(v -> close());
        ((TextView) findViewById(R.id.visit_station)).setText(first.buildingName);
        TextView meta = findViewById(R.id.visit_meta);
        if (single) {
            meta.setText(time(first, "M월 d일 · a h:mm"));
            icon(findViewById(R.id.visit_icon), first);
            ((TextView) findViewById(R.id.visit_question)).setText(getString(R.string.review_question, VisitNotice.kind(first)));
            findViewById(R.id.visit_yes).setOnClickListener(v -> answer(first, first.predictedKind));
            findViewById(R.id.visit_no).setOnClickListener(v -> answer(first, ReviewDraft.NO));
            findViewById(R.id.visit_later).setOnClickListener(v -> answer(first, ReviewDraft.LATER));
            findViewById(R.id.visit_edit).setOnClickListener(v -> edit(first));
        } else {
            meta.setText(getString(R.string.review_at, time(first, "M월 d일"), rides.size()));
            LinearLayout cards = findViewById(R.id.visit_rides);
            for (RideCandidateEntity ride : rides) addRow(cards, ride);
            findViewById(R.id.visit_save).setOnClickListener(v -> submit());
            updateSave();
            View list = findViewById(R.id.visit_scroll);
            list.post(() -> list.scrollTo(0, scroll));
        }
        if (openingEditor) {
            openingEditor = false;
            for (RideCandidateEntity row : rides) {
                if (row.id == getIntent().getLongExtra(VisitNotice.RIDE, 0)) edit(row);
            }
        }
    }

    private void addRow(LinearLayout parent, RideCandidateEntity ride) {
        View row = getLayoutInflater().inflate(R.layout.visit_row, parent, false);
        if (parent.getChildCount() == 0) row.findViewById(R.id.visit_line).setVisibility(View.GONE);
        icon(row.findViewById(R.id.visit_icon), ride);
        String time = time(ride, "a h:mm:ss");
        ((TextView) row.findViewById(R.id.visit_time)).setText(time);
        ReviewDraft draft = review.answers.get(ride.id);
        TextView summary = row.findViewById(R.id.visit_guess);
        String guess = getString(R.string.review_guess, VisitNotice.kind(ride));
        summary.setText(draft != null && draft.edited() ? getString(R.string.review_changed) : guess);
        View edit = row.findViewById(R.id.visit_edit);
        edit.setContentDescription(time + ", " + getString(R.string.review_detail));
        edit.setOnClickListener(v -> edit(ride));
        VisitChoices.bind(row, draft == null ? null : draft.choice(), time, value -> {
            if (review.saving) return;
            ReviewDraft current = review.answers.get(ride.id);
            if (value == null) review.answers.remove(ride.id);
            else review.answers.put(ride.id, current == null ? ReviewDraft.of(value) : current.change(value));
            ReviewDraft choice = review.answers.get(ride.id);
            summary.setText(choice != null && choice.edited() ? getString(R.string.review_changed) : guess);
            updateSave();
        });
        parent.addView(row);
    }

    static String time(RideCandidateEntity row, String pattern) {
        return new SimpleDateFormat(pattern, Locale.KOREA).format(new Date(row.detectedWallMs));
    }

    private void icon(ImageView icon, RideCandidateEntity ride) {
        icon.setImageResource(ReviewDraft.LIFT.equals(ride.predictedKind)
                ? R.drawable.visit_lift : R.drawable.visit_escalator);
    }

    private void edit(RideCandidateEntity row) {
        if (review.saving) return;
        editor.launch(new Intent(this, VisitEditor.class).putExtra(VisitNotice.VISIT, visit)
                .putExtra(VisitNotice.RIDE, row.id).putExtra(VisitEditor.SINGLE, single)
                .putExtra(VisitEditor.DRAFT, review.answers.get(row.id)));
    }

    private void answer(RideCandidateEntity ride, String choice) {
        if (review.saving) return;
        review.answers.put(ride.id, ReviewDraft.of(choice));
        submit();
    }

    private void updateSave() {
        View save = findViewById(R.id.visit_save);
        if (save != null) save.setEnabled(!review.saving && !review.answers.isEmpty());
    }

    private void submit() {
        review.submit(getApplicationContext(), visit, displayed);
        updateSave();
    }
}
