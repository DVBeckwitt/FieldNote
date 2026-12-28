package com.fieldnote.app;

import android.content.Context;
import android.net.Uri;
import android.widget.Button;
import android.widget.CheckBox;

final class DraftCopy {
    final CheckBox choice;
    final String projectId;

    DraftCopy(Context context, ProjectStore store, Uri destination, int ink) {
        ProjectStore.ProjectLabel project = store.knownProjectLabel(destination);
        projectId = project.id();
        choice = new CheckBox(context);
        choice.setId(R.id.confirm_draft_copy);
        choice.setTextColor(ink);
        choice.setEnabled(projectId != null);
        choice.setText(projectId == null ? "Reopen the project to save a copy, or copy the text from this draft."
                : "Save a new note in " + (project.name() == null ? "this folder" : "“" + project.name() + "”")
                        + "\n" + ProjectFiles.folderLabel(destination));
    }

    void bind(Button save) {
        save.setText("Save copy");
        save.setEnabled(false);
        choice.setOnCheckedChangeListener((view, checked) -> save.setEnabled(confirmed()));
    }

    boolean confirmed() { return projectId != null && choice.isChecked(); }
}
