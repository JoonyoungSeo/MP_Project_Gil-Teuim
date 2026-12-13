package com.gilteuim.logger.visit;

import android.app.NotificationManager;
import android.content.Context;

import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;

import java.util.LinkedHashMap;

public final class VisitReview extends ViewModel {
    final LinkedHashMap<Long, ReviewDraft> answers = new LinkedHashMap<>();
    final MutableLiveData<Boolean> result = new MutableLiveData<>();
    boolean saving;

    void submit(Context app, int visit) {
        if (saving || answers.isEmpty()) return;
        saving = true;
        LinkedHashMap<Long, ReviewDraft> submission = new LinkedHashMap<>(answers);
        VisitAnswer.IO.execute(() -> {
            try {
                VisitAnswer.apply(app, visit, submission);
                // Deferred answers stay pending in the app, without another notification.
                app.getSystemService(NotificationManager.class).cancel(visit);
                result.postValue(true);
            } catch (RuntimeException failure) {
                result.postValue(false);
            }
        });
    }
}
