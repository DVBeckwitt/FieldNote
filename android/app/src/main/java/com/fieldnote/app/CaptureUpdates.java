package com.fieldnote.app;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;

import java.util.function.Supplier;

/** Best-effort UI updates. Foreground service admission must still succeed separately. */
final class CaptureUpdates {
    private CaptureUpdates() {}

    static void entrySaved(Context context, Uri project, String entryId) {
        broadcast(context.getApplicationContext(), new Intent(ProjectPublisher.ACTION_MEDIA_SAVED)
                .putExtra("entryId", entryId).putExtra("projectUri", project.toString()));
    }

    static void broadcast(Context context, Intent event) {
        try {
            context.sendBroadcast(event.setPackage(context.getPackageName()), "com.fieldnote.app.INTERNAL");
        } catch (RuntimeException failure) {
            Log.w("Fieldnote", "Could not announce " + event.getAction(), failure);
        }
    }

    static void post(Context context, int id, Supplier<Notification> notification) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) manager.notify(id, notification.get());
        } catch (RuntimeException failure) {
            Log.w("Fieldnote", "Could not update notification " + id, failure);
        }
    }

    static void cancel(Context context, int id) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) manager.cancel(id);
        } catch (RuntimeException failure) {
            Log.w("Fieldnote", "Could not cancel notification " + id, failure);
        }
    }
}
