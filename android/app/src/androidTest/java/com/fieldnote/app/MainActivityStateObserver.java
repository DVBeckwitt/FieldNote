package com.fieldnote.app;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;

import java.util.function.Consumer;

final class MainActivityStateObserver implements Application.ActivityLifecycleCallbacks, AutoCloseable {
    private final Application app;
    private final Consumer<Bundle> onSaved;
    private final Consumer<MainActivity> onCreated;

    MainActivityStateObserver(Context context, Consumer<Bundle> onSaved, Consumer<MainActivity> onCreated) {
        this.onSaved = onSaved;
        this.onCreated = onCreated;
        app = (Application) context.getApplicationContext();
        app.registerActivityLifecycleCallbacks(this);
    }

    @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {
        if (activity instanceof MainActivity) onSaved.accept(state);
    }

    @Override public void onActivityCreated(Activity activity, Bundle state) {
        if (activity instanceof MainActivity main && onCreated != null) onCreated.accept(main);
    }

    @Override public void onActivityStarted(Activity activity) {}
    @Override public void onActivityResumed(Activity activity) {}
    @Override public void onActivityPaused(Activity activity) {}
    @Override public void onActivityStopped(Activity activity) {}
    @Override public void onActivityDestroyed(Activity activity) {}
    @Override public void close() { app.unregisterActivityLifecycleCallbacks(this); }
}
