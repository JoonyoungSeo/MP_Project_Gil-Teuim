package com.gilteuim.logger;

import android.app.Application;

import com.google.android.material.color.DynamicColors;
import com.gilteuim.logger.collect.AppState;

public class App extends Application {
    @Override public void onCreate() {
        super.onCreate();
        DynamicColors.applyToActivitiesIfAvailable(this);
        AppState.install(this);
    }
}
