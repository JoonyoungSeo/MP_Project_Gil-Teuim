package com.gilteuim.logger.visit;

import android.content.res.Configuration;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;
import android.widget.RadioButton;

import com.gilteuim.logger.R;
import com.google.android.material.button.MaterialButton;

import java.util.function.Consumer;

/** Two rows form a single optional radio selection. The state lives on the ride, never its list position. */
final class VisitChoices {
    private static final int[] IDS = {R.id.visit_lift, R.id.visit_escalator, R.id.visit_no, R.id.visit_later};
    private static final String[] VALUES = {ReviewDraft.LIFT, ReviewDraft.ESCALATOR, ReviewDraft.NO, ReviewDraft.LATER};

    private VisitChoices() {}

    static void bind(View root, String choice, String time, Consumer<String> onChange) {
        Configuration config = root.getResources().getConfiguration();
        if (config.screenWidthDp < 345 || config.fontScale > 1.18f) {
            stack(root.findViewById(R.id.visit_modes));
            stack(root.findViewById(R.id.visit_other));
        }
        select(root, choice);
        for (int i = 0; i < IDS.length; i++) {
            MaterialButton button = root.findViewById(IDS[i]);
            if (button == null) continue;
            String value = VALUES[i];
            button.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName(RadioButton.class.getName());
                    info.setCheckable(true);
                    info.setChecked(button.isChecked());
                }
            });
            button.setContentDescription(time + ", " + button.getText());
            button.setOnClickListener(v -> {
                String selected = button.isChecked() ? value : null;
                select(root, selected);
                onChange.accept(selected);
            });
        }
    }

    private static void select(View root, String choice) {
        for (int i = 0; i < IDS.length; i++) {
            MaterialButton button = root.findViewById(IDS[i]);
            if (button == null) continue;
            boolean selected = VALUES[i].equals(choice);
            button.setChecked(selected);
            button.setIconResource(selected ? R.drawable.visit_check : R.drawable.visit_plus);
        }
    }

    private static void stack(LinearLayout row) {
        if (row == null) return;
        row.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < row.getChildCount(); i++) {
            row.getChildAt(i).setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }
    }
}
