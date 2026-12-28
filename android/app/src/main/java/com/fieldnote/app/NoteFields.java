package com.fieldnote.app;

import android.content.Context;
import android.os.Bundle;
import android.text.InputFilter;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.EditText;

import java.text.NumberFormat;

final class NoteFields {
    private NoteFields() {}

    static EditText create(Context context) {
        EditText field = new EditText(context);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        return field;
    }

    static void limit(EditText field, int maximum) {
        // Reject the entire insertion before Android sends the text across Binder.
        // LengthFilter would silently truncate a paste and replace the selection.
        InputFilter filter = (source, start, end, dest, from, to) -> {
            int growth = end - start - (to - from);
            if (growth <= 0 || growth <= maximum - dest.length()) return null;
            field.post(() -> showLimit(field, maximum));
            return dest.subSequence(from, to);
        };
        field.setFilters(new InputFilter[] {filter});
        field.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setMaxTextLength(maximum);
            }

            @Override public boolean performAccessibilityAction(View host, int action, Bundle arguments) {
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT && arguments != null) {
                    CharSequence text = arguments.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE);
                    if (text != null && text.length() > maximum) {
                        showLimit(field, maximum);
                        return false;
                    }
                }
                return super.performAccessibilityAction(host, action, arguments);
            }
        });
    }

    private static void showLimit(EditText field, int maximum) {
        field.setError("Text was too long. Use "
                + NumberFormat.getIntegerInstance().format(maximum) + " characters or fewer.");
    }

    static void save(Bundle draft, String key, EditText field) {
        if (field == null) return;
        draft.putString(key, field.getText().toString());
        draft.putInt(key + "Start", field.getSelectionStart());
        draft.putInt(key + "End", field.getSelectionEnd());
        if (field.hasFocus()) draft.putString("focus", key);
    }

    static void restore(Bundle draft, String key, EditText field) {
        if (draft == null || field == null) return;
        field.setText(draft.getString(key, ""));
        if (key.equals(draft.getString("focus"))) field.requestFocus();
        int start = draft.getInt(key + "Start", -1), end = draft.getInt(key + "End", -1);
        if (start >= 0 && end >= 0 && start <= field.length() && end <= field.length())
            field.setSelection(start, end);
    }
}
