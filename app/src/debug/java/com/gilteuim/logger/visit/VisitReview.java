package com.gilteuim.logger.visit;

import android.app.NotificationManager;
import android.content.Context;

import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;

import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.RideCandidateEntity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

public final class VisitReview extends ViewModel {
    final LinkedHashMap<Long, ReviewDraft> answers = new LinkedHashMap<>();
    final MutableLiveData<Boolean> result = new MutableLiveData<>();
    boolean saving;

    static boolean canDismiss(Set<Long> displayed, List<RideCandidateEntity> pending) {
        return pending.stream().allMatch(ride -> displayed.contains(ride.id));
    }

    void submit(Context app, int visit, Set<Long> displayed) {
        if (saving || answers.isEmpty()) return;
        saving = true;
        LinkedHashMap<Long, ReviewDraft> submission = new LinkedHashMap<>(answers);
        VisitAnswer.IO.execute(() -> {
            try {
                VisitAnswer.apply(app, visit, submission);
                // EXIT posts on the main thread. Check and cancel there too, so an EXIT
                // for a newly added ride cannot post between the check and cancellation.
                app.getMainExecutor().execute(() -> {
                    if (canDismiss(displayed, AppDatabase.get(app).dao().pendingVisit(visit))) {
                        app.getSystemService(NotificationManager.class).cancel(visit);
                    }
                    result.setValue(true);
                });
            } catch (RuntimeException failure) {
                result.postValue(false);
            }
        });
    }
}
