package com.fieldnote.app;

import static com.fieldnote.app.ProjectFiles.folderLabel;

import android.Manifest;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.provider.DocumentsContract;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.PathInterpolator;
import android.text.InputType;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Native notebook UI for working project folders and legacy imports. */
public class MainActivity extends Activity {
    private static final int PICK_CREATE = 40, PICK_DEFAULT = 41, PICK_IMPORT = 42,
            PICK_LEGACY = 43, PICK_IMPORT_DESTINATION = 44, PICK_OVERLAY = 45, PICK_SPEECH_MODEL = 46;
    private static final int PERMISSION_MIC = 50, PERMISSION_CAMERA = 51, PERMISSION_LOCATION = 52, PERMISSION_FLOATING = 53;
    private static final int PERMISSION_WATCH = 54;
    private static final long HOLD_DELAY_MS = 180;
    private static final long CAPTURE_REFRESH_MS = 250;
    private static final int TAG_PAGE_SIZE = 20;
    private static final int MIC_TARGET_DP = 96;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService localIo = Executors.newSingleThreadExecutor();
    private final ExecutorService quickIo = Executors.newSingleThreadExecutor();
    private SharedPreferences preferences;
    private ProjectStore store;
    private Uri projectUri;
    private Uri notesFilterProject;
    private String notesProjectId;
    private JSONObject project;
    private ProjectStore.VerifiedView verifiedView;
    private ProjectStore.PendingSnapshot staged;
    private ZoneId notesZone;
    private Locale notesLocale;
    private volatile long pendingRefreshGeneration;
    private ProjectPublisher.Snapshot observedPublication;
    private boolean dark, destroyed, newestFirst = true, receiverRegistered, visible, resumed, projectOperation, projectLoading;
    private int background, panel, ink, muted, accent, buttonInk, border, recordingColor;
    private int preferredMicSize, preferredMicSpacing, preferredTitleHeight;
    private boolean shortProjectLabels;
    private View recentHandle;
    private LinearLayout root, projectHeader, capturePanel, capturePage, listPage, notesHeading;
    private RecentNoteCard recentCard;
    private RecentTarget recentTarget;
    private TextView projectTitle, recordStatus, recordTitle, recordHelp, attachNotice, countLabel;
    private enum SaveAction { NONE, RETRY, REVIEW }
    private SaveAction saveAction = SaveAction.NONE;
    private TextView recentTitle, recentPreview, browseHint;
    private Button closeNotesButton, markerButton, clearNoteFilters, finishProjectButton;
    private EditText notesSearch;
    private LinearLayout searchControls, tagFilters;
    private HorizontalScrollView tagScroll;
    private List<String> noteTags = Collections.emptyList();
    private int renderedTags;
    private String searchQuery = "", selectedTag = "", observedMarkerKey, observedMarkerError;
    private boolean markersOnly;
    private int observedMarkerCount;
    private NotesScrollView notesScroll;
    private ListView entryList;
    private final NoteRows noteRows = new NoteRows();
    private NotePosition savedNotePosition;
    private boolean notePositionPending;
    private DateTimeFormatter noteDay, noteTime;
    private List<JSONObject> allNotes = Collections.emptyList();
    private List<JSONObject> matchingNotes = Collections.emptyList();
    private NoteEntries.Filter displayedFilter;
    private NoteEntries.SearchText searchText;
    private Future<?> searchPreparation;
    private boolean notesDirty = true, tagsDirty = true;
    private FrameLayout pages;
    private FrameLayout notesLayer;
    private ValueAnimator notesAnimator;
    private boolean notesDragging, notesOpening;
    private boolean notesExpanded;
    private boolean renderEntriesAfterHold;
    private MotionCaptureControls motionControls;
    private android.window.OnBackInvokedCallback notesBackCallback;
    private Uri pendingImportSource, attemptedUpgrade;
    private EntryViewer entryViewer;
    private MarkerDraft restoredMarker;
    private AlertDialog unavailableMarker;
    private AlertDialog noteDialog;
    private AlertDialog recordingDialog;
    private AlertDialog projectNameDialog;
    private final List<AlertDialog> prompts = new ArrayList<>();
    private Future<?> projectListLoad;
    private ProjectChoices preparedProjects;
    private int projectListGeneration;
    private TextView noteDestination;
    private AlertDialog settingsDialog;
    private AlertDialog recoveryDialog;
    private Future<?> captureReview;
    private SpeechModel pendingSpeechModel;
    private TranscriptionSettings transcriptionSettings;
    private static final Set<TranscriptionSettings> modelPages = Collections.newSetFromMap(new WeakHashMap<>());
    private static ModelOperation modelOperation;
    private AlertDialog watchDialog;
    private AlertDialog filesDialog;
    private InlineCamera inlineCamera;
    private FrameLayout inlineCameraContainer;
    private record DeferredCapture(Uri destination, String projectId, String mode, String entryId, boolean held,
                                   boolean metadataAllowed) {
        static DeferredCapture restore(Bundle saved) {
            String textProject = saved.getString("pendingTextProject");
            String destination = textProject != null ? textProject : saved.getString("pendingCameraProject");
            String mode = textProject != null ? "text" : saved.getString("pendingCameraMode");
            if (destination == null || mode == null) return null;
            String projectId = saved.getString("pendingCaptureProjectId", saved.getString("notesProjectId"));
            return new DeferredCapture(Uri.parse(destination), projectId, mode,
                    saved.getString(textProject != null ? "pendingTextEntry" : "pendingCameraEntry"),
                    saved.getBoolean("pendingCameraHeld"), saved.getBoolean("pendingCameraMetadata"));
        }

        void save(Bundle out) {
            out.putString("pendingCaptureProjectId", projectId);
            if ("text".equals(mode)) {
                out.putString("pendingTextProject", destination.toString());
                out.putString("pendingTextEntry", entryId);
            } else {
                out.putString("pendingCameraProject", destination.toString());
                out.putString("pendingCameraMode", mode);
                out.putString("pendingCameraEntry", entryId);
                out.putBoolean("pendingCameraHeld", held);
                out.putBoolean("pendingCameraMetadata", metadataAllowed);
            }
        }
    }
    private DeferredCapture deferredCapture;
    private record NoteTarget(Uri destination, String projectId, String name, String entryId,
                              boolean editing, boolean hasMedia, ProjectStore.EntryOrigin origin) {}
    private NoteTarget activeNote;
    private String finishingTextToken;
    private String textRecordingKey;
    private Bundle restoredNote;
    private RecordView recordButton;
    private GestureGuideView gestureGuide;
    private RecordingGesture gesture;
    private boolean touching, stopOnRelease, touchClick, startedByTouch, permissionRequest;
    private int touchPointerId = -1;
    private float touchStartX, touchStartY;
    private String pendingMicAction;
    private Uri pendingMicProject;
    private String pendingMicSession;
    private boolean pendingVideoMetadata;
    private int pendingGestureMarkers;
    private String pendingGestureMarkerEntry;
    private Uri pendingGestureMarkerProject;
    private record PhotoRequest(Uri project, String entry, boolean metadataAllowed) {}
    private final ArrayDeque<PhotoRequest> pendingPhotos = new ArrayDeque<>();
    private String nextEntryId, pendingName;
    private ProjectStore.EntryOrigin nextEntryOrigin;
    private RecordingService.State observedState;
    private RecordingService.Snapshot observedError;
    private volatile long refreshGeneration;
    // A launch request is consumed before capture starts, never replayed on ordinary resume.
    private static final int QUICK_NONE = 0, QUICK_RECORD = 1, QUICK_FLOATING = 2;
    private int quickMode;
    private final Runnable continueAfterOverlayHide = this::continueQuickCapture;
    private boolean quickResolving, quickReady, quickPermission, overlayPermissionRequest;
    private long quickGeneration;
    private Uri quickProject;
    private String quickExistingEntry;
    private final Runnable beginHeldRecording = () -> {
        if (!touching || stopOnRelease || gesture.getDirection() != RecordingGesture.Direction.NONE) return;
        if (canRecord()) { startedByTouch = true; startRecording(); }
    };
    private final BroadcastReceiver recordingReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (WatchReceiverService.ACTION_STATUS_CHANGED.equals(intent.getAction())) {
                if (watchDialog != null) watchDialog.setMessage(watchStatus());
                return;
            }
            updateRecording();
            if (ProjectPublisher.ACTION_MEDIA_SAVED.equals(intent.getAction())) refreshProject();
            if (AudioTranscriptionJob.ACTION_TRANSCRIPT_UPDATED.equals(intent.getAction()) && projectUri != null
                    && projectUri.toString().equals(intent.getStringExtra("projectUri"))) {
                if (!projectOperation && quickMode == QUICK_NONE && store.cacheNeedsRefresh(projectUri)) refreshProject();
                else refreshPendingEntries();
            }
        }
    };
    private final Runnable ticker = this::updateRecording;

    @Override public void onCreate(Bundle savedInstanceState) {
        preferences = getSharedPreferences("fieldnote", MODE_PRIVATE);
        dark = preferences.getBoolean("dark_mode", true);
        setTheme(dark ? R.style.FieldnoteDark : R.style.FieldnoteLight);
        super.onCreate(savedInstanceState);
        SpeechModels.clearInterruptedInstalls(this);
        store = new ProjectStore(this);
        io.execute(store::clearInterruptedArchiveWork);
        projectUri = store.currentProject();
        notesFilterProject = projectUri;
        if (savedInstanceState != null) {
            pendingName = savedInstanceState.getString("pendingName");
            boolean sameProject = projectUri != null && projectUri.toString().equals(savedInstanceState.getString("notesProject"));
            if (sameProject) {
                nextEntryId = savedInstanceState.getString("nextEntryId");
                nextEntryOrigin = readEntryOrigin(savedInstanceState);
                notesProjectId = savedInstanceState.getString("notesProjectId");
                String noteId = savedInstanceState.getString("readingNote");
                if (noteId != null) savedNotePosition = new NotePosition(noteId,
                        savedInstanceState.getInt("readingIndex"), savedInstanceState.getInt("readingOffset"));
            }
            deferredCapture = DeferredCapture.restore(savedInstanceState);
            // Restore old Notebook snapshots as the notes sheet; obsolete Files snapshots return to Record.
            int oldTab = savedInstanceState.getInt("activeTab", 0);
            boolean oldFiles = savedInstanceState.getInt("pageTab", oldTab == 2 ? 1 : 0) == 1;
            notesExpanded = !oldFiles && savedInstanceState.getBoolean("notesExpanded",
                    !savedInstanceState.containsKey("pageTab") && oldTab == 1);
            newestFirst = savedInstanceState.getBoolean("newestFirst", true);
            if (sameProject) {
                searchQuery = savedInstanceState.getString("searchQuery", "");
                selectedTag = savedInstanceState.getString("selectedTag", "");
                markersOnly = savedInstanceState.getBoolean("markersOnly");
            }
            String importSource = savedInstanceState.getString("pendingImportSource");
            if (importSource != null) pendingImportSource = Uri.parse(importSource);
            pendingSpeechModel = SpeechModel.fromId(savedInstanceState.getString("pendingSpeechModel"));
            String upgrade = savedInstanceState.getString("attemptedUpgrade");
            if (upgrade != null) attemptedUpgrade = Uri.parse(upgrade);
            restoredNote = savedInstanceState.getBundle("noteDraft");
            Bundle marker = savedInstanceState.getBundle("markerDraft");
            if (marker != null) restoredMarker = new MarkerDraft(marker);
            finishingTextToken = savedInstanceState.getString("finishingTextToken");
            textRecordingKey = savedInstanceState.getString("textRecordingKey");
            pendingMicAction = savedInstanceState.getString("pendingMicAction");
            pendingMicSession = savedInstanceState.getString("pendingMicSession");
            pendingGestureMarkers = savedInstanceState.getInt("pendingGestureMarkers");
            pendingGestureMarkerEntry = savedInstanceState.getString("pendingGestureMarkerEntry");
            String markerProject = savedInstanceState.getString("pendingGestureMarkerProject");
            if (markerProject != null) pendingGestureMarkerProject = Uri.parse(markerProject);
            String micProject = savedInstanceState.getString("pendingMicProject");
            if (micProject != null) pendingMicProject = Uri.parse(micProject);
            permissionRequest = savedInstanceState.getBoolean("permissionRequest");
            quickMode = savedInstanceState.getInt("quickMode", QUICK_NONE);
            quickPermission = savedInstanceState.getBoolean("quickPermission");
            overlayPermissionRequest = savedInstanceState.getBoolean("overlayPermissionRequest");
            String quickUri = savedInstanceState.getString("quickProject");
            if (quickUri != null) quickProject = Uri.parse(quickUri);
            quickExistingEntry = savedInstanceState.getString("quickExistingEntry");
        }
        palette();
        motionControls = new MotionCaptureControls(this, this::toggleRecordingFromShake);
        buildUi();
        RecordingShortcuts.publish(this);
        if (savedInstanceState == null) acceptQuickIntent(getIntent());
        else if (quickMode != QUICK_NONE) resolveQuickProject();
        else if (savedInstanceState.containsKey("projectNameDraft"))
            newProjectDialog(savedInstanceState.getParcelable("projectNameDraft"));
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        acceptQuickIntent(intent);
    }

    private void acceptQuickIntent(Intent intent) {
        int mode = RecordingShortcuts.isRecordIntent(this, intent) ? QUICK_RECORD
                : RecordingShortcuts.isOverlayIntent(this, intent) ? QUICK_FLOATING : QUICK_NONE;
        if (mode == QUICK_NONE) return;
        if (getIntent() == intent) setIntent(new Intent(this, MainActivity.class).setAction(Intent.ACTION_MAIN));
        if (quickMode != QUICK_NONE) return; // Repeated launcher taps coalesce.
        if (projectOperation || cameraWorkPending() || FloatingRecorderService.isBusyForHandoff() || permissionRequest
                || (noteDialog != null && noteDialog.isShowing()) || restoredNote != null
                || (projectNameDialog != null && projectNameDialog.isShowing())
                || restoredMarker != null || (entryViewer != null && entryViewer.editingMarker())) {
            toast("Finish the current capture or editor before quick recording.");
            return;
        }
        RecordingService.Snapshot capture = RecordingService.snapshot();
        if (capture.state == RecordingService.State.SAVING) {
            toast("Finish the current recording first.");
            return;
        }
        cancelDeferredCamera();
        quickMode = mode;
        dismissReadOnlyDialogs();
        // An existing capture keeps its identity and project, regardless of newer projects.
        quickProject = RecordingService.isRecording() ? capture.projectUri : null;
        quickExistingEntry = RecordingService.isRecording() ? capture.entryId : null;
        quickReady = false;
        showRecord();
        resolveQuickProject();
    }

    private void resolveQuickProject() {
        if (quickMode == QUICK_NONE || quickResolving || destroyed) return;
        quickResolving = true;
        quickReady = false;
        projectLoading = true;
        ++refreshGeneration;
        final long generation = ++quickGeneration;
        final Uri boundProject = quickProject;
        quickIo.execute(() -> {
            try {
                Uri destination = boundProject != null ? boundProject : store.lastCreatedProject();
                if (destination == null) throw new java.io.IOException("Create a project in Fieldnote, then use the home-screen control.");
                if (!store.isWorkingProject(destination))
                    throw new java.io.IOException("Open an editable project in Fieldnote before using quick capture.");
                // A cached index lets capture start while the provider is temporarily offline.
                JSONObject loaded = store.readCachedProject(destination);
                if (loaded == null) loaded = store.readProject(destination);
                final JSONObject ready = loaded;
                main.post(() -> {
                    if (destroyed || generation != quickGeneration || quickMode == QUICK_NONE) return;
                    if (!store.isWorkingProject(destination)) {
                        cancelQuickCapture();
                        refreshProject();
                        toast("Open an editable project in Fieldnote before using quick capture.");
                        return;
                    }
                    quickResolving = false;
                    projectLoading = false;
                    quickProject = destination;
                    quickReady = true;
                    if (!destination.equals(projectUri)) resetProjectTargets();
                    projectUri = destination;
                    updateProjectIndex(ready);
                    store.setCurrentProject(destination);
                    renderEntries();
                    refreshPendingEntries();
                    continueQuickCapture();
                });
            } catch (Exception failure) {
                main.post(() -> {
                    if (destroyed || generation != quickGeneration) return;
                    cancelQuickCapture();
                    renderEntries();
                    toast(errorMessage(failure));
                });
            }
        });
    }

    private void cancelQuickCapture() {
        main.removeCallbacks(continueAfterOverlayHide);
        if (quickResolving) projectLoading = false;
        quickMode = QUICK_NONE;
        quickProject = null;
        quickExistingEntry = null;
        quickReady = quickResolving = quickPermission = overlayPermissionRequest = false;
        ++quickGeneration;
        updateMotionControls();
    }

    private void cancelPendingPickerAndCamera() {
        cancelProjectList();
        if (deferredCapture != null && !"text".equals(deferredCapture.mode)) deferredCapture = null;
    }

    private void cancelDeferredCamera() {
        cancelPendingPickerAndCamera();
        if ("video".equals(pendingMicAction)) {
            pendingMicAction = null;
            pendingMicProject = null;
        }
    }

    private void cancelCaptureForNavigation() {
        cancelDeferredCamera();
        if (quickMode != QUICK_NONE) {
            cancelQuickCapture();
            refreshProject();
        }
    }

    private void continueQuickCapture() {
        if (quickMode == QUICK_NONE || !quickReady || quickResolving || destroyed || !visible
                || !resumed || !hasWindowFocus() || permissionRequest || overlayPermissionRequest || projectLoading) return;
        if (projectOperation || cameraWorkPending() || FloatingRecorderService.isBusyForHandoff()
                || project == null || !java.util.Objects.equals(quickProject, projectUri)) {
            cancelQuickCapture();
            toast("Quick capture could not start. Open the project and try again.");
            return;
        }
        RecordingService.Snapshot capture = RecordingService.snapshot();
        if (quickExistingEntry != null && (!RecordingService.isRecording() || !quickExistingEntry.equals(capture.entryId))) {
            cancelQuickCapture();
            toast("That recording has finished. Use Record now to start another.");
            return;
        }
        if (RecordingService.isBusy() && (!RecordingService.isRecording()
                || !java.util.Objects.equals(capture.projectUri, quickProject))) {
            cancelQuickCapture();
            toast("Finish the current recording first.");
            return;
        }
        if (quickMode == QUICK_FLOATING) {
            if (!android.provider.Settings.canDrawOverlays(this)) {
                overlayPermissionRequest = true;
                try {
                    startActivityForResult(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName())), PICK_OVERLAY);
                } catch (RuntimeException unavailable) {
                    cancelQuickCapture();
                    toast("Enable Display over other apps for Fieldnote in Android settings.");
                }
                return;
            }
            List<String> needed = new ArrayList<>();
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.RECORD_AUDIO);
            if (getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
                    && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.CAMERA);
            addFirstLocationPermission(needed);
            if (!needed.isEmpty()) {
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.POST_NOTIFICATIONS);
                permissionRequest = quickPermission = true;
                requestPermissions(needed.toArray(new String[0]), PERMISSION_FLOATING);
                return;
            }
            Uri destination = quickProject;
            cancelQuickCapture();
            if (inlineCamera != null) inlineCamera.releaseHardware();
            if (FloatingRecorderService.show(this, destination, project.optString("id"))) moveTaskToBack(true);
            return;
        }
        if (FloatingRecorderService.isShowing()) {
            // The static shortcut takes over the same original when audio already
            // exists. Hide is asynchronous: let it finish before starting fresh audio,
            // or its teardown could stop the new recording as an unlocked capture.
            if (RecordingService.isRecording()) RecordingService.lock(this);
            FloatingRecorderService.hide(this);
            main.removeCallbacks(continueAfterOverlayHide);
            main.postDelayed(continueAfterOverlayHide, 32);
            return;
        }
        if (RecordingService.isRecording()) {
            cancelQuickCapture();
            updateRecording();
            return;
        }
        if (!canRecord()) {
            if (permissionRequest) quickPermission = true;
            else cancelQuickCapture();
            return;
        }
        Uri destination = quickProject;
        cancelQuickCapture();
        clearAttachment();
        updateAttachmentNotice();
        stopPlayers();
        RecordingService.start(this, destination, UUID.randomUUID().toString(), project.optString("id"));
        RecordingService.lock(this);
        updateRecording();
    }

    private void palette() {
        background = Color.parseColor(dark ? "#0C1627" : "#F7FAFF");
        panel = Color.parseColor(dark ? "#172943" : "#E7F0FF");
        ink = Color.parseColor(dark ? "#E8F1FF" : "#17314D");
        muted = Color.parseColor(dark ? "#ABC0DB" : "#536C87");
        accent = Color.parseColor(dark ? "#91C5FF" : "#2C68B2");
        recordingColor = Color.parseColor(dark ? "#C69CFF" : "#7C3AED");
        buttonInk = Color.parseColor(dark ? "#0C2340" : "#FFFFFF");
        border = Color.parseColor(dark ? "#2A405C" : "#CEDDF1");
        getWindow().setStatusBarColor(background);
        getWindow().setNavigationBarColor(background);
        getWindow().getDecorView().setSystemUiVisibility(dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
    }

    private void buildUi() {
        boolean compact = getResources().getConfiguration().screenHeightDp <= 640;
        root = new NotebookLayout(this);
        root.setBackgroundColor(background);
        root.setPadding(dp(20), dp(8), dp(20), dp(8));
        if (Build.VERSION.SDK_INT >= 35) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                root.setPadding(dp(20) + insets.getSystemWindowInsetLeft(), dp(8) + insets.getSystemWindowInsetTop(), dp(20) + insets.getSystemWindowInsetRight(), dp(8) + insets.getSystemWindowInsetBottom());
                return insets;
            });
        }
        setContentView(root);
        projectHeader = column();
        root.addView(projectHeader);
        LinearLayout top = row();
        TextView brand = text("Fieldnote", 20, ink);
        brand.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        brand.setGravity(Gravity.CENTER_VERTICAL);
        brand.setSingleLine(true);
        brand.setEllipsize(android.text.TextUtils.TruncateAt.END);
        top.addView(brand, new LinearLayout.LayoutParams(0, dp(48), 1));
        finishProjectButton = smallButton("Finish");
        finishProjectButton.setId(R.id.finish_project_button);
        finishProjectButton.setTextColor(accent);
        finishProjectButton.setContentDescription("Finish project");
        finishProjectButton.setVisibility(View.GONE);
        finishProjectButton.setOnClickListener(v -> finishProjectDialog());
        LinearLayout.LayoutParams finishSpace = new LinearLayout.LayoutParams(-2, dp(48));
        finishSpace.setMarginEnd(dp(8));
        top.addView(finishProjectButton, finishSpace);
        ImageButton files = new ImageButton(this);
        files.setId(R.id.files_button);
        files.setImageResource(R.drawable.ic_folder);
        files.setImageTintList(ColorStateList.valueOf(accent));
        files.setPadding(dp(13), dp(13), dp(13), dp(13));
        files.setBackground(touchSurface(panel, 16, border));
        files.setContentDescription("Project files");
        files.setOnClickListener(v -> projectFiles());
        LinearLayout.LayoutParams filesSpace = new LinearLayout.LayoutParams(dp(48), dp(48));
        filesSpace.setMarginEnd(dp(8));
        top.addView(files, filesSpace);
        ImageButton settings = new ImageButton(this);
        settings.setId(R.id.settings_button);
        settings.setImageResource(R.drawable.ic_settings);
        settings.setImageTintList(ColorStateList.valueOf(accent));
        settings.setPadding(dp(13), dp(13), dp(13), dp(13));
        settings.setBackground(touchSurface(panel, 16, border));
        settings.setContentDescription("Settings");
        settings.setOnClickListener(v -> settings());
        top.addView(settings, new LinearLayout.LayoutParams(dp(48), dp(48)));
        projectHeader.addView(top);
        LinearLayout projectBar = row();
        projectBar.setGravity(Gravity.CENTER_VERTICAL);
        projectTitle = text("Choose project  ⌄", 18, ink);
        projectTitle.setId(R.id.project_title);
        projectTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        projectTitle.setMaxLines(1);
        projectTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        projectTitle.setGravity(Gravity.CENTER_VERTICAL);
        projectTitle.setMinHeight(dp(52));
        projectTitle.setPadding(dp(16), dp(12), dp(16), dp(12));
        projectTitle.setBackground(touchSurface(panel, 18, border));
        projectTitle.setContentDescription("Choose project");
        projectTitle.setOnClickListener(v -> projects());
        LinearLayout.LayoutParams projectSpace = new LinearLayout.LayoutParams(0, -2, 1);
        projectSpace.setMarginEnd(dp(8));
        projectBar.addView(projectTitle, projectSpace);
        Button newProject = smallButton("New project");
        newProject.setId(R.id.new_project_button);
        newProject.setTextColor(accent);
        newProject.setMinHeight(dp(52));
        newProject.setMinimumHeight(dp(52));
        int projectWidth = getResources().getDisplayMetrics().widthPixels - root.getPaddingLeft() - root.getPaddingRight();
        shortProjectLabels = projectTitle.getPaint().measureText(projectTitle.getText().toString())
                + newProject.getPaint().measureText(newProject.getText().toString()) + projectSpace.getMarginEnd()
                + projectTitle.getPaddingLeft() + projectTitle.getPaddingRight()
                + newProject.getPaddingLeft() + newProject.getPaddingRight() > projectWidth;
        if (shortProjectLabels) {
            projectTitle.setText("Projects ⌄");
            projectTitle.setPadding(dp(10), dp(4), dp(10), dp(4));
            newProject.setText("New");
            newProject.setContentDescription("New project");
        }
        newProject.setOnClickListener(v -> newProjectDialog());
        projectBar.addView(newProject, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams projectRow = new LinearLayout.LayoutParams(-1, -2);
        projectRow.setMargins(0, dp(compact ? 6 : 12), 0, dp(compact ? 6 : 10));
        projectHeader.addView(projectBar, projectRow);
        attachNotice = text("", 12, accent);
        attachNotice.setPadding(dp(10), dp(8), dp(10), dp(8));
        attachNotice.setBackground(shape(panel, 8, border));
        attachNotice.setVisibility(View.GONE);
        attachNotice.setOnClickListener(v -> { clearAttachment(); updateAttachmentNotice(); });
        projectHeader.addView(attachNotice);

        pages = new FrameLayout(this);
        pages.setId(R.id.capture_pages);
        pages.setClipChildren(false);
        root.addView(pages, new LinearLayout.LayoutParams(-1, 0, 1));
        capturePage = new CapturePage(this, compact);
        capturePage.setClipChildren(false);
        pages.addView(capturePage, new FrameLayout.LayoutParams(-1, -1));
        FrameLayout recordSurface = new FrameLayout(this);
        recordSurface.setClipChildren(false);
        capturePage.addView(recordSurface, new LinearLayout.LayoutParams(-1, 0, 1));
        capturePanel = new CapturePanel(this);
        capturePanel.setClipChildren(false);
        capturePanel.setGravity(Gravity.CENTER);
        recordSurface.addView(capturePanel, new FrameLayout.LayoutParams(-1, -1));
        recordStatus = text("Ready", 13, muted);
        recordStatus.setId(R.id.record_status);
        recordStatus.setGravity(Gravity.CENTER);
        recordStatus.setMaxLines(1);
        recordStatus.setEllipsize(android.text.TextUtils.TruncateAt.END);
        // The draggable circle passes behind status, keeping capture/save feedback readable.
        recordStatus.setBackground(shape(background, 8, Color.TRANSPARENT));
        recordStatus.setElevation(dp(2));
        recordStatus.setOnClickListener(v -> {
            if (touching || RecordingService.isBusy() || cameraWorkPending() || projectOperation
                    || projectLoading || quickMode != QUICK_NONE || permissionRequest) return;
            if (saveAction == SaveAction.RETRY) retryPending();
            else if (saveAction == SaveAction.REVIEW && hasOlderSaves()) {
                cancelCaptureForNavigation();
                showSettingsPage(SettingsPage.STORAGE);
                reviewUnsavedCaptures();
            }
        });
        recordStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        capturePanel.addView(recordStatus);
        recordButton = new RecordView(this);
        recordButton.setId(R.id.record_button);
        recordButton.setContentDescription("Hold to record; slide up to lock; release to save. Double tap with accessibility to start hands-free.");
        recordButton.setFocusable(true);
        recordButton.setClickable(true);
        int size = Math.min(dp(300), Math.min(getResources().getDisplayMetrics().widthPixels - dp(64),
                Math.round(getResources().getDisplayMetrics().heightPixels * .39f)));
        preferredMicSize = size;
        LinearLayout.LayoutParams recordLayout = new LinearLayout.LayoutParams(size, size);
        preferredMicSpacing = dp(compact ? 6 : 14);
        recordLayout.setMargins(0, preferredMicSpacing, 0, preferredMicSpacing);
        capturePanel.addView(recordButton, recordLayout);
        recordTitle = text("Hold to record", 22, ink);
        recordTitle.setId(R.id.record_title);
        recordTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        recordTitle.setGravity(Gravity.CENTER);
        recordTitle.setMaxLines(1);
        preferredTitleHeight = recordTitle.getPaint().getFontMetricsInt(null);
        recordTitle.setAutoSizeTextTypeUniformWithConfiguration(12, 22, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        capturePanel.addView(recordTitle);
        recordHelp = text("Slide to a feature · return to center", 12, muted);
        recordHelp.setGravity(Gravity.CENTER);
        recordHelp.setMaxLines(1);
        recordHelp.setEllipsize(android.text.TextUtils.TruncateAt.END);
        recordHelp.setPadding(0, dp(compact ? 4 : 9), 0, dp(compact ? 4 : 8));
        capturePanel.addView(recordHelp);
        markerButton = smallButton("◇  Mark moment");
        markerButton.setId(R.id.add_marker);
        markerButton.setEnabled(false);
        markerButton.setTextSize(13);
        markerButton.setMaxLines(1);
        markerButton.setEllipsize(android.text.TextUtils.TruncateAt.END);
        markerButton.setContentDescription("Add an audio marker at this moment");
        markerButton.setOnClickListener(v -> {
            if (!RecordingService.addMarker(this)) toast("Start recording to mark a moment.");
        });
        capturePanel.addView(markerButton, new LinearLayout.LayoutParams(dp(240), dp(48)));
        gesture = new RecordingGesture(dp(RecordingGesture.ACTIVATION_DISTANCE_DP), dp(RecordingGesture.HOME_RADIUS_DP));
        gestureGuide = new GestureGuideView(this, dp(RecordingGesture.ACTIVATION_DISTANCE_DP), dp(RecordingGesture.HOME_RADIUS_DP));
        gestureGuide.configureColors(accent, background, ink);
        recordSurface.addView(gestureGuide, new FrameLayout.LayoutParams(-1, -1));
        recordButton.setOnTouchListener((view, event) -> recordTouch(view, event));
        recordButton.setOnClickListener(v -> {
            if (touchClick) return;
            recordButton.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            if (RecordingService.isRecording()) stopRecordingAndVideo();
            else if (canRecord()) { startRecording(); RecordingService.lock(this); }
        });
        inlineCameraContainer = new FrameLayout(this);
        inlineCameraContainer.setId(R.id.inline_camera);
        inlineCameraContainer.setVisibility(View.GONE);
        FrameLayout.LayoutParams inlineLayout = new FrameLayout.LayoutParams(dp(160), dp(160), Gravity.TOP | Gravity.END);
        inlineLayout.topMargin = dp(6);
        recordSurface.addView(inlineCameraContainer, inlineLayout);
        inlineCamera = new InlineCamera(this, inlineCameraContainer, new InlineCamera.Listener() {
            @Override public void onStateChanged(boolean busy, boolean recording) { updateRecording(); }
            @Override public void onSaved() { refreshPendingEntries(); }
            @Override public void onError(String error) {
                // A camera failure must not steal the held microphone's touch/focus.
                if (RecordingService.isRecording()) toast(error);
                else message("Camera", error);
            }
        });
        recentCard = new RecentNoteCard(this, this::showAllNotes);
        recentCard.setDragListener(notesDragListener(true));
        recentCard.setOrientation(LinearLayout.VERTICAL);
        recentCard.setId(R.id.recent_note_card);
        recentCard.setMinimumHeight(dp(48));
        recentCard.setGravity(Gravity.CENTER_VERTICAL);
        recentCard.setBackground(touchSurface(panel, 22, border));
        recentCard.setClickable(true);
        recentCard.setFocusable(true);
        recentHandle = new View(this);
        recentHandle.setBackground(shape(dark ? Color.parseColor("#597593") : Color.parseColor("#A3BAD4"), 2, Color.TRANSPARENT));
        LinearLayout.LayoutParams handleLayout = new LinearLayout.LayoutParams(dp(30), dp(3));
        handleLayout.gravity = Gravity.CENTER_HORIZONTAL;
        recentCard.addView(recentHandle, handleLayout);
        recentTitle = text("Your latest note", 15, ink);
        recentTitle.setId(R.id.recent_note_title);
        recentTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        recentTitle.setMaxLines(1);
        recentTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        recentPreview = text("", 12, muted);
        recentPreview.setId(R.id.recent_note_preview);
        recentPreview.setMaxLines(2);
        recentPreview.setEllipsize(android.text.TextUtils.TruncateAt.END);
        recentPreview.setPadding(0, dp(5), 0, 0);
        recentCard.addView(recentTitle);
        recentCard.addView(recentPreview);
        browseHint = text("Swipe up for all notes  ↑", 11, accent);
        browseHint.setMaxLines(1);
        browseHint.setEllipsize(android.text.TextUtils.TruncateAt.END);
        browseHint.setPadding(0, dp(compact ? 3 : 7), 0, 0);
        recentCard.addView(browseHint);
        capturePage.addView(recentCard, new LinearLayout.LayoutParams(-1, -2));

        listPage = column();
        listPage.setId(R.id.notes_sheet);
        listPage.setBackgroundColor(background);
        // Clip the moving sheet to the page without clipping the microphone's existing drag.
        notesLayer = new FrameLayout(this);
        notesLayer.addView(listPage, new FrameLayout.LayoutParams(-1, -1));
        pages.addView(notesLayer, new FrameLayout.LayoutParams(-1, -1));
        closeNotesButton = smallButton(shortProjectLabels ? "↓  Back to Record" : "↓  Back to Record · swipe down");
        closeNotesButton.setId(R.id.close_notes);
        closeNotesButton.setOnClickListener(v -> closeNotes());
        listPage.addView(closeNotesButton, new LinearLayout.LayoutParams(-1, dp(44)));
        notesHeading = row();
        countLabel = text("All notes", 17, ink);
        countLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        countLabel.setGravity(Gravity.CENTER_VERTICAL);
        countLabel.setMaxLines(1);
        countLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        countLabel.setAutoSizeTextTypeUniformWithConfiguration(10, 17, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        notesHeading.addView(countLabel, new LinearLayout.LayoutParams(0, -1, 1));
        Button sort = smallButton(sortLabel());
        sort.setTextSize(11);
        if (shortProjectLabels) sort.setPadding(dp(4), 0, dp(4), 0);
        sort.setBackgroundColor(Color.TRANSPARENT);
        sort.setOnClickListener(v -> {
            newestFirst = !newestFirst;
            sort.setText(sortLabel());
            filtersChanged();
        });
        notesHeading.addView(sort, new LinearLayout.LayoutParams(dp(122), -1));
        listPage.addView(notesHeading, new LinearLayout.LayoutParams(-1, dp(44)));
        searchControls = column();
        notesSearch = NoteFields.create(this);
        notesSearch.setId(R.id.notes_search);
        notesSearch.setSingleLine(true);
        notesSearch.setTextSize(15);
        notesSearch.setTextColor(ink);
        notesSearch.setHintTextColor(muted);
        notesSearch.setHint(shortProjectLabels ? "Search notes…" : "Search notes and transcripts…");
        notesSearch.setBackground(shape(panel, 16, border));
        int searchPadding = dp(shortProjectLabels ? 4 : 10);
        notesSearch.setPadding(dp(16), searchPadding, dp(16), searchPadding);
        notesSearch.setContentDescription("Search notes, transcripts, tags and audio markers");
        notesSearch.setInputType(InputType.TYPE_CLASS_TEXT);
        notesSearch.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        notesSearch.setSaveEnabled(false);
        notesSearch.setText(searchQuery);
        NoteFields.limit(notesSearch, EntryAnnotations.TEXT_LENGTH);
        notesSearch.setSelection(notesSearch.length());
        notesSearch.setOnFocusChangeListener((v, focused) -> {
            if (focused) prepareSearch();
            else if (searchQuery.isEmpty()) releaseSearch();
        });
        notesSearch.setOnEditorActionListener((v, action, event) -> {
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) return false;
            hideSearchKeyboard();
            return true;
        });
        notesSearch.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (searchQuery.contentEquals(s)) return;
                searchQuery = s.toString();
                filtersChanged();
            }
            public void afterTextChanged(Editable value) {}
        });
        searchControls.addView(notesSearch, new LinearLayout.LayoutParams(-1, dp(50)));
        tagScroll = new HorizontalScrollView(this);
        tagScroll.setHorizontalScrollBarEnabled(false);
        tagFilters = row();
        tagScroll.addView(tagFilters);
        tagScroll.setOnScrollChangeListener((view, x, y, oldX, oldY) -> {
            if (x > oldX && x + 2 * view.getWidth() >= tagFilters.getWidth()) appendTags();
        });
        tagFilters.addOnLayoutChangeListener((view, left, topY, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (renderedTags < noteTags.size() && view.getWidth() <= tagScroll.getWidth()) {
                view.post(() -> {
                    if (view.isShown() && view.getWidth() <= tagScroll.getWidth()) appendTags();
                });
            }
        });
        searchControls.addView(tagScroll, new LinearLayout.LayoutParams(-1, dp(48)));
        listPage.addView(searchControls);
        notesScroll = new NotesScrollView(this, this::closeNotes);
        notesScroll.setDragListener(notesDragListener(false));
        notesScroll.setId(R.id.notes_scroll);
        entryList = notesScroll.entries;
        entryList.addOnLayoutChangeListener((view, left, listTop, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (project != null && entryList.getChildCount() > 0) {
                notePositionPending = false;
                savedNotePosition = null;
            }
        });
        listPage.addView(notesScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        renderPage();
        renderEntries();
    }

    private String sortLabel() {
        if (shortProjectLabels) return newestFirst ? "Newest ↓" : "Oldest ↑";
        return newestFirst ? "Newest first ↓" : "Oldest first ↑";
    }

    private void showRecord() {
        notesExpanded = false;
        hideSearchKeyboard();
        renderPage();
    }

    private void showAllNotes() {
        if (touching) return; // A held mic must retain its release event, including with a second finger.
        if (cameraWorkPending()) { toast("Finish the camera capture first."); return; }
        if (notesExpanded && !notesDragging && notesAnimator == null) return;
        cancelCaptureForNavigation();
        recentCard.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        settleNotes(true);
    }

    private void closeNotes() {
        hideSearchKeyboard();
        settleNotes(false);
    }

    private NotesDragListener notesDragListener(boolean opening) {
        return new NotesDragListener() {
            @Override public boolean onDragStart() {
                if (destroyed || touching || notesDragging || notesAnimator != null
                        || opening == notesExpanded || pages.getHeight() <= 0) return false;
                if (cameraWorkPending()) { toast("Finish the camera capture first."); return false; }
                if (opening) cancelCaptureForNavigation();
                else hideSearchKeyboard();
                notesDragging = true;
                notesOpening = opening;
                prepareNotesMotion();
                recentCard.setEnabled(opening);
                listPage.setTranslationY(opening ? pages.getHeight() : 0);
                updateNotesBackHandler();
                return true;
            }

            @Override public void onDrag(float distancePx) {
                if (!notesDragging || notesOpening != opening) return;
                float distance = Math.max(0, Math.min(pages.getHeight(), distancePx));
                listPage.setTranslationY(opening ? pages.getHeight() - distance : distance);
            }

            @Override public void onDragEnd(boolean commit) {
                if (!notesDragging || notesOpening != opening) return;
                if (commit) recentCard.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                settleNotes(commit ? opening : !opening);
            }
        };
    }

    private void prepareNotesMotion() {
        motionControls.stop();
        if (notesDirty) renderNoteList();
        capturePage.setVisibility(View.VISIBLE);
        notesLayer.setVisibility(View.VISIBLE);
        listPage.setVisibility(View.VISIBLE);
        closeNotesButton.setVisibility(View.VISIBLE);
        recordButton.setEnabled(false);
    }

    private void cancelNotesMotion() {
        notesDragging = false;
        ValueAnimator previous = notesAnimator;
        notesAnimator = null;
        if (previous != null) previous.cancel();
    }

    private void settleNotes(boolean expanded) {
        float height = pages.getHeight();
        float from = notesLayer.getVisibility() == View.VISIBLE ? listPage.getTranslationY()
                : notesExpanded ? 0 : height;
        cancelNotesMotion();
        notesExpanded = expanded;
        if (height <= 0 || !visible) { renderPage(); return; }
        prepareNotesMotion();
        recentCard.setEnabled(false);
        notesScroll.setDismissEnabled(false);
        float to = expanded ? 0 : height;
        listPage.setTranslationY(from);
        if (Math.abs(from - to) < 1) { renderPage(); return; }
        ValueAnimator animation = ValueAnimator.ofFloat(from, to);
        notesAnimator = animation;
        animation.setDuration(180 + Math.round(80 * Math.min(1f, Math.abs(from - to) / height)));
        animation.setInterpolator(new PathInterpolator(.2f, 0f, .1f, 1f));
        animation.addUpdateListener(value -> {
            if (notesAnimator == animation) listPage.setTranslationY((Float) value.getAnimatedValue());
        });
        animation.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator ended) {
                // cancel() also calls onAnimationEnd; only the current owner may settle the UI.
                if (notesAnimator != animation || destroyed) return;
                notesAnimator = null;
                renderPage();
            }
        });
        updateNotesBackHandler();
        animation.start();
    }

    private void renderPage() {
        cancelNotesMotion();
        boolean showList = notesExpanded;
        capturePage.setVisibility(showList ? View.GONE : View.VISIBLE);
        notesLayer.setVisibility(showList ? View.VISIBLE : View.GONE);
        listPage.setVisibility(showList ? View.VISIBLE : View.GONE);
        listPage.setTranslationY(0);
        recordButton.setEnabled(!showList);
        recentCard.setEnabled(!showList);
        closeNotesButton.setVisibility(notesExpanded ? View.VISIBLE : View.GONE);
        notesScroll.setDismissEnabled(notesExpanded);
        updateNotesBackHandler();
        if (showList && notesDirty) renderNoteList();
        if (!showList) {
            releaseSearch();
            if (renderedTags > TAG_PAGE_SIZE) {
                int extra = renderedTags - TAG_PAGE_SIZE;
                tagScroll.scrollTo(0, 0);
                tagFilters.removeViews(tagFilters.getChildCount() - extra, extra);
                renderedTags = TAG_PAGE_SIZE;
            }
        }
        updateMotionControls();
    }

    private void updateNotesBackHandler() {
        if (Build.VERSION.SDK_INT < 33) return;
        boolean hasNotes = notesExpanded || notesDragging || notesAnimator != null;
        if (hasNotes && notesBackCallback == null) {
            notesBackCallback = this::closeNotes;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, notesBackCallback);
        } else if (!hasNotes && notesBackCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(notesBackCallback);
            notesBackCallback = null;
        }
    }

    @Override public void onBackPressed() {
        if (notesExpanded || notesDragging || notesAnimator != null) closeNotes();
        else super.onBackPressed();
    }

    private boolean recordTouch(View view, MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (RecordingService.isBusy() && !RecordingService.isRecording()) return true;
                stopOnRelease = RecordingService.isRecording();
                if (!stopOnRelease && !captureReady()) return true;
                touching = true;
                touchPointerId = event.getPointerId(event.getActionIndex());
                startedByTouch = false;
                // Anchor every hold to the mic's layout center, independent of the
                // actual down point and the circle's press-scale animation.
                int[] micParentLocation = new int[2];
                capturePanel.getLocationOnScreen(micParentLocation);
                touchStartX = micParentLocation[0] + recordButton.getLeft() + recordButton.getWidth() / 2f;
                touchStartY = micParentLocation[1] + recordButton.getTop() + recordButton.getHeight() / 2f;
                recordButton.press(true);
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                view.getParent().requestDisallowInterceptTouchEvent(true);
                gesture.onDownAt(touchStartX, touchStartY, event.getRawX(), event.getRawY());
                int[] guideLocation = new int[2];
                gestureGuide.getLocationOnScreen(guideLocation);
                gestureGuide.begin(touchStartX - guideLocation[0], touchStartY - guideLocation[1]);
                gestureGuide.update(event.getRawX() - touchStartX, event.getRawY() - touchStartY,
                        RecordingGesture.Direction.NONE, gesture.isArmed());
                if (!stopOnRelease) main.postDelayed(beginHeldRecording, HOLD_DELAY_MS);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (touching) {
                    int pointer = event.findPointerIndex(touchPointerId);
                    if (pointer < 0) { cancelRecordTouch(view); return true; }
                    Matrix transform = new Matrix(view.getMatrix());
                    float localX = event.getX(pointer), localY = event.getY(pointer);
                    float[] delta = {localX - event.getX(), localY - event.getY()};
                    transform.mapVectors(delta);
                    // Raw indexed coordinates require API 29. Recover the owner's
                    // screen position from pointer zero on all supported versions.
                    float rawX = event.getRawX(), rawY = event.getRawY();
                    rawX += delta[0];
                    rawY += delta[1];
                    if (event.getHistorySize() > 0) {
                        // Android batches motion: a return through home may exist only in history.
                        // Capture the mic's press scale. Its parents
                        // are untransformed, so mapped local deltas recover screen-space samples.
                        for (int h = 0; h < event.getHistorySize() && touching; h++) {
                            delta[0] = event.getHistoricalX(pointer, h) - localX;
                            delta[1] = event.getHistoricalY(pointer, h) - localY;
                            transform.mapVectors(delta);
                            recordMove(view, rawX + delta[0], rawY + delta[1]);
                        }
                    }
                    recordMove(view, rawX, rawY);
                }
                return true;
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP:
                if (!touching || event.getPointerId(event.getActionIndex()) != touchPointerId) return true;
                main.removeCallbacks(beginHeldRecording);
                touching = false;
                touchPointerId = -1;
                recordButton.home();
                gestureGuide.finish();
                if (gesture.getDirection() == RecordingGesture.Direction.RIGHT && (stopOnRelease || startedByTouch))
                    stopGestureVideo();
                boolean ordinaryRelease = gesture.onUp();
                if ((stopOnRelease || startedByTouch)
                        && (ordinaryRelease || !RecordingService.snapshot().locked))
                    stopRecordingAndVideo();
                view.getParent().requestDisallowInterceptTouchEvent(false);
                touchClick = true;
                view.performClick();
                touchClick = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                cancelRecordTouch(view);
                return true;
            default: return true;
        }
    }

    private void cancelRecordTouch(View view) {
        main.removeCallbacks(beginHeldRecording);
        recordButton.home();
        gestureGuide.finish();
        if (touching && gesture.getDirection() == RecordingGesture.Direction.RIGHT && (startedByTouch || stopOnRelease))
            stopGestureVideo();
        if (touching && (startedByTouch || stopOnRelease) && !RecordingService.snapshot().locked)
            stopRecordingAndVideo();
        touching = false;
        touchPointerId = -1;
        view.getParent().requestDisallowInterceptTouchEvent(false);
    }

    private void recordMove(View view, float rawX, float rawY) {
        if (!touching) return;
        RecordingGesture.Direction before = gesture.getDirection();
        RecordingGesture.Direction direction = gesture.update(rawX, rawY);
        recordButton.follow(rawX - touchStartX, rawY - touchStartY);
        gestureGuide.update(rawX - touchStartX, rawY - touchStartY, direction, gesture.isArmed());
        if (before == RecordingGesture.Direction.RIGHT && direction != RecordingGesture.Direction.RIGHT)
            stopGestureVideo();
        if (direction != before && direction != RecordingGesture.Direction.NONE) {
            main.removeCallbacks(beginHeldRecording);
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            if (direction == RecordingGesture.Direction.UP) {
                if (!RecordingService.isRecording() && canRecord()) { startedByTouch = true; startRecording(); }
                if (RecordingService.isRecording()) RecordingService.lock(this);
            } else if (direction == RecordingGesture.Direction.MARKER) {
                addGestureMarker();
            } else {
                microphoneAction(direction == RecordingGesture.Direction.LEFT ? "photo"
                        : direction == RecordingGesture.Direction.RIGHT ? "video" : "text");
            }
        }
    }

    private void addGestureMarker() {
        RecordingService.Snapshot capture = RecordingService.snapshot();
        if (!RecordingService.isBusy()) {
            if (!canRecord()) return;
            startedByTouch = touching;
            startRecording();
            capture = RecordingService.snapshot();
        }
        if (projectUri == null || !projectUri.equals(capture.projectUri)) return;
        if (capture.state == RecordingService.State.RECORDING) {
            if (!RecordingService.addMarker(this)) toast("Audio is finishing. Mark the next recording instead.");
        } else if (capture.state == RecordingService.State.STARTING) {
            pendingGestureMarkerProject = capture.projectUri;
            pendingGestureMarkerEntry = capture.entryId;
            pendingGestureMarkers = Math.min(16, pendingGestureMarkers + 1);
        }
    }

    private void flushGestureMarkers(RecordingService.Snapshot capture) {
        if (pendingGestureMarkers == 0) return;
        boolean same = java.util.Objects.equals(pendingGestureMarkerProject, capture.projectUri)
                && java.util.Objects.equals(pendingGestureMarkerEntry, capture.entryId);
        if (same && capture.state == RecordingService.State.RECORDING) {
            while (pendingGestureMarkers > 0 && RecordingService.addMarker(this)) pendingGestureMarkers--;
        }
        if (!same || (capture.state != RecordingService.State.STARTING && capture.state != RecordingService.State.RECORDING)
                || pendingGestureMarkers == 0) {
            pendingGestureMarkers = 0;
            pendingGestureMarkerEntry = null;
            pendingGestureMarkerProject = null;
        }
    }

    private boolean restoringEditor() {
        if (restoredNote == null && restoredMarker == null) return false;
        toast("Restoring your draft…");
        return true;
    }

    private boolean captureReady() {
        if (permissionRequest || restoringEditor()) return false;
        if (quickResolving) { toast("Opening the latest project…"); return false; }
        if (FloatingRecorderService.isShowing() && quickMode != QUICK_RECORD) { toast("Use the floating mic, or close it from its notification."); return false; }
        if (projectOperation || (projectLoading && project == null)) { toast("Opening project…"); return false; }
        if (projectUri == null || project == null || !store.isWorkingProject(projectUri)) { newProjectDialog(); return false; }
        String knownId = store.knownProjectId(projectUri);
        if (knownId != null && !knownId.equals(project.optString("id"))) {
            if (!projectLoading) refreshProject();
            toast("The project in this folder changed. Check the open project before recording.");
            return false;
        }
        cancelPendingPickerAndCamera();
        return true;
    }

    private void microphoneAction(String kind) {
        if (!captureReady()) return;
        RecordingService.Snapshot snapshot = RecordingService.snapshot();
        if (RecordingService.isRecording()) {
            if (!snapshot.belongsTo(projectUri, project.optString("id"))) { toast("Return to the recording’s project first."); return; }
            if ("text".equals(kind)) {
                if (inlineCamera != null) inlineCamera.stopVideo();
                pendingMicAction = kind;
                pendingMicProject = projectUri;
                pendingMicSession = RecordingService.sessionToken(snapshot);
                // Text takes over the hold: retain every audio frame until Save/Skip.
                RecordingService.lock(this);
                return;
            }
            if ("photo".equals(kind)) {
                if (pendingPhotos.size() >= 8) { toast("Let the pending photos finish before taking more."); return; }
                pendingPhotos.addLast(new PhotoRequest(snapshot.projectUri, snapshot.entryId, MetadataCollector.enabled(this)));
                takeNextPhoto(snapshot);
                return;
            }
            if (snapshot.state == RecordingService.State.STARTING || inlineCamera.isBusy() || !pendingPhotos.isEmpty()) {
                pendingMicAction = kind;
                pendingMicProject = projectUri;
                pendingMicSession = RecordingService.sessionToken(snapshot);
                pendingVideoMetadata = MetadataCollector.enabled(this);
                return;
            }
            camera(kind, snapshot.entryId);
        } else if (RecordingService.isBusy()) toast("Wait for the current save to finish.");
        else if ("text".equals(kind)) textNote(null);
        else camera(kind, null);
    }

    private boolean canRecord() {
        if (!captureReady()) return false;
        if (cameraWorkPending()) { toast("Finish the camera capture first."); return false; }
        if (RecordingService.isBusy()) { toast("Wait for the current file to finish saving."); return false; }
        List<String> permissions = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) permissions.add(Manifest.permission.RECORD_AUDIO);
        addFirstLocationPermission(permissions);
        if (!permissions.isEmpty()) {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) permissions.add(Manifest.permission.POST_NOTIFICATIONS);
            permissionRequest = true;
            requestPermissions(permissions.toArray(new String[0]), PERMISSION_MIC);
            return false;
        }
        return true;
    }

    private void addFirstLocationPermission(List<String> permissions) {
        if (!preferences.getBoolean("metadata_enabled", true)
                || preferences.getBoolean("location_permission_asked", false)) return;
        preferences.edit().putBoolean("location_permission_asked", true).apply();
        if (MetadataCollector.hasLocationPermission(this)
                || shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION)
                || shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)) return;
        permissions.add(Manifest.permission.ACCESS_FINE_LOCATION);
        permissions.add(Manifest.permission.ACCESS_COARSE_LOCATION);
    }

    private void startRecording() {
        stopPlayers();
        String entry = nextEntryId != null ? nextEntryId : UUID.randomUUID().toString();
        clearAttachment();
        updateAttachmentNotice();
        RecordingService.start(this, projectUri, entry, project.optString("id"));
    }

    private void stopRecordingAndVideo() {
        // The recorder can become ready between its broadcast and this release.
        // Accept any startup marker on that exact capture before admitting STOP.
        flushGestureMarkers(RecordingService.snapshot());
        pendingGestureMarkers = 0;
        pendingGestureMarkerEntry = null;
        pendingGestureMarkerProject = null;
        if (!"text".equals(pendingMicAction)) {
            pendingMicAction = null;
            pendingMicProject = null;
        }
        if (deferredCapture != null && deferredCapture.held) deferredCapture = null;
        if (inlineCamera != null) inlineCamera.stopVideo();
        RecordingService.stop(this);
    }

    private void clearPendingPhotos() {
        pendingPhotos.clear();
    }

    private boolean cameraWorkPending() {
        return !pendingPhotos.isEmpty() || (inlineCamera != null && inlineCamera.isBusy());
    }

    private void takeNextPhoto(RecordingService.Snapshot capture) {
        if (pendingPhotos.isEmpty() || capture.state == RecordingService.State.STARTING
                || capture.state == RecordingService.State.SAVING || project == null
                || !visible || permissionRequest || projectOperation || inlineCamera.isBusy()) return;
        PhotoRequest request = pendingPhotos.removeFirst();
        if (!request.project.equals(projectUri) || !capture.belongsTo(projectUri, project.optString("id"))
                || !request.entry.equals(capture.entryId)) {
            clearPendingPhotos();
            return;
        }
        camera("photo", request.entry, request.metadataAllowed);
    }

    /** Leaving the video region never stops or pauses narration. */
    private void stopGestureVideo() {
        if ("video".equals(pendingMicAction)) { pendingMicAction = null; pendingMicProject = null; }
        if (deferredCapture != null && "video".equals(deferredCapture.mode)) deferredCapture = null;
        if (inlineCamera != null) inlineCamera.stopVideo();
    }

    private static void setTextIfChanged(TextView view, String text) {
        if (!android.text.TextUtils.equals(view.getText(), text)) view.setText(text);
    }

    private void requestRecordingUpdate() {
        if (!visible || destroyed) return;
        main.removeCallbacks(ticker);
        main.post(ticker);
    }

    private boolean hasOlderSaves() {
        return project != null && staged != null && staged.needsConfirmation() && staged.matches(projectUri, project);
    }

    private void updateRecording() {
        if (destroyed || recordButton == null) return;
        if (!touching && renderEntriesAfterHold) renderEntries();
        updateMotionControls();
        RecordingService.Snapshot snapshot = RecordingService.snapshot();
        flushGestureMarkers(snapshot);
        ProjectPublisher.Snapshot publication = ProjectPublisher.snapshot();
        if (observedPublication == null || publication.generation != observedPublication.generation
                || publication.pendingCount != observedPublication.pendingCount
                || publication.finalizedCount != observedPublication.finalizedCount) {
            observedPublication = publication;
            refreshPendingEntries();
        }
        boolean recording = snapshot.state == RecordingService.State.RECORDING;
        long elapsed = snapshot.elapsedMs();
        boolean starting = snapshot.state == RecordingService.State.STARTING;
        boolean saving = snapshot.state == RecordingService.State.SAVING;
        boolean errorHere = snapshot.error != null && (snapshot.projectUri == null
                || snapshot.belongsTo(projectUri, project == null ? store.knownProjectId(projectUri) : project.optString("id")));
        boolean videoRecording = inlineCamera != null && inlineCamera.isRecording();
        markerButton.setEnabled(recording);
        markerButton.setAlpha(recording ? 1f : .45f);
        setTextIfChanged(markerButton, recording && snapshot.markerCount > 0
                ? "◇  Mark moment · " + snapshot.markerCount + " · " + duration(snapshot.lastMarkerOffsetMs)
                : "◇  Mark moment");
        String markerKey = recording ? captureKey(snapshot) : "";
        if (!markerKey.equals(observedMarkerKey)) {
            observedMarkerKey = markerKey;
            observedMarkerCount = snapshot.markerCount;
        } else if (snapshot.markerCount > observedMarkerCount) {
            observedMarkerCount = snapshot.markerCount;
            markerButton.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            markerButton.announceForAccessibility("Marker " + snapshot.markerCount + " saved at " + duration(snapshot.lastMarkerOffsetMs));
        }
        if (snapshot.markerError != null && !snapshot.markerError.equals(observedMarkerError)) toast(snapshot.markerError);
        observedMarkerError = snapshot.markerError;
        recordButton.setCaptureState(recording || starting || videoRecording, (recording || starting) && snapshot.locked);
        saveAction = SaveAction.NONE;
        if (recording) {
            boolean writing = markerKey.equals(textRecordingKey);
            setTextIfChanged(recordStatus, writing ? "Recording while you write" : snapshot.locked
                    ? shakeEnabled() ? "Recording · tap or shake to save" : "Recording · tap to save"
                    : "Recording · release to save");
            setTextIfChanged(recordTitle, duration(elapsed));
            setTextIfChanged(recordHelp, writing ? "Save or skip text to finish" : !pendingPhotos.isEmpty()
                    ? "Taking photos · keep holding" : touching && !gesture.isArmed()
                    && gesture.getDirection() == RecordingGesture.Direction.NONE ? "Return to center to arm gestures"
                    : "Slide ↗ to mark · return to center to repeat");
            recordButton.setContentDescription(snapshot.locked ? "Stop and save locked recording" : "Recording. Slide up to lock or release to save.");
        } else if (starting) {
            setTextIfChanged(recordStatus, "Starting…");
            setTextIfChanged(recordTitle, "00:00");
            setTextIfChanged(recordHelp, snapshot.locked ? "Locked" : "Keep holding");
            recordButton.setContentDescription("Starting audio recording");
        } else if (saving) {
            setTextIfChanged(recordStatus, "Saving…");
            setTextIfChanged(recordTitle, "Finishing audio");
            setTextIfChanged(recordHelp, "");
            recordButton.setContentDescription("Finishing audio");
        } else if (videoRecording) {
            setTextIfChanged(recordStatus, "Recording video");
            setTextIfChanged(recordTitle, "Video recording");
            setTextIfChanged(recordHelp, "Use Stop video in the camera preview to finish");
            recordButton.setContentDescription("Video recording. Use Stop video in the camera preview to finish.");
        } else {
            String status;
            if (errorHere && snapshot.state == RecordingService.State.ERROR) status = "Capture needs attention";
            else if (publication.error != null && !publication.error.isEmpty()) {
                status = "Save needs attention · tap to retry";
                saveAction = SaveAction.RETRY;
            } else if (publication.finalizedCount > 0) status = "Saving project · " + publication.finalizedCount + " file(s) waiting";
            else if (publication.running) status = "Checking project saves…";
            else if (hasOlderSaves()) {
                status = "Review older saves · tap here";
                saveAction = SaveAction.REVIEW;
            } else if (project == null) status = shortProjectLabels ? "Choose a project" : "Choose a project to begin";
            else status = "Ready";
            setTextIfChanged(recordStatus, status);
            setTextIfChanged(recordTitle, "Hold to record");
            setTextIfChanged(recordHelp, shakeEnabled() ? "Shake to start / stop · ↗ adds a marker"
                    : "Slide ↗ to mark · return to center to repeat");
            recordButton.setContentDescription("Hold to record. Swipe diagonally upper right for an audio marker, up to lock, left for photo, right for video, down for text. Return to center to repeat. Double tap with accessibility to start hands-free.");
        }
        recordStatus.setClickable(saveAction != SaveAction.NONE);
        if (!"text".equals(pendingMicAction)) takeNextPhoto(snapshot);
        if (pendingMicAction != null && project != null && !projectOperation && visible && recording
                && ("text".equals(pendingMicAction) || (!inlineCamera.isBusy() && pendingPhotos.isEmpty()))) {
            String action = pendingMicAction;
            Uri target = pendingMicProject;
            pendingMicAction = null;
            pendingMicProject = null;
            if (target != null && target.equals(projectUri) && snapshot.belongsTo(target, project.optString("id"))
                    && pendingMicSession != null && pendingMicSession.equals(RecordingService.sessionToken(snapshot))) {
                if ("text".equals(action)) {
                    textRecordingKey = markerKey;
                    textNote(snapshot.entryId);
                }
                else camera(action, snapshot.entryId, pendingVideoMetadata);
            }
        }
        int keepScreenOn = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        boolean keepAwake = recording && !snapshot.locked;
        if (((getWindow().getAttributes().flags & keepScreenOn) != 0) != keepAwake)
            getWindow().setFlags(keepAwake ? keepScreenOn : 0, keepScreenOn);
        if (recordingDialog != null && (!errorHere || snapshot != observedError)) recordingDialog.dismiss();
        if (errorHere && snapshot != observedError && !isFinishing()) {
            observedError = snapshot;
            if (quickMode != QUICK_NONE) toast(snapshot.error);
            else {
                recordingDialog = new AlertDialog.Builder(this).setTitle("Recording")
                        .setMessage(snapshot.error).setPositiveButton("OK", null).show();
                recordingDialog.setOnDismissListener(dialog -> {
                    if (recordingDialog == dialog) recordingDialog = null;
                });
            }
        }
        if (!errorHere) observedError = null;
        if (snapshot.state != observedState) {
            if (recording) recordButton.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            boolean firstObservation = observedState == null;
            observedState = snapshot.state;
            if (!recording && !starting && !saving) {
                textRecordingKey = null;
                pendingMicAction = null;
                pendingMicProject = null;
                if (!touching) gesture.reset();
                if (!firstObservation) {
                    if (projectOperation || quickMode != QUICK_NONE) refreshPendingEntries();
                    else refreshProject();
                }
            }
        }
        main.removeCallbacks(ticker);
        if (visible && (touching || starting || recording || saving)) {
            boolean clockOnly = recording && !touching && pendingPhotos.isEmpty() && pendingMicAction == null
                    && pendingGestureMarkers == 0;
            main.postDelayed(ticker, clockOnly ? 1000 - elapsed % 1000 : CAPTURE_REFRESH_MS);
        }
    }

    private void updateAttachmentNotice() {
        attachNotice.setText(shortProjectLabels ? "Link audio · Cancel" : "Next audio note will join this entry. Tap here to cancel.");
        attachNotice.setVisibility(nextEntryId != null ? View.VISIBLE
                : touching && attachNotice.getVisibility() != View.GONE ? View.INVISIBLE : View.GONE);
    }

    private boolean shakeEnabled() {
        return motionControls != null && motionControls.isEnabled() && motionControls.isAvailable();
    }

    private boolean motionReady() {
        return shakeEnabled() && visible && resumed && !destroyed && hasWindowFocus()
                && !notesExpanded && !notesDragging && notesAnimator == null
                && project != null && !projectOperation && !permissionRequest && quickMode == QUICK_NONE
                && !FloatingRecorderService.isShowing()
                && (noteDialog == null || !noteDialog.isShowing())
                && (entryViewer == null || !entryViewer.isShowing())
                && (settingsDialog == null || !settingsDialog.isShowing())
                && (filesDialog == null || !filesDialog.isShowing());
    }

    private void updateMotionControls() {
        if (motionControls == null) return;
        if (motionReady()) motionControls.start(); else motionControls.stop();
    }

    private void toggleRecordingFromShake() {
        if (!motionReady()) return;
        RecordingService.Snapshot capture = RecordingService.snapshot();
        if (capture.state == RecordingService.State.RECORDING || capture.state == RecordingService.State.STARTING) {
            stopRecordingAndVideo();
            main.removeCallbacks(beginHeldRecording);
            touching = false;
            touchPointerId = -1;
            gesture.reset();
            gestureGuide.finish();
            recordButton.home();
            recordButton.getParent().requestDisallowInterceptTouchEvent(false);
            updateAttachmentNotice();
            recordButton.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        } else if (!RecordingService.isBusy() && !cameraWorkPending() && canRecord()) {
            startRecording();
            RecordingService.lock(this);
            recordButton.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        }
    }

    private void camera(String mode, String entryId) {
        camera(mode, entryId, MetadataCollector.enabled(this));
    }

    private void camera(String mode, String entryId, boolean metadataAllowed) {
        if (!captureReady()) return;
        if (inlineCamera.isBusy()) { toast("Finish the camera capture first."); return; }
        RecordingService.Snapshot snapshot = RecordingService.snapshot();
        if (RecordingService.isBusy() && snapshot.state != RecordingService.State.RECORDING) { toast("Wait for the current capture to finish."); return; }
        if (snapshot.state == RecordingService.State.RECORDING) {
            if (!snapshot.belongsTo(projectUri, project.optString("id"))) { toast("Return to the recording’s project first."); return; }
            entryId = snapshot.entryId;
        }
        List<String> permissions = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) permissions.add(Manifest.permission.CAMERA);
        if ("video".equals(mode) && !RecordingService.isRecording()
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                && !preferences.getBoolean("video_audio_permission_asked", false)) {
            preferences.edit().putBoolean("video_audio_permission_asked", true).apply();
            if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) permissions.add(Manifest.permission.RECORD_AUDIO);
        }
        addFirstLocationPermission(permissions);
        if (!permissions.isEmpty()) {
            deferredCapture = new DeferredCapture(projectUri, project.optString("id"), mode, entryId,
                    touching && (startedByTouch || stopOnRelease) && !snapshot.locked, metadataAllowed);
            permissionRequest = true;
            requestPermissions(permissions.toArray(new String[0]), PERMISSION_CAMERA);
            return;
        }
        stopPlayers();
        showRecord();
        inlineCamera.begin(projectUri, entryId, "video".equals(mode), project.optString("id"), metadataAllowed);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_WATCH) {
            permissionRequest = false;
            if (hasWatchPermission()) chooseWatch();
            else toast("Allow Nearby devices to receive watch recordings.");
            return;
        }
        permissionRequest = false;
        if (touching && gesture.getDirection() == RecordingGesture.Direction.RIGHT && (startedByTouch || stopOnRelease))
            stopGestureVideo();
        if (touching && (startedByTouch || stopOnRelease) && !RecordingService.snapshot().locked)
            stopRecordingAndVideo();
        touching = false;
        touchPointerId = -1;
        main.removeCallbacks(beginHeldRecording);
        recordButton.home();
        gestureGuide.finish();
        MetadataCollector.start(this);
        if ((requestCode == PERMISSION_MIC || requestCode == PERMISSION_FLOATING) && quickPermission) {
            quickPermission = false;
            boolean microphone = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            boolean camera = requestCode != PERMISSION_FLOATING || !getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
                    || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
            if (!microphone || !camera) {
                cancelQuickCapture();
                toast(!microphone ? "Microphone permission is needed to record audio." : "Camera permission is needed for the floating mic’s media gestures.");
            } else main.post(this::continueQuickCapture);
            return;
        }
        if (requestCode == PERMISSION_MIC) toast(checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ? "Microphone ready. Hold the button to record." : "Microphone permission is needed to record audio.");
        else if (requestCode == PERMISSION_CAMERA) {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                if (deferredCapture != null) continueEditors();
                else toast("Camera ready. Hold and swipe to capture.");
            } else { deferredCapture = null; toast("Camera permission is needed to take photos or video."); }
        } else if (requestCode == PERMISSION_LOCATION) {
            if (deferredCapture != null) continueEditors();
            else if (!MetadataCollector.hasLocationPermission(this))
                toast("Location access is off. You can still capture notes without location.");
            else if (!preferences.getBoolean("metadata_enabled", true))
                toast("Location access allowed. Turn on Capture metadata to include it in new captures.");
            else toast("New captures will include location when available.");
        }
    }

    private void refreshProject() {
        if (destroyed || projectOperation || quickMode != QUICK_NONE) return;
        long generation = ++refreshGeneration;
        Uri requested = store.currentProject();
        if (!java.util.Objects.equals(projectUri, requested)) {
            resetProjectTargets();
            projectUri = requested;
            project = null;
            verifiedView = null;
            renderEntries();
        }
        if (requested == null || !store.isWorkingProject(requested)) {
            projectLoading = false;
            project = null;
            verifiedView = null;
            refreshPendingEntries();
            renderEntries();
            if (requested == null) continueEditors();
            if (requested != null && pendingImportSource == null && !requested.equals(attemptedUpgrade)) {
                attemptedUpgrade = requested;
                openProject(requested, store.defaultFolder());
            }
            return;
        }
        refreshPendingEntries();
        projectLoading = true;
        ProjectStore.VerifiedView displayed = verifiedView;
        io.execute(() -> {
            if (generation != refreshGeneration) return;
            try {
                long publication = ProjectStore.publicationGeneration();
                ProjectStore.VerifiedView verified = store.refreshWorkingView(requested, displayed);
                JSONObject loaded = verified.index;
                main.post(() -> {
                    if (!destroyed && generation == refreshGeneration) {
                        if (!requested.equals(store.currentProject()) || !store.isWorkingProject(requested)) {
                            refreshProject();
                            return;
                        }
                        if (project != null && loaded.optLong("revision") < project.optLong("revision")
                                && publication != ProjectStore.publicationGeneration()) {
                            refreshProject();
                            return;
                        }
                        projectLoading = false;
                        if (verified != verifiedView || !ZoneId.systemDefault().equals(notesZone)
                                || !Locale.getDefault().equals(notesLocale)) {
                            updateProjectIndex(loaded);
                            verifiedView = verified;
                            renderEntries();
                        } else {
                            updateNoteDestination();
                            requestRecordingUpdate();
                        }
                        continueEditors();
                        continueQuickCapture();
                    }
                });
            } catch (Exception error) {
                main.post(() -> { if (!destroyed && generation == refreshGeneration) {
                    projectLoading = false;
                    cancelQuickCapture();
                    deferredCapture = null;
                    // Keep the last verified local view usable while provider access is restored.
                    renderEntries();
                    if (restoredNote != null || restoredMarker != null) continueEditors();
                    toast(errorMessage(error));
                } });
            }
        });
    }

    private void refreshPendingEntries() {
        if (destroyed) return;
        Uri requested = projectUri;
        JSONObject displayed = project;
        String displayedId = displayed == null ? null : displayed.optString("id");
        long displayedRevision = displayed == null ? 0 : displayed.optLong("revision");
        long generation = ++pendingRefreshGeneration;
        if (requested == null || !store.isWorkingProject(requested)) {
            staged = null;
            return;
        }
        localIo.execute(() -> {
            if (generation != pendingRefreshGeneration) return;
            try {
                JSONObject cached = store.readCachedUpdate(requested, displayedId, displayedRevision);
                ProjectStore.PendingSnapshot pending = store.pendingSnapshot(requested);
                main.post(() -> {
                    if (destroyed || generation != pendingRefreshGeneration || !requested.equals(projectUri)) return;
                    boolean updated = project == displayed && cached != null;
                    if (updated) updateProjectIndex(cached);
                    if (!pending.matches(requested, project)) {
                        if (updated) renderEntries();
                        if (project != null && project.optString("id").equals(store.knownProjectId(requested)))
                            refreshPendingEntries();
                        return;
                    }
                    boolean hadPending = staged != null && staged.entries().length() > 0;
                    boolean hadOlderSaves = hasOlderSaves();
                    staged = pending;
                    if (hadOlderSaves != hasOlderSaves()) requestRecordingUpdate();
                    if (updated || hadPending || pending.entries().length() > 0) renderEntries();
                });
            } catch (Exception error) {
                main.post(() -> { if (!destroyed && generation == pendingRefreshGeneration) toast(errorMessage(error)); });
            }
        });
    }

    private void clearAttachment() {
        nextEntryId = null;
        nextEntryOrigin = null;
    }

    private void resetProjectTargets() {
        clearAttachment();
        if (touching && !startedByTouch && !stopOnRelease) cancelRecordTouch(recordButton);
        if (entryViewer == null) return;
        if (entryViewer.editingMarker()) restoredMarker = entryViewer.currentMarkerDraft();
        entryViewer.dismiss();
        entryViewer = null;
    }

    private void updateProjectIndex(JSONObject loaded) {
        verifiedView = null;
        boolean replaced = project != null && (!project.optString("id").equals(loaded.optString("id"))
                || loaded.optLong("revision") < project.optLong("revision"));
        if (replaced) resetProjectTargets();
        project = loaded;
        if (replaced || (staged != null && !staged.matches(projectUri, loaded))) {
            staged = null;
            refreshPendingEntries();
        }
        if (nextEntryId != null) {
            JSONObject linked = findEntry(nextEntryId);
            if (linked == null || (nextEntryOrigin != null && !nextEntryOrigin.matches(loaded, linked))) {
                clearAttachment();
                if (touching && !startedByTouch && !stopOnRelease) cancelRecordTouch(recordButton);
            }
        }
        if (entryViewer != null) entryViewer.refreshAnnotations(projectUri, loaded);
    }

    private void renderEntries() {
        if (entryList == null) return;
        updateNoteDestination();
        requestRecordingUpdate();
        if (touching) { renderEntriesAfterHold = true; return; }
        renderEntriesAfterHold = false;
        notesZone = ZoneId.systemDefault();
        notesLocale = Locale.getDefault();
        noteDay = DateTimeFormatter.ofPattern("EEE, MMM d", notesLocale).withZone(notesZone);
        noteTime = DateTimeFormatter.ofPattern("HH:mm:ss", notesLocale).withZone(notesZone);
        String currentId = project == null ? null : project.optString("id");
        if (!java.util.Objects.equals(notesFilterProject, projectUri)
                || (notesProjectId != null && currentId != null && !notesProjectId.equals(currentId))) {
            notesFilterProject = projectUri;
            notesProjectId = null;
            clearAttachment();
            selectedTag = ""; markersOnly = false; searchQuery = "";
            if (notesSearch.length() > 0) notesSearch.setText("");
            entryList.setAdapter(null);
            savedNotePosition = null;
            notePositionPending = false;
        }
        if (currentId != null) notesProjectId = currentId;
        updateAttachmentNotice();
        finishProjectButton.setVisibility(project != null && store.isWorkingProject(projectUri) ? View.VISIBLE : View.GONE);
        projectTitle.setText(project == null ? (shortProjectLabels ? "Projects ⌄" : "Choose project  ⌄")
                : project.optString("name", "Project") + "  ⌄");
        JSONArray pending = staged != null && staged.matches(projectUri, project) ? staged.entries() : null;
        allNotes = NoteEntries.snapshot(project, pending, true);
        releaseSearch();
        renderRecent(allNotes.isEmpty() ? null : allNotes.get(0));
        tagsDirty = true;
        if (notesLayer.getVisibility() == View.VISIBLE) renderNoteList();
        else discardNoteRows();
    }

    private void discardNoteRows() {
        savedNotePosition = readingPosition();
        notesDirty = true;
        displayedFilter = null;
        matchingNotes = Collections.emptyList();
        if (entryList.getAdapter() != null) entryList.setAdapter(null);
        tagsDirty = true;
        noteTags = Collections.emptyList();
        renderedTags = 0;
        tagScroll.scrollTo(0, 0);
        tagFilters.removeAllViews();
        clearNoteFilters = null;
    }

    private void prepareSearch() {
        if (searchText != null || allNotes.isEmpty() || destroyed || !visible) return;
        NoteEntries.SearchText cache = new NoteEntries.SearchText();
        searchText = cache;
        List<JSONObject> snapshot = allNotes;
        searchPreparation = localIo.submit(() -> cache.prepare(snapshot));
    }

    private void releaseSearch() {
        if (searchPreparation != null) searchPreparation.cancel(true);
        searchPreparation = null;
        searchText = null;
    }

    private void filtersChanged() {
        savedNotePosition = null;
        notesDirty = true;
        if (notesLayer.getVisibility() == View.VISIBLE) renderNoteList(true);
    }

    private void renderNoteList() {
        renderNoteList(false);
    }

    private void renderNoteList(boolean filterChange) {
        notesDirty = false;
        if (tagsDirty) renderTagFilters(allNotes);
        clearNoteFilters.setVisibility(!searchQuery.isEmpty() || !selectedTag.isEmpty() || markersOnly ? View.VISIBLE : View.GONE);
        NotePosition position = filterChange ? null : readingPosition();
        int total = allNotes.size();
        if (project == null) {
            displayedFilter = null;
            matchingNotes = Collections.emptyList();
            countLabel.setText("All notes  ·  " + total);
        } else {
            NoteEntries.Filter filter = new NoteEntries.Filter(searchQuery, selectedTag, markersOnly, newestFirst);
            if (filter.searchesText() || notesSearch.hasFocus()) prepareSearch();
            else releaseSearch();
            NoteEntries.Filter earlier = displayedFilter;
            List<JSONObject> previous = matchingNotes;
            boolean narrower = filterChange && filter.narrows(earlier);
            matchingNotes = filter.apply(narrower ? previous : allNotes, narrower, searchText);
            displayedFilter = filter;
            countLabel.setText(filter.active() ? "Notes  ·  " + matchingNotes.size() + " of " + total : "All notes  ·  " + total);
            if (filterChange && earlier != null && previous.equals(matchingNotes)
                    && (!matchingNotes.isEmpty() || earlier.active() == filter.active())) {
                if (notePositionPending || entryList.canScrollVertically(-1)) {
                    notePositionPending = true;
                    entryList.setSelection(0);
                }
                return;
            }
        }
        if (entryList.getAdapter() == null) entryList.setAdapter(noteRows);
        else noteRows.notifyDataSetChanged();
        savedNotePosition = position;
        notePositionPending = true;
        if (position != null && !matchingNotes.isEmpty()) {
            int index = position.findIn(matchingNotes);
            entryList.setSelectionFromTop(index, position.offset - dayHeadingHeight(index));
        } else {
            entryList.setSelection(0);
        }
    }

    private record NotePosition(String id, int index, int offset) {
        int findIn(List<JSONObject> notes) {
            int fallback = Math.min(index, notes.size() - 1);
            if (!id.isEmpty() && !id.equals(notes.get(fallback).optString("id"))) {
                for (int i = 0; i < notes.size(); i++)
                    if (id.equals(notes.get(i).optString("id"))) return i;
            }
            return fallback;
        }
    }

    private NotePosition readingPosition() {
        if (notePositionPending || entryList == null || !(entryList.getChildAt(0) instanceof NoteRow row)) return savedNotePosition;
        if (!entryList.canScrollVertically(-1)) return null;
        return new NotePosition(row.entry.optString("id"), entryList.getFirstVisiblePosition(),
                row.getTop() + row.card.getTop() - entryList.getPaddingTop());
    }

    private String dayHeading(int index, Instant captured) {
        if (index > 0) {
            Instant previous = Instant.ofEpochMilli(NoteEntries.entryTime(matchingNotes.get(index - 1)));
            if (captured.atZone(notesZone).toLocalDate().equals(previous.atZone(notesZone).toLocalDate())) return "";
        }
        return noteDay.format(captured).toUpperCase(notesLocale);
    }

    private TextView dayLabel() {
        TextView date = text("", 10, muted);
        date.setLetterSpacing(.09f);
        date.setPadding(dp(3), dp(10), 0, dp(10));
        return date;
    }

    private int dayHeadingHeight(int index) {
        String label = dayHeading(index, Instant.ofEpochMilli(NoteEntries.entryTime(matchingNotes.get(index))));
        if (label.isEmpty()) return 0;
        TextView date = dayLabel();
        date.setText(label);
        int width = entryList.getWidth();
        date.measure(width == 0 ? 0 : View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), 0);
        return date.getMeasuredHeight();
    }

    private final class NoteRows extends BaseAdapter {
        @Override public int getCount() { return Math.max(1, matchingNotes.size()); }
        @Override public JSONObject getItem(int index) { return matchingNotes.isEmpty() ? null : matchingNotes.get(index); }
        @Override public long getItemId(int index) { return index; }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int index) { return matchingNotes.isEmpty() ? 1 : 0; }

        @Override public View getView(int index, View recycled, ViewGroup parent) {
            if (matchingNotes.isEmpty()) return emptyNotes();
            NoteRow row = recycled instanceof NoteRow existing ? existing : new NoteRow();
            row.bind(index);
            return row;
        }
    }

    private View emptyNotes() {
        boolean filtered = displayedFilter != null && displayedFilter.active();
        LinearLayout message = column();
        TextView heading = text(project == null ? "No project open" :
                filtered ? "No matching notes" : "No entries yet", 17, ink);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setPadding(dp(5), dp(17), dp(5), dp(10));
        message.addView(heading);
        if (filtered) {
            TextView body = text("Try another word or clear the filters.", 13, muted);
            body.setPadding(dp(5), 0, dp(5), dp(15));
            body.setLineSpacing(dp(3), 1f);
            message.addView(body);
        }
        if (project == null) {
            addAction(message, "Create a project", this::newProjectDialog);
            addAction(message, "Import project ZIP", () -> chooseFolder(PICK_IMPORT));
        }
        return message;
    }

    private final class NoteRow extends LinearLayout {
        private final TextView date = dayLabel();
        private final LinearLayout card = column();
        private final TextView time = text("", 11, muted);
        private final TextView title = text("", 16, ink);
        private final TextView details = text("", 12, accent);
        private JSONObject entry;
        private int boundIndex;

        NoteRow() {
            super(MainActivity.this);
            setOrientation(VERTICAL);
            setPadding(0, 0, 0, dp(10));
            addView(date);
            card.setPadding(dp(17), dp(15), dp(17), dp(15));
            card.setBackground(touchSurface(panel, 20, border));
            card.addView(time);
            title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            title.setMaxLines(2);
            title.setEllipsize(android.text.TextUtils.TruncateAt.END);
            title.setPadding(0, dp(8), 0, dp(6));
            card.addView(title);
            details.setPadding(0, dp(3), 0, 0);
            card.addView(details);
            card.setFocusable(true);
            card.setOnClickListener(v -> { if (current()) showEntry(entry); });
            card.setOnLongClickListener(v -> {
                if (current()) editEntry(entry.optString("id"));
                return true;
            });
            addView(card);
        }

        private boolean current() {
            return getParent() == entryList && boundIndex < matchingNotes.size() && matchingNotes.get(boundIndex) == entry;
        }

        void bind(int index) {
            boundIndex = index;
            JSONObject next = matchingNotes.get(index);
            if (entry != next) {
                card.cancelPendingInputEvents();
                card.setPressed(false);
                entry = next;
            }
            Instant captured = Instant.ofEpochMilli(NoteEntries.entryTime(entry));
            date.setText(dayHeading(index, captured));
            date.setVisibility(date.length() == 0 ? GONE : VISIBLE);
            JSONArray media = entry.optJSONArray("media");
            int size = media == null ? 0 : media.length();
            String clock = noteTime.format(captured);
            time.setText(clock + (entry.optBoolean("_pending") ? "  ·  Saving to project…"
                    : size == 0 ? "  ·  Text" : "  ·  " + size + (size == 1 ? " file" : " linked files")));
            String label = NoteEntries.entryLabel(entry);
            title.setText(label);
            String tags = NoteEntries.tagText(entry);
            int markerCount = NoteEntries.markerCount(entry);
            details.setText(tags + (!tags.isEmpty() && markerCount > 0 ? "  ·  " : "")
                    + (markerCount > 0 ? "◇ " + markerCount + (markerCount == 1 ? " marker" : " markers") : ""));
            details.setVisibility(details.length() == 0 ? GONE : VISIBLE);
            card.setContentDescription(label + ", " + clock + ", " + size + " files"
                    + (tags.isEmpty() ? "" : ", " + tags) + ", " + markerCount + " markers");
        }
    }

    private void hideSearchKeyboard() {
        if (notesSearch == null) return;
        android.view.inputmethod.InputMethodManager keyboard = getSystemService(android.view.inputmethod.InputMethodManager.class);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(notesSearch.getWindowToken(), 0);
        notesSearch.clearFocus();
    }

    private void renderTagFilters(List<JSONObject> all) {
        tagsDirty = false;
        tagScroll.scrollTo(0, 0);
        tagFilters.removeAllViews();
        Button markersFilter = smallButton(markersOnly ? "◆ Markers only" : "◇ Markers only");
        markersFilter.setId(R.id.markers_filter);
        markersFilter.setSelected(markersOnly);
        markersFilter.setContentDescription("Filter notes with audio markers");
        markersFilter.setBackground(shape(markersOnly ? accent : panel, 14, border));
        markersFilter.setTextColor(markersOnly ? buttonInk : ink);
        markersFilter.setOnClickListener(v -> { markersOnly = !markersOnly; tagsDirty = true; filtersChanged(); });
        tagFilters.addView(markersFilter);
        clearNoteFilters = smallButton("Clear filters");
        clearNoteFilters.setId(R.id.clear_note_filters);
        clearNoteFilters.setOnClickListener(v -> {
            tagsDirty = !selectedTag.isEmpty() || markersOnly;
            selectedTag = ""; markersOnly = false; searchQuery = "";
            notesSearch.setText("");
            filtersChanged();
        });
        tagFilters.addView(clearNoteFilters);
        java.util.TreeSet<String> tags = new java.util.TreeSet<>();
        for (JSONObject entry : all) {
            JSONArray values = entry.optJSONArray("tags");
            if (values != null) for (int i = 0; i < values.length(); i++) tags.add(values.optString(i));
        }
        tags.remove("");
        noteTags = new ArrayList<>(tags.size() + 1);
        if (!selectedTag.isEmpty()) {
            noteTags.add(selectedTag);
            tags.remove(selectedTag);
        }
        noteTags.addAll(tags);
        renderedTags = 0;
        appendTags();
    }

    private void appendTags() {
        int limit = Math.min(renderedTags + TAG_PAGE_SIZE, noteTags.size());
        while (renderedTags < limit) {
            String tag = noteTags.get(renderedTags++);
            Button chip = smallButton("#" + tag);
            boolean selected = tag.equalsIgnoreCase(selectedTag);
            chip.setSelected(selected);
            chip.setContentDescription("Filter tag " + tag);
            chip.setBackground(shape(selected ? accent : panel, 14, border));
            chip.setTextColor(selected ? buttonInk : ink);
            chip.setOnClickListener(v -> { selectedTag = selected ? "" : tag; tagsDirty = true; filtersChanged(); });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -1);
            params.setMargins(dp(6), 0, 0, 0);
            tagFilters.addView(chip, params);
        }
    }

    private record RecentTarget(Uri project, String projectId, String entryId, String createdAt) {}

    private void renderRecent(JSONObject entry) {
        if (recentCard == null) return;
        RecentTarget target = entry == null ? null : new RecentTarget(projectUri, notesProjectId,
                entry.optString("id"), entry.optString("createdAt"));
        if (!java.util.Objects.equals(recentTarget, target)) {
            recentCard.cancelEntryPress();
            recentTarget = target;
        }
        String label = entry == null ? "Your latest note" : NoteEntries.entryLabel(entry);
        String preview = entry == null || entry.optBoolean("_pending") ? "" : NoteEntries.preview(entry);
        recentTitle.setText(label);
        recentPreview.setText(entry == null ? "Hold to record · Swipe down to write" : clock(NoteEntries.entryTime(entry))
                + (entry.optBoolean("_pending") ? " · Saving to project…"
                : preview.isEmpty() ? " · Hold to edit" : " · " + preview));
        recentCard.setContentDescription(entry == null ? "No saved notes. Swipe up for all notes."
                : "Latest note: " + label + ". Tap to open; hold to edit; swipe up for all notes.");
        recentCard.setOnClickListener(v -> { if (entry != null) showEntry(entry); });
        recentCard.setOnLongClickListener(v -> { if (entry != null) editEntry(entry.optString("id")); return true; });
    }

    private void showEntry(JSONObject entry) {
        if (restoringEditor()) return;
        cancelCaptureForNavigation();
        if (entry.optBoolean("_pending")) { toast("This capture is safe locally and is being saved to the project."); return; }
        if (project == null || projectOperation) return;
        hideSearchKeyboard();
        Uri viewedProject = projectUri;
        if (entryViewer != null) entryViewer.dismiss();
        entryViewer = new EntryViewer(this, store, projectUri, project.optString("id"), entry, dark, (kind, entryId) -> {
            if (destroyed || project == null || projectOperation || !viewedProject.equals(projectUri)) return;
            if (RecordingService.isBusy()) { toast("Finish the current recording first."); return; }
            if ("audio".equals(kind)) {
                nextEntryId = entryId;
                nextEntryOrigin = entryOrigin(entry);
                updateAttachmentNotice();
                showRecord();
                recordButton.requestFocus();
            } else if ("text".equals(kind)) textNote(entryId);
            else camera(kind, entryId);
        }, entryId -> {
            if (!destroyed && viewedProject.equals(projectUri)) editEntry(entryId);
        });
        entryViewer.setOnAnnotationsChangedListener(() -> {
            if (!destroyed && viewedProject.equals(projectUri)) refreshProject();
        });
        entryViewer.show();
    }

    private void stopPlayers() {
        if (entryViewer != null) entryViewer.stopPlayback();
    }

    private void textNote(String entryId) {
        if (!captureReady()) return;
        if (noteDialog != null && noteDialog.isShowing()) return;
        String targetEntry = entryId == null ? UUID.randomUUID().toString() : entryId;
        List<String> permissions = new ArrayList<>();
        addFirstLocationPermission(permissions);
        if (!permissions.isEmpty()) {
            deferredCapture = new DeferredCapture(projectUri, project.optString("id"), "text", targetEntry, false, false);
            permissionRequest = true;
            requestPermissions(permissions.toArray(new String[0]), PERMISSION_LOCATION);
            return;
        }
        noteEditor(targetEntry, findEntry(targetEntry));
    }

    private JSONObject findEntry(String entryId) {
        JSONArray entries = project == null ? null : project.optJSONArray("entries");
        if (entries == null) return null;
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry != null && entryId.equals(entry.optString("id"))) return entry;
        }
        return null;
    }

    /** Resume an intended editor only after both its project and permission result are ready. */
    private void continueEditors() {
        if (!resumed || destroyed || permissionRequest || projectOperation) return;
        if (restoredNote != null && (noteDialog == null || !noteDialog.isShowing())) {
            if (projectLoading && restoredNote.getString("projectId") == null) return;
            Bundle draft = restoredNote;
            restoredNote = null;
            Uri destination = Uri.parse(draft.getString("project"));
            String projectId = draft.getString("projectId");
            if (projectId != null && projectId.trim().isEmpty()) projectId = null;
            String entryId = projectId == null && !draft.getBoolean("newCopy")
                    ? UUID.randomUUID().toString() : draft.getString("entry");
            NoteTarget target = new NoteTarget(destination, projectId,
                    draft.getString("projectName", "the original project"), entryId,
                    draft.getBoolean("editing", !draft.getString("title", "").isEmpty()),
                    projectId != null && draft.getBoolean("hasMedia"), projectId == null ? null : readEntryOrigin(draft));
            noteEditor(target, null, draft);
            return;
        }
        if (projectLoading) return;
        if (restoredMarker != null) {
            restoreMarkerEditor();
            return;
        }
        if (deferredCapture != null) {
            DeferredCapture capture = deferredCapture;
            deferredCapture = null;
            if (project == null || !capture.destination.equals(projectUri)
                    || !project.optString("id").equals(capture.projectId)) {
                toast("The project changed. Start the capture again.");
            } else if ("text".equals(capture.mode)) textNote(capture.entryId);
            else if (RecordingService.isRecording()
                    && !java.util.Objects.equals(capture.entryId, RecordingService.snapshot().entryId))
                toast("The recording changed. Start the camera capture again.");
            else camera(capture.mode, capture.entryId, capture.metadataAllowed);
            return;
        }
        if (project == null) return;
        RecordingService.Snapshot snapshot = RecordingService.snapshot();
        if (snapshot.state == RecordingService.State.RECORDING && captureKey(snapshot).equals(textRecordingKey)
                && projectUri.equals(snapshot.projectUri)
                && !captureKey(snapshot).equals(finishingTextToken) && noteDialog == null) textNote(snapshot.entryId);
    }

    private void restoreMarkerEditor() {
        MarkerDraft draft = restoredMarker;
        JSONObject entry = findEntry(draft.target.entryId());
        JSONObject audio = draft.originalAudio(projectUri, project, entry);
        if (audio != null) {
            if (unavailableMarker != null) unavailableMarker.dismiss();
            restoredMarker = null;
            showEntry(entry);
            if (draft.submissionApplied(audio)) return;
            if (entryViewer != null && entryViewer.restoreMarker(draft, audio)) return;
            restoredMarker = draft;
        }
        if (unavailableMarker != null && unavailableMarker.isShowing()) return;
        LinearLayout content = dialogColumn();
        content.addView(text("The original recording is unavailable. Copy the label below or restore the original project and tap Retry.", 15, ink));
        TextView label = text(draft.label, 17, ink);
        label.setId(EntryViewer.MARKER_LABEL_INPUT_ID);
        label.setTextIsSelectable(true);
        label.setPadding(0, dp(14), 0, dp(14));
        content.addView(label);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Unfinished audio marker")
                .setView(scroll(content)).setCancelable(false)
                .setNegativeButton("Discard label", (ignored, which) -> restoredMarker = null)
                .setPositiveButton("Retry", null).create();
        unavailableMarker = dialog;
        dialog.setOnDismissListener(ignored -> { if (unavailableMarker == dialog) unavailableMarker = null; });
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (!projectLoading) refreshProject();
        });
    }

    private void finishTextRecording(Uri destination, String entryId, String recordingKey) {
        RecordingService.Snapshot snapshot = RecordingService.snapshot();
        if (recordingKey != null && recordingKey.equals(captureKey(snapshot))
                && RecordingService.isRecording()
                && destination.equals(snapshot.projectUri) && entryId.equals(snapshot.entryId)) {
            finishingTextToken = captureKey(snapshot);
            textRecordingKey = null;
            pendingMicAction = null;
            pendingMicProject = null;
            if (inlineCamera != null) inlineCamera.stopVideo();
            RecordingService.stop(this);
        }
    }

    private String captureKey(RecordingService.Snapshot snapshot) {
        return snapshot.projectUri + "|" + snapshot.entryId + "|" + snapshot.startedElapsedRealtime;
    }

    private void editEntry(String entryId) {
        cancelCaptureForNavigation();
        if (!captureReady()) return;
        for (JSONObject entry : allNotes) if (entryId.equals(entry.optString("id"))) {
            if (entry.optBoolean("_pending")) { toast("This capture is being saved. You can edit it when saving finishes."); return; }
            noteEditor(entryId, entry);
            return;
        }
        toast("This note is no longer available.");
    }

    private ProjectStore.EntryOrigin entryOrigin(JSONObject entry) {
        return new ProjectStore.EntryOrigin(project.optLong("revision"), entry.optString("createdAt"));
    }

    private static ProjectStore.NoteVersion readNoteVersion(Bundle state) {
        return state == null ? null : new ProjectStore.NoteVersion(
                state.getString("title"), state.getString("textDigest"), state.getString("tags"));
    }

    private static void saveNoteVersion(Bundle state, String key, ProjectStore.NoteVersion version) {
        if (version == null) return;
        Bundle fields = new Bundle();
        fields.putString("title", version.title());
        fields.putString("textDigest", version.textDigest());
        fields.putString("tags", version.tags());
        state.putBundle(key, fields);
    }

    private static ProjectStore.EntryOrigin readEntryOrigin(Bundle state) {
        String createdAt = state.getString("entryCreatedAt");
        return createdAt == null ? null : new ProjectStore.EntryOrigin(state.getLong("entryRevision"), createdAt,
                readNoteVersion(state.getBundle("original")), readNoteVersion(state.getBundle("submitted")));
    }

    private static void saveEntryOrigin(Bundle state, ProjectStore.EntryOrigin origin) {
        if (origin == null) return;
        state.putString("entryCreatedAt", origin.createdAt());
        state.putLong("entryRevision", origin.revision());
        saveNoteVersion(state, "original", origin.original());
        saveNoteVersion(state, "submitted", origin.submitted());
    }

    private void noteEditor(String entryId, JSONObject existing) {
        ProjectStore.EntryOrigin origin = null;
        if (existing != null) {
            try {
                origin = new ProjectStore.EntryOrigin(project.optLong("revision"), existing.optString("createdAt"),
                        ProjectStore.NoteVersion.read(existing), null);
            } catch (IOException error) { toast(errorMessage(error)); return; }
        }
        noteEditor(new NoteTarget(projectUri, project.optString("id"), project.optString("name"), entryId,
                existing != null, hasOriginals(existing), origin), existing, null);
    }

    private static boolean hasOriginals(JSONObject entry) {
        JSONArray media = entry == null ? null : entry.optJSONArray("media");
        return media != null && media.length() > 0;
    }

    private void updateNoteDestination() {
        if (activeNote == null || activeNote.projectId == null || noteDialog == null || !noteDialog.isShowing()) return;
        boolean otherProject = !activeNote.destination.equals(projectUri) || project == null
                || !java.util.Objects.equals(activeNote.projectId, project.optString("id"));
        noteDestination.setVisibility(otherProject ? View.VISIBLE : View.GONE);
        Button save = noteDialog.getButton(AlertDialog.BUTTON_POSITIVE);
        setTextIfChanged(save, otherProject ? "Save to original" : "Save");
        save.setContentDescription(otherProject ? "Save to " + activeNote.name + " in " + folderLabel(activeNote.destination) : null);
    }

    private void noteEditor(NoteTarget target, JSONObject existing, Bundle draft) {
        cancelProjectList();
        stopPlayers();
        if (noteDialog != null) noteDialog.dismiss();
        activeNote = target;
        Uri destination = target.destination;
        String entryId = target.entryId;
        LinearLayout content = dialogColumn();
        DraftCopy copy = target.projectId == null ? new DraftCopy(this, store, destination, ink) : null;
        if (copy != null) content.addView(copy.choice);
        else {
            noteDestination = text("This draft belongs to " + target.name + ". Saving updates only that project.\n"
                    + folderLabel(destination), 14, ink);
            noteDestination.setVisibility(View.GONE);
            content.addView(noteDestination);
        }
        EditText title = null;
        if (target.editing) {
            title = NoteFields.create(this);
            title.setId(R.id.note_title_input);
            title.setHint("Name");
            title.setSingleLine(true);
            title.setTextColor(ink);
            title.setHintTextColor(muted);
            if (existing != null) title.setText(existing.optString("title"));
            content.addView(title);
        }
        EditText body = NoteFields.create(this);
        body.setId(R.id.note_text_input);
        body.setHint(target.editing ? "Add or edit text…" : "Write a note…");
        body.setTextColor(ink);
        body.setHintTextColor(muted);
        body.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        body.setGravity(Gravity.TOP);
        body.setMinLines(4);
        body.setMaxLines(10);
        body.setText(existing == null ? "" : existing.optString("text"));
        content.addView(body, new LinearLayout.LayoutParams(-1, -2));
        EditText tagsInput = NoteFields.create(this);
        tagsInput.setId(R.id.note_tags_input);
        tagsInput.setHint("Tags, separated by commas");
        tagsInput.setSingleLine(true);
        tagsInput.setTextColor(ink);
        tagsInput.setHintTextColor(muted);
        JSONArray existingTags = existing == null ? null : existing.optJSONArray("tags");
        ArrayList<String> tagValues = new ArrayList<>();
        if (existingTags != null) for (int i = 0; i < existingTags.length(); i++) tagValues.add(existingTags.optString(i));
        tagsInput.setText(String.join(", ", tagValues));
        content.addView(tagsInput, new LinearLayout.LayoutParams(-1, -2));
        content.addView(text("Tags help you find related notes. Example: apparatus, trial 2", 12, muted));
        EditText titleInput = title;
        RecordingService.Snapshot capture = RecordingService.snapshot();
        boolean textCapture = capture.state == RecordingService.State.RECORDING && captureKey(capture).equals(textRecordingKey)
                && destination.equals(capture.projectUri) && entryId.equals(capture.entryId);
        String recordingKey = textCapture ? captureKey(capture) : null;
        String heading = copy != null ? "Recover older draft" : target.editing ? "Edit note" : "Text note";
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(heading)
                .setView(scroll(content)).setPositiveButton("Save", null)
                .setNegativeButton(textCapture ? "Skip" : "Cancel", (ignored, which) -> finishTextRecording(destination, entryId, recordingKey)).create();
        noteDialog = dialog;
        dialog.setOnCancelListener(ignored -> finishTextRecording(destination, entryId, recordingKey));
        dialog.setOnDismissListener(ignored -> {
            if (noteDialog == dialog) {
                noteDialog = null;
                activeNote = null;
                noteDestination = null;
            }
        });
        dialog.setOnShowListener(ignored -> {
            Button save = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            save.setId(R.id.note_save);
            if (copy != null) copy.bind(save);
            updateNoteDestination();
            save.setOnClickListener(view -> {
                if (destroyed || noteDialog != dialog || activeNote == null) return;
                if (projectOperation) { toast("Wait for the project to finish opening."); return; }
                if (copy != null && !copy.confirmed()) return;
                String expectedId = copy == null ? target.projectId : copy.projectId;
                String value = body.getText().toString();
                String name = titleInput == null ? null : titleInput.getText().toString().trim();
                if (value.length() > EntryAnnotations.TEXT_LENGTH) { body.setError("Use 100,000 characters or fewer."); return; }
                if (name != null && name.length() > EntryAnnotations.TITLE_LENGTH) { titleInput.setError("Use 200 characters or fewer."); return; }
                JSONArray tags;
                try { tags = ProjectStore.normalizeTags(tagsInput.getText().toString()); }
                catch (Exception error) { tagsInput.setError(errorMessage(error)); return; }
                if (value.trim().isEmpty() && !target.hasMedia) { body.setError("Write some text before saving."); return; }
                ProjectStore.EntryOrigin origin = activeNote.origin;
                if (origin != null && origin.original() != null) {
                    try {
                        ProjectStore.EntryOrigin attempt = new ProjectStore.EntryOrigin(origin.revision(), origin.createdAt(),
                                origin.original(), ProjectStore.NoteVersion.of(name, value, tags));
                        activeNote = new NoteTarget(destination, target.projectId, target.name, entryId,
                                target.editing, target.hasMedia, attempt);
                    } catch (IOException error) { body.setError(errorMessage(error)); return; }
                }
                JSONObject metadata = origin != null && origin.original() != null && origin.original().textDigest() != null
                        ? null : MetadataCollector.snapshot(this);
                // Capture ends on submission, without recording the subsequent save.
                finishTextRecording(destination, entryId, recordingKey);
                projectOperation = true;
                ++refreshGeneration;
                body.setEnabled(false);
                if (copy != null) copy.choice.setEnabled(false);
                tagsInput.setEnabled(false);
                if (titleInput != null) titleInput.setEnabled(false);
                save.setEnabled(false);
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
                dialog.setCancelable(false);
                ProjectStore.EDITS.execute(() -> {
                    try {
                        store.editEntry(destination, entryId, name, value, metadata, tags, copy != null || !target.editing,
                                expectedId, origin);
                        main.post(() -> {
                            if (destroyed || !visible) CaptureUpdates.entrySaved(this, destination, entryId);
                            if (destroyed) return;
                            projectOperation = false;
                            dialog.dismiss();
                            if (projectLoading || destination.equals(projectUri)) refreshProject();
                            if (!destination.equals(projectUri)) toast("Saved to " + target.name + ".");
                        });
                    } catch (Exception error) {
                        main.post(() -> {
                            if (destroyed) return;
                            projectOperation = false;
                            body.setEnabled(true);
                            if (copy != null) copy.choice.setEnabled(true);
                            tagsInput.setEnabled(true);
                            if (titleInput != null) titleInput.setEnabled(true);
                            save.setEnabled(true);
                            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(true);
                            dialog.setCancelable(true);
                            body.setError("Save not confirmed. " + errorMessage(error));
                            if (projectLoading) refreshProject();
                        });
                    }
                });
            });
        });
        dialog.show();
        NoteFields.restore(draft, "title", title);
        NoteFields.restore(draft, "text", body);
        NoteFields.restore(draft, "tags", tagsInput);
        if (title != null) NoteFields.limit(title, EntryAnnotations.TITLE_LENGTH);
        NoteFields.limit(body, EntryAnnotations.TEXT_LENGTH);
        NoteFields.limit(tagsInput, EntryAnnotations.TEXT_LENGTH);
    }

    private record ProjectChoices(List<Uri> uris, String[] labels) {}

    private void projects() {
        if (projectListLoad != null || preparedProjects != null || quickMode != QUICK_NONE) return;
        if (cameraWorkPending()) { toast("Finish the camera capture first."); return; }
        if (projectOperation || projectLoading) { toast("Opening project…"); return; }
        if (RecordingService.isBusy()) { toast("Finish recording before switching projects."); return; }
        int generation = ++projectListGeneration;
        projectListLoad = io.submit(() -> {
            try {
                ProjectChoices choices = loadProjectChoices();
                main.post(() -> {
                    if (destroyed || generation != projectListGeneration) return;
                    projectListLoad = null;
                    preparedProjects = choices;
                    showPreparedProjects();
                });
            } catch (RuntimeException failure) {
                main.post(() -> {
                    if (destroyed || generation != projectListGeneration) return;
                    projectListLoad = null;
                    toast("Could not load saved projects. Try opening the list again.");
                });
            }
        });
    }

    private ProjectChoices loadProjectChoices() {
        List<Uri> uris = store.projects();
        List<String> names = new ArrayList<>();
        Map<String, Integer> counts = new HashMap<>();
        for (Uri uri : uris) {
            if (Thread.currentThread().isInterrupted()) return null;
            try {
                String name = store.projectListName(uri);
                if (store.isWorkingProject(uri)) {
                    names.add(name);
                    counts.merge(name, 1, Integer::sum);
                }
                else names.add(name + (store.isArchive(uri) ? "  ·  ZIP  ·  " : "  ·  Folder  ·  ") + folderLabel(uri));
            } catch (Exception error) { names.add("Unavailable · " + folderLabel(uri)); }
        }
        for (int i = 0; i < uris.size(); i++) {
            String name = names.get(i);
            if (counts.getOrDefault(name, 0) > 1) names.set(i, name + "\n" + folderLabel(uris.get(i)));
        }
        names.add("＋  Create a project");
        names.add("Import project ZIP");
        names.add("Import an old project folder");
        return new ProjectChoices(uris, names.toArray(new String[0]));
    }

    private void showPreparedProjects() {
        if (preparedProjects == null || !hasWindowFocus()) return;
        ProjectChoices choices = preparedProjects;
        preparedProjects = null;
        if (!resumed || touching || quickMode != QUICK_NONE) return;
        if (RecordingService.isBusy()) { toast("Finish recording before switching projects."); return; }
        List<Uri> uris = choices.uris;
        showPrompt(new AlertDialog.Builder(this).setTitle("Projects").setItems(choices.labels, (dialog, which) -> {
            if (cameraWorkPending()) { toast("Finish the camera capture first."); return; }
            if (RecordingService.isBusy() || projectOperation || projectLoading) { toast("Finish the current operation first."); return; }
            if (which == uris.size()) newProjectDialog();
            else if (which == uris.size() + 1) chooseFolder(PICK_IMPORT);
            else if (which == uris.size() + 2) chooseFolder(PICK_LEGACY);
            else openProject(uris.get(which), store.defaultFolder());
        }).setNegativeButton("Close", null));
    }

    private void newProjectDialog() { newProjectDialog(null); }

    private void newProjectDialog(Parcelable draft) {
        if (quickMode != QUICK_NONE || (projectNameDialog != null && projectNameDialog.isShowing())) return;
        if (cameraWorkPending()) { toast("Finish the camera capture first."); return; }
        if (projectOperation || projectLoading) { toast("Opening project…"); return; }
        if (RecordingService.isBusy()) { toast("Finish recording before creating a project."); return; }
        cancelProjectList();
        LinearLayout content = dialogColumn();
        EditText name = NoteFields.create(this);
        name.setId(R.id.project_name_input);
        name.setHint("Project name");
        name.setSingleLine(true);
        name.setTextColor(ink);
        name.setHintTextColor(muted);
        if (draft != null) name.onRestoreInstanceState(draft);
        NoteFields.limit(name, 80);
        content.addView(name);
        Uri defaultFolder = store.defaultFolder();
        TextView destination = text(defaultFolder == null ? "Choose a storage folder next." : "Default location: " + folderLabel(defaultFolder), 12, muted);
        destination.setPadding(0, dp(16), 0, dp(8));
        content.addView(destination);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Create a project").setView(content).setPositiveButton(defaultFolder == null ? "Choose folder" : "Create", null).setNeutralButton("Different folder", null).setNegativeButton("Cancel", null).create();
        projectNameDialog = dialog;
        dialog.setOnDismissListener(closed -> {
            if (projectNameDialog == closed) projectNameDialog = null;
        });
        dialog.setOnShowListener(d -> {
            View.OnClickListener create = v -> {
                if (pendingName != null) return;
                String value = name.getText().toString().trim();
                if (value.isEmpty()) { name.setError("Enter a project name"); return; }
                if (v == dialog.getButton(AlertDialog.BUTTON_NEUTRAL) || defaultFolder == null) {
                    pendingName = value;
                    if (!chooseFolder(PICK_CREATE)) pendingName = null;
                } else createProject(defaultFolder, value);
            };
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(create);
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(create);
        });
        dialog.show();
    }

    private void createProject(Uri parent, String name) {
        if (cameraWorkPending() || RecordingService.isBusy() || projectOperation) {
            toast("Finish the current operation before creating a project.");
            return;
        }
        if (projectNameDialog != null) projectNameDialog.dismiss();
        projectOperation = true;
        ++refreshGeneration;
        toast("Creating project folder…");
        io.execute(() -> {
            try {
                Uri created = store.createWorkingProject(parent, name);
                JSONObject loaded = store.readProject(created);
                if (store.defaultFolder() == null) store.setDefaultFolder(parent);
                main.post(() -> selectProject(created, loaded, "Project ready."));
            } catch (Exception error) { main.post(() -> projectOperationFailed("Could not create project", error)); }
        });
    }

    private void finishProjectDialog() {
        if (touching || !readyToFinishProject()) return;
        Uri destination = projectUri;
        String projectId = project.optString("id");
        showPrompt(new AlertDialog.Builder(this).setTitle("Finish project?")
                .setMessage("Close “" + project.optString("name", "this project")
                        + "” and keep its files in the current folder. You can reopen it from Projects to keep working.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Finish and close", (dialog, which) -> finishProject(destination, projectId)));
    }

    private boolean readyToFinishProject() {
        if (project == null || !store.isWorkingProject(projectUri)) return false;
        if (cameraWorkPending() || RecordingService.isBusy()) {
            toast("Finish the current recording first.");
            return false;
        }
        if (FloatingRecorderService.isShowing()) {
            toast("Close the floating mic first.");
            return false;
        }
        if (projectOperation || projectLoading || permissionRequest || quickMode != QUICK_NONE) {
            toast("Wait for the current operation to finish.");
            return false;
        }
        return true;
    }

    private void finishProject(Uri destination, String projectId) {
        if (!destination.equals(projectUri) || !readyToFinishProject()) return;
        if (!projectId.equals(project.optString("id"))) {
            message("Could not finish project", "This folder contains a different project. Check the open project and try again.");
            return;
        }
        projectOperation = true;
        ++refreshGeneration;
        stopPlayers();
        hideSearchKeyboard();
        toast("Finishing project…");
        io.execute(() -> {
            try {
                Uri folder = store.finishWorkingProject(destination, projectId);
                CaptureUpdates.broadcast(this, new Intent(ProjectPublisher.ACTION_MEDIA_SAVED));
                main.post(() -> {
                    if (destroyed) return;
                    projectOperation = false;
                    refreshProject();
                    showRecord();
                    message("Project finished", "Project files are saved in " + folderLabel(folder)
                            + ".\n\nReopen it from Projects to add or edit notes.");
                });
            } catch (Exception error) { main.post(() -> projectOperationFailed("Could not finish project", error)); }
        });
    }

    private boolean chooseFolder(int request) {
        if (cameraWorkPending()) { toast("Finish the camera capture first."); return false; }
        if (RecordingService.isBusy() || projectOperation || projectLoading) { toast("Wait for the current operation to finish."); return false; }
        boolean zip = request == PICK_IMPORT;
        int access = pickerAccess(request);
        Intent intent = new Intent(zip ? Intent.ACTION_OPEN_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(access | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        if (zip) {
            intent.addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/x-zip-compressed", "application/octet-stream"});
        } else intent.addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        if (store.defaultFolder() != null) intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, store.defaultFolder());
        try { startActivityForResult(intent, request); return true; }
        catch (ActivityNotFoundException error) { message("Storage picker", "Enable the system Files app to choose a location."); return false; }
    }

    private static int pickerAccess(int request) {
        int read = Intent.FLAG_GRANT_READ_URI_PERMISSION;
        return request == PICK_IMPORT || request == PICK_LEGACY ? read : read | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_SPEECH_MODEL) {
            SpeechModel model = pendingSpeechModel;
            pendingSpeechModel = null;
            if (model != null && result == RESULT_OK && data != null && data.getData() != null) {
                startModelInstall(getApplicationContext(), model, data.getData());
                if (quickMode == QUICK_NONE) showSettingsPage(SettingsPage.TRANSCRIPTION);
            }
            return;
        }
        if (request == PICK_OVERLAY) {
            overlayPermissionRequest = false;
            if (!android.provider.Settings.canDrawOverlays(this)) {
                cancelQuickCapture();
                toast("Floating mic needs Display over other apps permission.");
            } else main.post(this::continueQuickCapture);
            return;
        }
        Uri importSource = null;
        if (request == PICK_IMPORT_DESTINATION) {
            importSource = pendingImportSource;
            pendingImportSource = null;
        }
        String name = request == PICK_CREATE ? pendingName : null;
        if (request == PICK_CREATE) {
            pendingName = null;
            if (name == null || name.trim().isEmpty()) return;
        }
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        if (request != PICK_CREATE && request != PICK_DEFAULT && request != PICK_IMPORT
                && request != PICK_LEGACY && request != PICK_IMPORT_DESTINATION) return;
        Uri uri = data.getData();
        try {
            int required = pickerAccess(request);
            if ((data.getFlags() & required) != required) throw new SecurityException(required == Intent.FLAG_GRANT_READ_URI_PERMISSION
                    ? "Choose a readable source." : "Choose a readable, writable location.");
            getContentResolver().takePersistableUriPermission(uri, required);
        } catch (Exception error) { message("Storage access", errorMessage(error)); return; }
        if (request == PICK_DEFAULT) { store.setDefaultFolder(uri); toast("Default save location updated."); }
        else if (request == PICK_CREATE) createProject(uri, name);
        else if (request == PICK_IMPORT_DESTINATION) {
            if (importSource != null) openProject(importSource, uri);
        } else openProject(uri, store.defaultFolder());
    }

    private void openProject(Uri source, Uri destination) {
        if (cameraWorkPending() || RecordingService.isBusy() || projectOperation) {
            toast("Finish the current operation before opening a project.");
            return;
        }
        boolean working = store.isWorkingProject(source);
        if (!working && destination == null) {
            if (pendingImportSource != null) return;
            pendingImportSource = source;
            toast("Choose a folder for the editable project copy.");
            if (!chooseFolder(PICK_IMPORT_DESTINATION)) pendingImportSource = null;
            return;
        }
        projectOperation = true;
        ++refreshGeneration;
        if (!working) toast("Importing an editable project copy…");
        io.execute(() -> {
            try {
                Uri opened = working ? source : store.importWorkingProject(source, destination);
                JSONObject loaded = store.readProject(opened);
                if (working) store.setCurrentProject(opened);
                else if (store.defaultFolder() == null) store.setDefaultFolder(destination);
                main.post(() -> selectProject(opened, loaded, working ? null : "Project imported and ready to edit."));
            } catch (Exception error) { main.post(() -> projectOperationFailed("Could not open project", error)); }
        });
    }

    private void projectOperationFailed(String title, Exception error) {
        if (destroyed) return;
        projectLoading = false;
        projectOperation = false;
        message(title, errorMessage(error));
    }

    private void selectProject(Uri selected, JSONObject loaded, String feedback) {
        if (destroyed) return;
        projectLoading = false;
        projectOperation = false;
        if (!selected.equals(projectUri)) resetProjectTargets();
        projectUri = selected;
        updateProjectIndex(loaded);
        clearAttachment();
        showRecord();
        renderEntries();
        refreshPendingEntries();
        if (restoredNote != null || restoredMarker != null) continueEditors();
        if (feedback != null) toast(feedback);
    }

    private void projectFiles() {
        // A second finger must not steal the held microphone's release event.
        if (touching) return;
        if (cameraWorkPending()) { toast("Finish the camera capture first."); return; }
        if (projectOperation || projectLoading || permissionRequest || quickMode != QUICK_NONE) {
            toast("Wait for the project to finish opening.");
            return;
        }
        if (projectUri == null || project == null) { toast("Choose a project first."); return; }
        if (filesDialog != null && filesDialog.isShowing()) return;
        cancelProjectList();
        final Uri destination = projectUri;
        final Intent folderIntent;
        try {
            folderIntent = ProjectFiles.folderIntent(destination);
        } catch (IllegalArgumentException unavailable) {
            toast("Open a project before opening its files.");
            return;
        }
        stopPlayers();
        hideSearchKeyboard();
        LinearLayout content = dialogColumn();
        content.setId(R.id.files_dialog);
        TextView location = text(folderLabel(destination), 13, muted);
        location.setPadding(0, dp(4), 0, dp(8));
        content.addView(location);
        if (folderIntent == null) {
            content.addView(text("The project storage folder is unavailable.", 13, muted));
        }
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Project files")
                .setView(scroll(content)).setNegativeButton("Cancel", null).create();
        if (folderIntent != null) {
            addAction(content, "Open storage folder", () -> openProjectFiles(dialog, destination, folderIntent))
                    .setId(R.id.open_project_folder);
        }
        filesDialog = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (filesDialog == dialog) filesDialog = null;
            updateMotionControls();
        });
        dialog.show();
        updateMotionControls();
    }

    private void openProjectFiles(AlertDialog dialog, Uri destination, Intent intent) {
        if (destroyed || filesDialog != dialog || !destination.equals(projectUri)) return;
        if (touching || cameraWorkPending() || projectOperation || projectLoading || permissionRequest
                || quickMode != QUICK_NONE) { toast("Finish the current operation first."); return; }
        dialog.dismiss();
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException unavailable) {
            message("No file explorer available", "No installed app can open this storage folder.");
        } catch (SecurityException | IllegalArgumentException unavailable) {
            message("Files unavailable", "The storage provider could not open this location. Check access to the project folder.");
        }
    }

    private void settings() {
        if (touching) return; // A second finger must not take focus from the held microphone.
        if (settingsDialog != null && settingsDialog.isShowing()) return;
        cancelCaptureForNavigation();
        showSettingsPage(null);
    }

    private enum SettingsPage {
        RECORDING("Recording controls"), TRANSCRIPTION("Transcription"), PRIVACY("Capture privacy"),
        STORAGE("Project storage"), APPEARANCE("Appearance");

        final String title;
        SettingsPage(String title) { this.title = title; }
    }

    private void showSettingsPage(SettingsPage page) {
        LinearLayout content = dialogColumn();
        TranscriptionSettings picker = null;
        if (page == null) {
            settingsLink(content, SettingsPage.RECORDING.title, "Shake to record, widget, and shortcuts",
                    () -> showSettingsPage(SettingsPage.RECORDING)).setId(R.id.settings_recording);
            settingsLink(content, SettingsPage.TRANSCRIPTION.title, SpeechModels.selected(this).label + " selected",
                    () -> showSettingsPage(SettingsPage.TRANSCRIPTION)).setId(R.id.settings_transcription);
            settingsLink(content, "Watch recordings", "Connect or manage a paired watch", this::watchRecordings);
            settingsLink(content, SettingsPage.PRIVACY.title, "Location and sensor metadata",
                    () -> showSettingsPage(SettingsPage.PRIVACY));
            settingsLink(content, SettingsPage.STORAGE.title, "Save location, imports, and pending saves",
                    () -> showSettingsPage(SettingsPage.STORAGE)).setId(R.id.settings_storage);
            settingsLink(content, SettingsPage.APPEARANCE.title, dark ? "Dark mode on" : "Dark mode off",
                    () -> showSettingsPage(SettingsPage.APPEARANCE)).setId(R.id.settings_appearance);
            settingsHelp(content, getString(R.string.app_version_label));
        } else {
            switch (page) {
                case RECORDING -> addRecordingSettings(content);
                case TRANSCRIPTION -> picker = new TranscriptionSettings(content);
                case PRIVACY -> addPrivacySettings(content);
                case STORAGE -> addStorageSettings(content);
                case APPEARANCE -> addAppearanceSettings(content);
            }
        }
        showSettingsDialog(page == null ? "Settings" : page.title, content,
                page == null ? null : () -> showSettingsPage(null));
        transcriptionSettings = picker;
        if (picker != null) {
            modelPages.add(picker);
            picker.refresh();
        }
    }

    private void showSettingsDialog(String title, LinearLayout content, Runnable back) {
        closeModelSettings();
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle(title)
                .setView(scroll(content)).setNegativeButton("Done", null);
        if (back != null) builder.setNeutralButton("Back", (clicked, which) -> back.run());
        dismissSettings();
        AlertDialog dialog = builder.create();
        settingsDialog = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (settingsDialog == dialog) {
                cancelCaptureReview();
                settingsDialog = null;
                closeModelSettings();
            }
            updateMotionControls();
        });
        if (back != null) {
            dialog.setCanceledOnTouchOutside(false);
            dialog.setOnCancelListener(ignored -> {
                if (!destroyed && settingsDialog == dialog) back.run();
            });
        }
        dialog.show();
        updateMotionControls();
    }

    private Button settingsLink(LinearLayout content, String title, String description, Runnable open) {
        Button link = addAction(content, title, open);
        link.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        link.setMinimumHeight(dp(58));
        link.setTextSize(15);
        SpannableString label = new SpannableString(title + "\n" + description);
        label.setSpan(new StyleSpan(Typeface.BOLD), 0, title.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        label.setSpan(new RelativeSizeSpan(0.86f), title.length() + 1, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        label.setSpan(new ForegroundColorSpan(muted), title.length() + 1, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        link.setText(label);
        return link;
    }

    private TextView settingsHelp(LinearLayout content, String description) {
        TextView help = text(description, 13, muted);
        help.setPadding(0, dp(10), 0, dp(8));
        content.addView(help);
        return help;
    }

    private Switch settingsSwitch(LinearLayout content, String label, boolean checked) {
        Switch control = new Switch(this);
        control.setText(label);
        control.setTextColor(ink);
        control.setTextSize(16);
        control.setChecked(checked);
        control.setMinHeight(dp(48));
        content.addView(control);
        return control;
    }

    private void addAppearanceSettings(LinearLayout content) {
        Switch darkSwitch = settingsSwitch(content, "Dark mode", dark);
        darkSwitch.setId(R.id.dark_mode_switch);
        darkSwitch.setOnCheckedChangeListener((button, checked) -> {
            preferences.edit().putBoolean("dark_mode", checked).apply();
            dismissSettings();
            recreate();
        });
    }

    private void addPrivacySettings(LinearLayout content) {
        Switch metadata = settingsSwitch(content, "Capture metadata", preferences.getBoolean("metadata_enabled", true));
        metadata.setOnCheckedChangeListener((button, checked) -> {
            preferences.edit().putBoolean("metadata_enabled", checked).apply();
            MetadataCollector.start(this);
        });
        settingsHelp(content, "Include available location and sensor readings. Capture times are always kept.");
        addAction(content, "Allow location metadata", () -> {
            preferences.edit().putBoolean("location_permission_asked", true).apply();
            permissionRequest = true;
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, PERMISSION_LOCATION);
        });
    }

    private void addStorageSettings(LinearLayout content) {
        addAction(content, "Default save location", () -> chooseFolder(PICK_DEFAULT));
        addAction(content, "Import project ZIP", () -> chooseFolder(PICK_IMPORT));
        addAction(content, "Import an old project folder", () -> chooseFolder(PICK_LEGACY));
        addAction(content, "Retry pending saves", this::retryPending);
        addAction(content, "Review unsaved captures", this::reviewUnsavedCaptures).setId(R.id.review_unsaved_captures);
    }

    private boolean readyForRecovery() {
        if (projectOperation || projectLoading || RecordingService.isBusy() || cameraWorkPending()) {
            toast("Wait for the current recording or project operation to finish.");
            return false;
        }
        if (project == null || !store.isWorkingProject(projectUri)) {
            toast("Open the original recording project first.");
            return false;
        }
        return true;
    }

    private void dismissSettings() {
        cancelCaptureReview();
        if (settingsDialog != null) settingsDialog.dismiss();
    }

    private void cancelCaptureReview() {
        if (captureReview != null) captureReview.cancel(true);
        captureReview = null;
        if (recoveryDialog != null) recoveryDialog.dismiss();
        recoveryDialog = null;
    }

    private void showRecoveryDialog(AlertDialog.Builder builder) {
        if (destroyed || !resumed || settingsDialog == null || !settingsDialog.isShowing()) return;
        AlertDialog dialog = builder.create();
        recoveryDialog = dialog;
        dialog.setOnDismissListener(closed -> {
            if (recoveryDialog == closed) recoveryDialog = null;
        });
        dialog.show();
    }

    private void reviewUnsavedCaptures() {
        if (captureReview != null || !readyForRecovery()) return;
        AlertDialog owner = settingsDialog;
        Uri destination = projectUri;
        String projectId = project.optString("id");
        Button review = owner.findViewById(R.id.review_unsaved_captures);
        review.setEnabled(false);
        setTextIfChanged(review, "Checking captures…");
        captureReview = io.submit(() -> {
            try {
                ProjectStore.CaptureReview result = store.reviewUnsavedCaptures(destination, projectId);
                main.post(() -> {
                    if (!destroyed && resumed && owner == settingsDialog && owner.isShowing()
                            && destination.equals(projectUri) && project != null && projectId.equals(project.optString("id")))
                        showCaptureReview(result);
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (owner == settingsDialog) showRecoveryDialog(new AlertDialog.Builder(this)
                            .setTitle("Unsaved captures").setMessage(errorMessage(error)).setPositiveButton("OK", null));
                });
            } finally {
                main.post(() -> {
                    if (owner != settingsDialog) return;
                    captureReview = null;
                    review.setEnabled(true);
                    setTextIfChanged(review, "Review unsaved captures");
                });
            }
        });
    }

    private void showCaptureReview(ProjectStore.CaptureReview result) {
        List<InterruptedAudio> clips = result.clips();
        List<InterruptedCamera> cameras = result.cameras();
        List<ProjectStore.OlderCapture> older = result.older();
        String unavailable = result.unavailable() == 0 ? ""
                : "\n\nFiles that could not be verified remain on this device.";
        if (clips.isEmpty() && cameras.isEmpty() && older.isEmpty()) {
            showRecoveryDialog(new AlertDialog.Builder(this).setTitle("Unsaved captures")
                    .setMessage("No interrupted captures or older saves are available to recover in this project." + unavailable)
                    .setPositiveButton("OK", null));
            return;
        }
        DateTimeFormatter when = DateTimeFormatter.ofPattern("MMM d, yyyy · HH:mm:ss", Locale.getDefault())
                .withZone(ZoneId.systemDefault());
        String[] labels = new String[clips.size() + cameras.size() + older.size()];
        for (int i = 0; i < clips.size(); i++) {
            InterruptedAudio clip = clips.get(i);
            String length = clip.durationMs() < 10_000
                    ? String.format(Locale.getDefault(), "%.2f s", clip.durationMs() / 1000.0) : duration(clip.durationMs());
            labels[i] = "Interrupted audio · " + when.format(Instant.ofEpochMilli(clip.startedAtMs())) + " · " + length;
        }
        for (int i = 0; i < cameras.size(); i++) {
            InterruptedCamera camera = cameras.get(i);
            labels[clips.size() + i] = "Interrupted " + camera.kind() + " · "
                    + when.format(Instant.ofEpochMilli(camera.startedAtMs()))
                    + " · " + android.text.format.Formatter.formatShortFileSize(this, camera.original().bytes);
        }
        for (int i = 0; i < older.size(); i++) {
            ProjectStore.OlderCapture capture = older.get(i);
            labels[clips.size() + cameras.size() + i] = (capture.alreadySaved() ? "Saved " : "Older ") + capture.kind() + " · "
                    + when.format(Instant.ofEpochMilli(capture.startedAtMs()))
                    + " · " + android.text.format.Formatter.formatShortFileSize(this, capture.original().bytes);
        }
        String destination = project.optString("name") + "\n" + folderLabel(projectUri) + unavailable;
        if (labels.length == 1) confirmCapture(result, 0, labels[0], destination);
        else showRecoveryDialog(new AlertDialog.Builder(this).setTitle("Choose a capture")
                .setItems(labels, (dialog, which) -> {
                    if (recoveryDialog == dialog) confirmCapture(result, which, labels[which], destination);
                }).setNegativeButton("Cancel", null));
    }

    private void confirmCapture(ProjectStore.CaptureReview review, int index, String label, String destination) {
        int cameraIndex = index - review.clips().size();
        int olderIndex = cameraIndex - review.cameras().size();
        boolean interrupted = olderIndex < 0;
        boolean saved = !interrupted && review.older().get(olderIndex).alreadySaved();
        String detail = cameraIndex < 0
                ? "This recording may be incomplete. Its end time is estimated from the audio length."
                : interrupted ? "This file may be incomplete. The time shown is when you requested the capture."
                : saved ? "The original is already saved in this project. Check it again and clear the pending notice?"
                : "This file came from an older version of Fieldnote. Only save it if it belongs to this project.";
        String title = cameraIndex < 0 ? "Recover recording?" : interrupted ? "Recover capture?"
                : saved ? "Verify saved capture?" : "Save older capture?";
        showRecoveryDialog(new AlertDialog.Builder(this).setTitle(title)
                .setMessage(label + "\n\n" + detail + (saved ? "\n\n" : "\n\nSave to ") + destination)
                .setNegativeButton("Cancel", null)
                .setPositiveButton(interrupted ? "Recover" : saved ? "Verify" : "Save", (dialog, which) -> {
                    if (dialog != recoveryDialog || !resumed || !readyForRecovery()) return;
                    AlertDialog owner = settingsDialog;
                    io.execute(() -> {
                        try {
                            if (cameraIndex < 0) {
                                InterruptedAudio clip = review.clips().get(index);
                                store.recoverInterruptedAudio(clip);
                                RecordingService.acknowledgeRecovery(getApplicationContext(), clip);
                            } else if (interrupted) {
                                store.recoverInterruptedCamera(review.cameras().get(cameraIndex));
                            } else {
                                store.confirmOlderCapture(review.older().get(olderIndex));
                            }
                            main.post(() -> {
                                if (destroyed) return;
                                refreshPendingEntries();
                                toast(saved ? "Saved capture verified." : "Capture queued for saving.");
                            });
                        } catch (Exception error) {
                            main.post(() -> {
                                if (owner == settingsDialog) showRecoveryDialog(new AlertDialog.Builder(this)
                                        .setTitle("Could not recover capture").setMessage(errorMessage(error))
                                        .setPositiveButton("OK", null));
                                else if (!destroyed) toast("Capture recovery failed. " + errorMessage(error));
                            });
                        }
                    });
                }));
    }

    private void addRecordingSettings(LinearLayout content) {
        Switch motion = settingsSwitch(content, "Shake to record", motionControls.isEnabled());
        motion.setId(R.id.motion_controls_switch);
        motion.setOnCheckedChangeListener((view, enabled) -> {
            motionControls.setEnabled(enabled);
            updateRecording();
        });
        settingsHelp(content, "Shake once to start. Shake again to stop. Works while Record is open.");
        if (!motionControls.isAvailable())
            settingsHelp(content, "An acceleration sensor is unavailable. Touch controls still work.");
        addAction(content, "Add Record now shortcut", () -> localIo.execute(() -> {
            boolean accepted = RecordingShortcuts.requestPin(this);
            main.post(() -> { if (!destroyed) toast(accepted ? "Confirm the shortcut in your launcher." : "Long-press the Fieldnote app icon to find Record now."); });
        })).setId(R.id.add_record_shortcut);
        addAction(content, "Add Floating mic shortcut", () -> localIo.execute(() -> {
            boolean accepted = RecordingShortcuts.requestPinFloating(this);
            main.post(() -> { if (!destroyed) toast(accepted ? "Confirm the shortcut in your launcher." : "Long-press the Fieldnote app icon to find Floating mic."); });
        })).setId(R.id.add_floating_shortcut);
        addAction(content, "Add recording widget", () -> localIo.execute(() -> {
            boolean accepted = RecordingWidget.requestPin(this);
            main.post(() -> { if (!destroyed) toast(accepted ? "Confirm the widget in your launcher." : "Add Recorder from your launcher’s widget picker."); });
        }));
        addAction(content, "Show floating mic", () -> acceptQuickIntent(RecordingShortcuts.overlayIntent(this)));
        settingsHelp(content, "Tap the Recorder widget to start or stop audio in your current project. Record now opens Fieldnote and starts audio in your last-created project.");
        settingsHelp(content, "Floating mic uses your last-created project and keeps the swipe controls over other apps. It needs Display over other apps permission.");
    }

    private void showModelInstall(SpeechModel model) {
        if (model.downloadUrl == null) return;
        LinearLayout content = dialogColumn();
        settingsHelp(content, model.description);
        settingsHelp(content, "Download and extract the model outside Fieldnote. Then choose the folder named "
                + model.id + ". Fieldnote keeps its own installed copy, so allow space for both folders.");
        addAction(content, "Download model in browser", () -> {
            Intent download = new Intent(Intent.ACTION_VIEW, Uri.parse(model.downloadUrl)).addCategory(Intent.CATEGORY_BROWSABLE);
            try { startActivity(download); }
            catch (ActivityNotFoundException unavailable) {
                message("Browser unavailable", "Download and extract the model on another device, then copy its folder to this phone.\n\n" + model.downloadUrl);
            }
        });
        addAction(content, "Choose model folder", () -> chooseSpeechModelFolder(model));
        showSettingsDialog(model.label, content, () -> showSettingsPage(SettingsPage.TRANSCRIPTION));
    }

    private void chooseSpeechModelFolder(SpeechModel model) {
        if (pendingSpeechModel != null) return;
        if (changingModels()) {
            showSettingsPage(SettingsPage.TRANSCRIPTION);
            return;
        }
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        pendingSpeechModel = model;
        try { startActivityForResult(picker, PICK_SPEECH_MODEL); }
        catch (ActivityNotFoundException unavailable) {
            pendingSpeechModel = null;
            message("Folder picker unavailable", "Enable the system Files app to choose the extracted model folder.");
        }
    }

    private static void startModelInstall(Context app, SpeechModel model, Uri source) {
        if (SpeechModels.isReady(app, model) || changingModels()) return;
        ModelOperation operation = startModelOperation(model, false);
        new Thread(() -> {
            String error = null;
            try { SpeechModels.install(app, model, source, operation::progress); }
            catch (IOException failure) {
                error = failure.getMessage() == null ? "Choose the extracted Vosk model folder and try again." : failure.getMessage();
            } catch (RuntimeException unavailable) {
                error = "Could not read or install the model. Choose the extracted folder and try again.";
            } finally { operation.finish(error); }
        }, "Fieldnote-model-install").start();
    }

    private static boolean changingModels() {
        return modelOperation != null && !modelOperation.finished;
    }

    private static ModelOperation startModelOperation(SpeechModel model, boolean removal) {
        modelOperation = new ModelOperation(model, removal);
        for (TranscriptionSettings page : modelPages) page.refresh();
        return modelOperation;
    }

    private static final class ModelOperation {
        private final Handler ui = new Handler(Looper.getMainLooper());
        final SpeechModel model;
        final boolean removal;
        volatile int percent = -1;
        boolean finished;
        String error;

        ModelOperation(SpeechModel model, boolean removal) {
            this.model = model;
            this.removal = removal;
        }

        void progress(int value) {
            if (value == percent) return;
            percent = value;
            ui.post(() -> {
                if (modelOperation != this || finished) return;
                for (TranscriptionSettings page : modelPages) page.updateProgress();
            });
        }

        void finishCleanup(IOException failure) {
            String message = failure == null ? null : failure.getMessage();
            if (failure != null && message == null) message = "Check the phone’s storage and try again.";
            finish(message);
        }

        void finish(String failure) {
            ui.post(() -> {
                error = failure;
                finished = true;
                for (TranscriptionSettings page : modelPages) page.refresh();
            });
        }
    }

    private void closeModelSettings() {
        if (transcriptionSettings != null) modelPages.remove(transcriptionSettings);
        transcriptionSettings = null;
    }

    private final class TranscriptionSettings {
        private final TextView status;
        private final ProgressBar progress;
        private final List<ModelChoice> choices = new ArrayList<>();

        TranscriptionSettings(LinearLayout content) {
            settingsHelp(content, "Choose a model for new transcriptions. Recognition runs offline on this phone.");
            status = text("", 14, ink);
            status.setPadding(0, dp(6), 0, dp(8));
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            content.addView(status);
            progress = new ProgressBar(MainActivity.this, null, android.R.attr.progressBarStyleHorizontal);
            progress.setContentDescription("Model installation progress");
            content.addView(progress, new LinearLayout.LayoutParams(-1, dp(8)));
            for (SpeechModel model : SpeechModel.values()) {
                RadioButton option = new RadioButton(MainActivity.this);
                option.setText(model.label);
                option.setTextColor(ink);
                option.setTextSize(16);
                option.setMinHeight(dp(48));
                option.setOnClickListener(view -> {
                    if (changingModels() && modelOperation.model == model) return;
                    if (AudioTranscriptionJob.awaitingRecovery(MainActivity.this, model)) {
                        refresh();
                        message("Recovering speech model", "Wait for the interrupted model load to be processed, then try again.");
                        return;
                    }
                    if (SpeechModels.isReady(MainActivity.this, model)
                            && SpeechModels.isSupported(MainActivity.this, model)) SpeechModels.select(MainActivity.this, model);
                    if (modelOperation != null && modelOperation.finished) modelOperation = null;
                    for (TranscriptionSettings page : modelPages) page.refresh();
                });
                content.addView(option);
                TextView details = settingsHelp(content, model.description);
                Button action = model == SpeechModel.SMALL
                        ? addAction(content, "Clear Small cache", () -> confirmRemoval(model))
                        : addAction(content, "Get " + model.label, () -> showModelInstall(model));
                choices.add(new ModelChoice(model, option, details, action));
            }
        }

        private void confirmRemoval(SpeechModel model) {
            String size = android.text.format.Formatter.formatShortFileSize(MainActivity.this, model.installedBytes);
            boolean cache = model == SpeechModel.SMALL;
            String description = cache
                    ? "Free about " + size + ". Small stays available offline. The next transcription with Small will need "
                            + "this space again and may take longer to start. Your recordings and transcripts are unchanged."
                    : "Free about " + size + " by removing Fieldnote’s installed copy. Your recordings, transcripts, "
                            + "downloads and extracted folders are unchanged. You can install the model again later.";
            showPrompt(new AlertDialog.Builder(MainActivity.this)
                    .setTitle(cache ? "Clear the " + model.label + " cache?" : "Remove " + model.label + "?")
                    .setMessage(description)
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton(cache ? "Clear" : "Remove", (dialog, which) -> {
                        if (destroyed || !resumed || transcriptionSettings != this || changingModels()
                                || settingsDialog == null || !settingsDialog.isShowing()) return;
                        ModelOperation operation = startModelOperation(model, true);
                        if (cache) AudioTranscriptionJob.clearSmallCache(getApplicationContext(), operation::finishCleanup);
                        else AudioTranscriptionJob.removeUnusedModel(getApplicationContext(), model, operation::finishCleanup);
                    }));
        }

        void updateProgress() {
            int percent = modelOperation.percent;
            progress.setIndeterminate(percent < 0);
            if (percent >= 0) progress.setProgress(percent);
        }

        void refresh() {
            ModelOperation operation = modelOperation;
            boolean busy = changingModels();
            String message = "";
            if (operation != null) {
                if (operation.model == SpeechModel.SMALL) {
                    if (busy) message = "Clearing Small cache…";
                    else if (operation.error != null) message = "Could not clear Small cache. " + operation.error;
                    else message = "Small cache cleared. The model stays available offline.";
                } else if (busy) message = (operation.removal ? "Removing " : "Installing ") + operation.model.label + "…";
                else if (operation.error != null) message = (operation.removal ? "Could not remove " : "Could not install ")
                        + operation.model.label + ". " + operation.error;
                else message = operation.model.label + (operation.removal ? " removed." : " is ready to select.");
            }
            if (!message.contentEquals(status.getText())) status.setText(message);
            status.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
            boolean installing = busy && !operation.removal;
            progress.setVisibility(installing ? View.VISIBLE : View.GONE);
            if (installing) updateProgress();
            SpeechModel selected = SpeechModels.selected(MainActivity.this);
            SpeechModel preferred = SpeechModels.preferred(MainActivity.this);
            for (ModelChoice choice : choices) {
                boolean ready = SpeechModels.isReady(MainActivity.this, choice.model);
                boolean supported = SpeechModels.isSupported(MainActivity.this, choice.model);
                choice.option.setEnabled(ready && supported && !(busy && operation.model == choice.model));
                choice.option.setChecked(selected == choice.model);
                String description = choice.model.description;
                if (!supported) description += " Requires a 64-bit phone with enough memory.";
                else if (ready && AudioTranscriptionJob.awaitingRecovery(MainActivity.this, choice.model)) {
                    description += " Waiting for recovery of an interrupted load.";
                } else if (ready && SpeechModels.isQuarantined(MainActivity.this, choice.model)) {
                    description += " The last load was interrupted. Select this model again to retry.";
                }
                if (choice.model == SpeechModel.SMALL) {
                    choice.action.setVisibility(SpeechModels.hasSmallCache(MainActivity.this) ? View.VISIBLE : View.GONE);
                    choice.action.setEnabled(!busy);
                } else {
                    boolean keep = ready && preferred == choice.model;
                    if (keep) description += selected == choice.model ? " Choose another model to remove this one."
                            : " Tap Small to confirm the switch before removing this model.";
                    choice.action.setVisibility(keep ? View.GONE : View.VISIBLE);
                    choice.action.setEnabled(!busy && (ready || supported));
                    choice.action.setText((ready ? "Remove " : "Get ") + choice.model.label);
                    choice.action.setOnClickListener(view -> {
                        if (changingModels() || transcriptionSettings != this) return;
                        if (ready) confirmRemoval(choice.model);
                        else showModelInstall(choice.model);
                    });
                }
                if (!description.contentEquals(choice.details.getText())) choice.details.setText(description);
            }
        }
    }

    private static final class ModelChoice {
        final SpeechModel model;
        final RadioButton option;
        final TextView details;
        final Button action;

        ModelChoice(SpeechModel model, RadioButton option, TextView details, Button action) {
            this.model = model;
            this.option = option;
            this.details = details;
            this.action = action;
        }
    }

    private void watchRecordings() {
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Watch recordings")
                .setMessage(watchStatus())
                .setPositiveButton("Choose watch", (clicked, which) -> chooseWatch())
                .setNeutralButton("Stop receiving", (clicked, which) -> WatchReceiverService.stop(this))
                .setNegativeButton("Done", null).create();
        watchDialog = dialog;
        dialog.setOnDismissListener(closed -> {
            if (watchDialog == closed) watchDialog = null;
        });
        dialog.show();
    }

    private String watchStatus() {
        return WatchReceiverService.status() + "\n\nFieldnote receives audio from a paired watch over Bluetooth. Open the project you want before sending a recording.";
    }

    private boolean hasWatchPermission() {
        return Build.VERSION.SDK_INT < 31
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private void chooseWatch() {
        if (!hasWatchPermission()) {
            permissionRequest = true;
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, PERMISSION_WATCH);
            return;
        }
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        try {
            if (adapter == null || !adapter.isEnabled()) {
                toast("Turn on Bluetooth and pair your watch first.");
                return;
            }
            List<BluetoothDevice> devices = new ArrayList<>(adapter.getBondedDevices());
            if (devices.isEmpty()) {
                toast("Pair your watch with this phone first.");
                return;
            }
            String[] labels = new String[devices.size()];
            for (int i = 0; i < devices.size(); i++) {
                BluetoothDevice device = devices.get(i);
                String name = device.getName();
                String address = device.getAddress();
                labels[i] = (name == null || name.isEmpty() ? "Paired device" : name) + " · " + address.substring(12);
            }
            showPrompt(new AlertDialog.Builder(this).setTitle("Receive recordings from")
                    .setItems(labels, (dialog, which) -> {
                        try {
                            WatchReceiverService.start(this, devices.get(which).getAddress());
                            toast("Starting Bluetooth reception. Check Watch recordings for status.");
                        } catch (SecurityException | IllegalStateException error) {
                            toast("Could not start watch reception. Check Bluetooth and Nearby devices access.");
                        }
                    }).setNegativeButton("Cancel", null));
        } catch (SecurityException error) {
            toast("Allow Nearby devices to receive watch recordings.");
        }
    }

    private void retryPending() {
        String previousError = ProjectPublisher.snapshot().error;
        ProjectPublisher.retry(this);
        if (previousError != null && !previousError.isEmpty())
            message("Retrying project saves", previousError + "\n\nThe originals remain on this device. Restore folder access or free storage if needed. A new background retry is starting.");
        else toast("Retrying project saves in the background.");
        refreshPendingEntries();
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        MetadataCollector.start(this);
        IntentFilter filter = new IntentFilter(RecordingService.ACTION_STATE);
        filter.addAction(FloatingRecorderService.ACTION_VISIBILITY);
        filter.addAction(ProjectPublisher.ACTION_MEDIA_SAVED);
        filter.addAction(ProjectPublisher.ACTION_STATE);
        filter.addAction(AudioTranscriptionJob.ACTION_TRANSCRIPT_UPDATED);
        filter.addAction(WatchReceiverService.ACTION_STATUS_CHANGED);
        // Signature permission also protects this receiver on API 26–32, where
        // the newer NOT_EXPORTED flag is not enforced by the platform.
        registerReceiver(recordingReceiver, filter, "com.fieldnote.app.INTERNAL", null, Context.RECEIVER_NOT_EXPORTED);
        receiverRegistered = true;
        ProjectPublisher.kick(this);
        observedPublication = ProjectPublisher.snapshot();
        AudioTranscriptionJob.kick(this);
        if (projectOperation || quickMode != QUICK_NONE) refreshPendingEntries();
        requestRecordingUpdate();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (quickMode == QUICK_NONE) {
            refreshProject();
            if (restoredNote != null) continueEditors();
        }
        updateMotionControls();
        continueQuickCapture();
    }

    @Override protected void onPause() {
        resumed = false;
        cancelProjectList();
        if (motionControls != null) motionControls.stop();
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (recordButton != null) recordButton.setPulseEnabled(hasFocus);
        // A system permission window can consume the remaining finger events.
        // Only an explicit lock or text entry may keep recording without that hold.
        if (!hasFocus && touching) {
            if (gesture.getDirection() == RecordingGesture.Direction.RIGHT && (startedByTouch || stopOnRelease))
                stopGestureVideo();
            if ((startedByTouch || stopOnRelease) && !RecordingService.snapshot().locked) stopRecordingAndVideo();
            main.removeCallbacks(beginHeldRecording);
            touching = false;
            touchPointerId = -1;
            recordButton.home();
            gestureGuide.finish();
        }
        updateMotionControls();
        if (hasFocus) {
            showPreparedProjects();
            continueQuickCapture();
        }
    }

    private boolean retainCaptureRequest() {
        return isChangingConfigurations() || permissionRequest || overlayPermissionRequest;
    }

    @Override protected void onStop() {
        visible = false;
        releaseSearch();
        if (!retainCaptureRequest()) {
            cancelDeferredCamera();
            cancelQuickCapture();
        }
        if (motionControls != null) motionControls.stop();
        renderPage();
        clearPendingPhotos();
        main.removeCallbacks(ticker);
        main.removeCallbacks(beginHeldRecording);
        if (!"text".equals(pendingMicAction)) {
            pendingMicAction = null;
            pendingMicProject = null;
        }
        if (receiverRegistered) { unregisterReceiver(recordingReceiver); receiverRegistered = false; }
        if (touching && !gesture.isLocked() && !RecordingService.snapshot().locked) stopRecordingAndVideo();
        touching = false;
        touchPointerId = -1;
        recordButton.home();
        gestureGuide.finish();
        if (inlineCamera != null) inlineCamera.releaseHardware();
        MetadataCollector.stop(this);
        stopPlayers();
        super.onStop();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        releaseSearch();
        main.removeCallbacks(continueAfterOverlayHide);
        closeModelSettings();
        if (motionControls != null) motionControls.close();
        dismissReadOnlyDialogs();
        if (projectNameDialog != null) projectNameDialog.dismiss();
        if (unavailableMarker != null) unavailableMarker.dismiss();
        cancelNotesMotion();
        if (Build.VERSION.SDK_INT >= 33 && notesBackCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(notesBackCallback);
            notesBackCallback = null;
        }
        main.removeCallbacks(ticker);
        if (noteDialog != null) noteDialog.dismiss();
        if (inlineCamera != null) inlineCamera.close();
        io.shutdown();
        localIo.shutdown();
        quickIo.shutdownNow();
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        // Android 8 can save a background task before onStop cancels pending capture.
        boolean retainCapture = retainCaptureRequest();
        if (retainCapture) {
            out.putInt("quickMode", quickMode);
            out.putBoolean("quickPermission", quickPermission);
            out.putBoolean("overlayPermissionRequest", overlayPermissionRequest);
            if (quickProject != null) out.putString("quickProject", quickProject.toString());
            out.putString("quickExistingEntry", quickExistingEntry);
        }
        out.putString("pendingName", pendingName); out.putString("nextEntryId", nextEntryId);
        saveEntryOrigin(out, nextEntryOrigin);
        if (projectNameDialog != null && projectNameDialog.isShowing()) {
            EditText name = projectNameDialog.findViewById(R.id.project_name_input);
            out.putParcelable("projectNameDraft", name.onSaveInstanceState());
        }
        if (deferredCapture != null && (retainCapture || "text".equals(deferredCapture.mode))) deferredCapture.save(out);
        out.putBoolean("notesExpanded", notesExpanded);
        if (projectUri != null) out.putString("notesProject", projectUri.toString());
        out.putString("notesProjectId", notesProjectId);
        NotePosition position = readingPosition();
        if (position != null) {
            out.putString("readingNote", position.id);
            out.putInt("readingIndex", position.index);
            out.putInt("readingOffset", position.offset);
        }
        out.putString("searchQuery", searchQuery);
        out.putBoolean("newestFirst", newestFirst);
        out.putString("selectedTag", selectedTag);
        out.putBoolean("markersOnly", markersOnly);
        out.putString("finishingTextToken", finishingTextToken);
        out.putString("textRecordingKey", textRecordingKey);
        out.putInt("pendingGestureMarkers", pendingGestureMarkers);
        out.putString("pendingGestureMarkerEntry", pendingGestureMarkerEntry);
        if (pendingGestureMarkerProject != null) out.putString("pendingGestureMarkerProject", pendingGestureMarkerProject.toString());
        if ("text".equals(pendingMicAction)) {
            out.putString("pendingMicAction", pendingMicAction);
            out.putString("pendingMicSession", pendingMicSession);
            if (pendingMicProject != null) out.putString("pendingMicProject", pendingMicProject.toString());
        }
        out.putBoolean("permissionRequest", permissionRequest);
        MarkerDraft marker = entryViewer == null ? null : entryViewer.currentMarkerDraft();
        if (marker == null) marker = restoredMarker;
        if (marker != null) out.putBundle("markerDraft", marker.save());
        if (noteDialog != null && noteDialog.isShowing() && activeNote != null) {
            Bundle draft = new Bundle();
            draft.putString("project", activeNote.destination.toString());
            draft.putString("projectId", activeNote.projectId);
            draft.putBoolean("newCopy", activeNote.projectId == null);
            draft.putString("projectName", activeNote.name);
            draft.putString("entry", activeNote.entryId);
            draft.putBoolean("editing", activeNote.editing);
            draft.putBoolean("hasMedia", activeNote.hasMedia);
            saveEntryOrigin(draft, activeNote.origin);
            NoteFields.save(draft, "text", noteDialog.findViewById(R.id.note_text_input));
            NoteFields.save(draft, "title", noteDialog.findViewById(R.id.note_title_input));
            NoteFields.save(draft, "tags", noteDialog.findViewById(R.id.note_tags_input));
            out.putBundle("noteDraft", draft);
        } else if (restoredNote != null) out.putBundle("noteDraft", restoredNote);
        if (pendingImportSource != null) out.putString("pendingImportSource", pendingImportSource.toString());
        if (pendingSpeechModel != null) out.putString("pendingSpeechModel", pendingSpeechModel.id);
        if (attemptedUpgrade != null) out.putString("attemptedUpgrade", attemptedUpgrade.toString());
        super.onSaveInstanceState(out);
    }

    private String clock(long timestamp) { return noteTime.format(Instant.ofEpochMilli(timestamp)); }
    private String duration(long milliseconds) { return NoteEntries.duration(milliseconds); }
    private String errorMessage(Exception error) { return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage(); }
    private void toast(String message) { if (!destroyed) Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }
    private void cancelProjectList() {
        preparedProjects = null;
        if (projectListLoad == null) return;
        projectListGeneration++;
        projectListLoad.cancel(true);
        projectListLoad = null;
    }

    private void dismissReadOnlyDialogs() {
        cancelProjectList();
        dismissSettings();
        if (recordingDialog != null) recordingDialog.dismiss();
        if (watchDialog != null) watchDialog.dismiss();
        if (filesDialog != null) filesDialog.dismiss();
        if (entryViewer != null) entryViewer.dismiss();
        for (AlertDialog prompt : new ArrayList<>(prompts)) prompt.dismiss();
    }

    private void showPrompt(AlertDialog.Builder builder) {
        if (destroyed || isFinishing()) return;
        cancelProjectList();
        AlertDialog dialog = builder.create();
        prompts.add(dialog);
        dialog.setOnDismissListener(prompts::remove);
        dialog.show();
    }

    private void message(String title, String body) {
        if (quickMode != QUICK_NONE) toast(body);
        else showPrompt(new AlertDialog.Builder(this).setTitle(title).setMessage(body).setPositiveButton("OK", null));
    }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private LinearLayout row() { LinearLayout view = new LinearLayout(this); view.setOrientation(LinearLayout.HORIZONTAL); view.setGravity(Gravity.CENTER_VERTICAL); view.setBaselineAligned(false); return view; }
    private LinearLayout column() { LinearLayout view = new LinearLayout(this); view.setOrientation(LinearLayout.VERTICAL); return view; }
    private LinearLayout dialogColumn() { LinearLayout view = column(); view.setPadding(dp(22), dp(8), dp(22), dp(14)); return view; }
    private TextView text(String value, float size, int color) { TextView view = new TextView(this); view.setText(value); view.setTextSize(size); view.setTextColor(color); view.setFontFeatureSettings("tnum"); view.setIncludeFontPadding(false); view.setLineSpacing(dp(2), 1f); return view; }
    private Button smallButton(String value) { Button view = new Button(this); view.setText(value); view.setTextSize(13); view.setAllCaps(false); view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL)); view.setTextColor(ink); view.setPadding(dp(12), dp(8), dp(12), dp(8)); view.setMinHeight(dp(44)); view.setMinimumHeight(dp(44)); view.setStateListAnimator(null); view.setElevation(0); view.setBackground(touchSurface(panel, 14, border)); return view; }
    private GradientDrawable shape(int fill, int radius, int stroke) { GradientDrawable shape = new GradientDrawable(); shape.setColor(fill); shape.setCornerRadius(dp(radius)); shape.setStroke(dp(1), stroke); return shape; }
    private RippleDrawable touchSurface(int fill, int radius, int stroke) { return new RippleDrawable(ColorStateList.valueOf(Color.argb(dark ? 38 : 28, Color.red(accent), Color.green(accent), Color.blue(accent))), shape(fill, radius, stroke), shape(Color.WHITE, radius, Color.TRANSPARENT)); }
    private ScrollView scroll(View child) { ScrollView view = new ScrollView(this); view.addView(child); return view; }
    private Button addAction(LinearLayout parent, String title, Runnable action) { Button button = smallButton(title); button.setOnClickListener(v -> action.run()); LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2); params.setMargins(0, dp(8), 0, 0); parent.addView(button, params); return button; }

    private final class NotebookLayout extends LinearLayout {
        NotebookLayout(Context context) { super(context); setOrientation(VERTICAL); }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            if (notesSearch != null && MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) {
                boolean browsing = listPage.getVisibility() == VISIBLE;
                if (browsing) {
                    int searchHeight = notesSearch.getLayoutParams().height;
                    int minimumResults = searchHeight + notesSearch.getLineHeight();
                    int room = MeasureSpec.getSize(heightSpec) - getPaddingTop() - getPaddingBottom()
                            - searchHeight - minimumResults;
                    room -= closeNotesButton.getLayoutParams().height;
                    closeNotesButton.setVisibility(room >= 0 ? VISIBLE : GONE);
                    room -= tagScroll.getLayoutParams().height;
                    tagScroll.setVisibility(room >= 0 ? VISIBLE : GONE);
                    room -= notesHeading.getLayoutParams().height;
                    notesHeading.setVisibility(room >= 0 ? VISIBLE : GONE);
                    measureChild(projectHeader, widthSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                    projectHeader.setVisibility(room >= projectHeader.getMeasuredHeight() ? VISIBLE : GONE);
                } else projectHeader.setVisibility(VISIBLE);
            }
            super.onMeasure(widthSpec, heightSpec);
        }
    }

    private final class CapturePage extends LinearLayout {
        private final int padTop, padBottom, gapTop, gapBottom, handleGap;

        CapturePage(Context context, boolean compact) {
            super(context);
            setOrientation(VERTICAL);
            padTop = dp(compact ? 6 : 10);
            padBottom = dp(compact ? 6 : 14);
            gapTop = dp(compact ? 4 : 8);
            gapBottom = compact ? 0 : dp(8);
            handleGap = dp(compact ? 5 : 11);
        }

        private int oneLine(TextView text) {
            return text.getLineHeight() + text.getPaddingTop() + text.getPaddingBottom();
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            if (!touching && MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) {
                LayoutParams handle = (LayoutParams) recentHandle.getLayoutParams();
                LayoutParams card = (LayoutParams) recentCard.getLayoutParams();
                int latest = padTop + padBottom + handle.height + handleGap + oneLine(recentTitle);
                int room = MeasureSpec.getSize(heightSpec) - gapTop - gapBottom
                        - Math.max(recentCard.getMinimumHeight(), latest)
                        - oneLine(recordStatus) - preferredTitleHeight - markerButton.getLayoutParams().height
                        - 2 * preferredMicSpacing - dp(MIC_TARGET_DP);
                boolean tight = room < 0;
                recentCard.setPadding(dp(18), tight ? 0 : padTop, dp(18), tight ? 0 : padBottom);
                handle.bottomMargin = tight ? dp(4) : handleGap;
                card.topMargin = tight ? dp(4) : gapTop;
                card.bottomMargin = tight ? 0 : gapBottom;
                room -= oneLine(browseHint);
                browseHint.setVisibility(room >= 0 ? VISIBLE : GONE);
                room -= oneLine(recordHelp);
                recordHelp.setVisibility(room >= 0 ? VISIBLE : GONE);
                room -= oneLine(recentPreview) + recentPreview.getLineHeight();
                recentPreview.setVisibility(room >= 0 ? VISIBLE : GONE);
            }
            super.onMeasure(widthSpec, heightSpec);
        }
    }

    /** Reserve text/control space before sizing the mic, including two-line recent previews. */
    private final class CapturePanel extends LinearLayout {
        CapturePanel(Context context) { super(context); setOrientation(VERTICAL); }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            if (recordButton != null && preferredMicSize > 0 && !touching
                    && MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) {
                int reserved = getPaddingTop() + getPaddingBottom();
                for (int i = 0; i < getChildCount(); i++) {
                    View child = getChildAt(i);
                    if (child == recordButton || child == recordTitle || child.getVisibility() == GONE) continue;
                    measureChildWithMargins(child, widthSpec, 0, heightSpec, 0);
                    LinearLayout.LayoutParams layout = (LinearLayout.LayoutParams) child.getLayoutParams();
                    reserved += child.getMeasuredHeight() + layout.topMargin + layout.bottomMargin;
                }
                LinearLayout.LayoutParams mic = (LinearLayout.LayoutParams) recordButton.getLayoutParams();
                int availableHeight = MeasureSpec.getSize(heightSpec) - reserved;
                int titleHeight = Math.min(preferredTitleHeight,
                        Math.max(recordStatus.getMeasuredHeight(), availableHeight - dp(MIC_TARGET_DP)));
                recordTitle.getLayoutParams().height = titleHeight;
                availableHeight -= titleHeight;
                int spacing = Math.min(preferredMicSpacing, Math.max(0, (availableHeight - dp(MIC_TARGET_DP)) / 2));
                mic.topMargin = mic.bottomMargin = spacing;
                availableHeight -= 2 * spacing;
                int availableWidth = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
                int size = Math.max(0, Math.min(preferredMicSize, Math.min(availableWidth, availableHeight)));
                mic.width = mic.height = size;
            }
            super.onMeasure(widthSpec, heightSpec);
        }
    }

    private final class RecordView extends MicrophoneView {
        RecordView(Context context) {
            super(context, MainActivity.this.dark, MainActivity.this.accent,
                    MainActivity.this.recordingColor, new MicrophoneView.ActionListener() {
                        @Override public void onPhoto() { MainActivity.this.microphoneAction("photo"); }
                        @Override public void onVideo() { MainActivity.this.microphoneAction("video"); }
                        @Override public void onText() { MainActivity.this.microphoneAction("text"); }
                        @Override public void onMarker() {
                            if (RecordingService.isRecording()) MainActivity.this.addGestureMarker();
                            else MainActivity.this.toast("Start recording before adding an audio marker.");
                        }
                    });
        }
        @Override public boolean performClick() { return super.performClick(); }
    }
}
