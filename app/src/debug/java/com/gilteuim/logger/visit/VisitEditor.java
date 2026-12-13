package com.gilteuim.logger.visit;

import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;

import com.gilteuim.logger.R;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.RideCandidateEntity;
import com.gilteuim.logger.ui.BaseActivity;

import java.util.List;
import java.util.stream.Collectors;

/** Edits a draft only. The calling visit owns the save, including single-ride edits. */
public final class VisitEditor extends BaseActivity {
    static final String DRAFT = "draft", SINGLE = "single";
    public static final class EditorState extends ViewModel {
        ReviewDraft draft;
    }

    private String choice;
    private EditorState editing;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.visit_editor);
        Intent in = getIntent();
        AppDao dao = AppDatabase.get(this).dao();
        RideCandidateEntity row = dao.candidate(in.getLongExtra(VisitNotice.RIDE, 0));
        if (row == null || row.notificationId != in.getIntExtra(VisitNotice.VISIT, -1)
                || !"pending".equals(row.status)) {
            Toast.makeText(this, R.string.handled_ride, Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        findViewById(R.id.visit_close).setOnClickListener(v -> finish());
        findViewById(R.id.visit_save).setVisibility(View.INVISIBLE);
        ((TextView) findViewById(R.id.visit_station)).setText(row.buildingName);
        String time = VisitActivity.time(row, "M월 d일 · a h:mm");
        ((TextView) findViewById(R.id.visit_meta)).setText(time);
        editing = new ViewModelProvider(this).get(EditorState.class);
        if (editing.draft == null && state != null) editing.draft = (ReviewDraft) state.getSerializable(DRAFT);
        ReviewDraft draft = editing.draft == null ? (ReviewDraft) in.getSerializableExtra(DRAFT) : editing.draft;
        boolean single = in.getBooleanExtra(SINGLE, false);
        choice = draft != null && draft.confirms() ? draft.choice() : single ? row.predictedKind : null;
        if (editing.draft != null) choice = editing.draft.choice();
        TextView apply = findViewById(R.id.visit_apply);
        apply.setText(single ? R.string.review_adjust : R.string.review_apply);
        apply.setEnabled(choice != null);
        VisitChoices.bind(findViewById(R.id.visit_modes), choice, time, selected -> {
            choice = selected;
            remember();
            apply.setEnabled(choice != null);
        });
        List<String> floors = dao.floors(row.buildingId).stream().map(f -> f.label).collect(Collectors.toList());
        List<String> lobbies = dao.lobbies(row.buildingId).stream().map(l -> l.name).collect(Collectors.toList());
        boolean edited = draft != null && draft.from() != null;
        bind(R.id.confirm_from_floor, floors, edited ? draft.from() : row.fromFloor);
        bind(R.id.confirm_to_floor, floors, edited ? draft.to() : row.toFloor);
        bind(R.id.confirm_lobby, lobbies, edited ? draft.lobby() : row.lobbyName);
        if (edited) ((TextView) findViewById(R.id.confirm_facility_name)).setText(draft.name());
        TextWatcher watcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { remember(); }
        };
        for (int id : new int[]{R.id.confirm_from_floor, R.id.confirm_to_floor,
                R.id.confirm_lobby, R.id.confirm_facility_name}) {
            TextView field = findViewById(id);
            field.setSaveEnabled(false);
            field.addTextChangedListener(watcher);
        }
        apply.setOnClickListener(v -> {
            if (choice == null) return;
            ReviewDraft result = new ReviewDraft(choice, text(R.id.confirm_from_floor), text(R.id.confirm_to_floor),
                    text(R.id.confirm_lobby), text(R.id.confirm_facility_name));
            setResult(RESULT_OK, new Intent().putExtra(VisitNotice.RIDE, row.id).putExtra(SINGLE, single)
                    .putExtra(DRAFT, result));
            finish();
        });
    }

    private void bind(int id, List<String> options, String value) {
        AutoCompleteTextView field = findViewById(id);
        field.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_dropdown_item_1line, options));
        field.setText(value == null ? "" : value, false);
    }

    private void remember() {
        editing.draft = new ReviewDraft(choice, raw(R.id.confirm_from_floor), raw(R.id.confirm_to_floor),
                raw(R.id.confirm_lobby), raw(R.id.confirm_facility_name));
    }

    private String raw(int id) {
        return ((TextView) findViewById(id)).getText().toString();
    }

    private String text(int id) {
        return raw(id).trim();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        if (editing != null) out.putSerializable(DRAFT, editing.draft);
        super.onSaveInstanceState(out);
    }
}
