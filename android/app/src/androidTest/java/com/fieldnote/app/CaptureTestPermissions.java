package com.fieldnote.app;

import android.Manifest;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelFileDescriptor;

import java.io.IOException;
import java.io.InputStream;

final class CaptureTestPermissions {
    private CaptureTestPermissions() {}

    static void grant(Instrumentation instrumentation, String... extraPermissions) throws IOException {
        Context target = instrumentation.getTargetContext();
        UiAutomation automation = instrumentation.getUiAutomation();
        grant(target, automation, Manifest.permission.RECORD_AUDIO);
        for (String permission : extraPermissions) grant(target, automation, permission);
        if (Build.VERSION.SDK_INT >= 33) grant(target, automation, Manifest.permission.POST_NOTIFICATIONS);
    }

    private static void grant(Context target, UiAutomation automation, String permission) throws IOException {
        if (target.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) return;
        if (Build.VERSION.SDK_INT >= 28) {
            automation.grantRuntimePermission(target.getPackageName(), permission);
        } else {
            String command = "pm grant " + target.getPackageName() + " " + permission;
            try (InputStream output = new ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))) {
                while (output.read() != -1) { }
            }
        }
        if (target.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED)
            throw new IOException("Could not grant the test app " + permission);
    }
}
