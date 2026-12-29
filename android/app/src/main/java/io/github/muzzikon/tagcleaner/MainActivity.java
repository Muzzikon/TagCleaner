package io.github.muzzikon.tagcleaner;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ext.SdkExtensions;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.Formatter;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.MimeTypeMap;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

public class MainActivity extends Activity {
    private boolean fromPlayer;
    private boolean leavingPlayer;

    private void returnToPlayer() {
        if (state.busy || state.waitingForMedia()) {
            leavingPlayer = true;
            return;
        }
        leavingPlayer = false;
        if (state.detail != null && state.detail.readFailure() == null && hasTagChanges()) {
            confirm("Вернуться в плеер?", "Несохранённые изменения тегов будут потеряны.",
                    "Не сохранять", this::finishPlayer);
        } else finishPlayer();
    }

    private void finishPlayer() {
        if (state.detail != null && state.detail.readFailure() == null) {
            var tags = state.detail.tags();
            if (session != null) session.acceptExternal(state);
            var result = new Intent().putExtra("edited", !tags.signature().equals(state.originalSignature))
                    .putExtra("mediaId", android.content.ContentUris.parseId(getIntent().getData()));
            for (String key : new String[]{"artist", "title", "album", "albumartist", "remixer"}) {
                String value = tags.fields().optString(key);
                if (value.length() <= 2048) result.putExtra(key, value);
            }
            setResult(RESULT_OK, result);
        }
        finish();
    }

    private static final int FOLDER = 1, FILES = 2, ARTWORK = 3, EXPORT = 4, STORAGE_ACCESS = 5;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int SPLIT_WIDTH_DP = 720;
    private static final int COMPACT_WIDTH_DP = 360;
    private static final String APPEARANCE_PREFS = "appearance";
    private static final String NIGHT_MODE = "night_mode";
    private static final String[] THEMES = {"Как в системе", "Светлая", "Тёмная"};

    private static Workspace session;
    private Workspace state;
    private AlertDialog coverPreviewDialog;
    private Dialog fullscreenCoverDialog;
    private LinearLayout root, body, library, inspector, detailContent, statusBar, libraryFilters, libraryTools;
    private FrameLayout details;
    private ScrollView detailScroll;
    private EditText queryField;
    private ListView trackList;
    private TrackAdapter adapter;
    private TextView heading, statusText, emptyText, trackCount;
    private Button pickFolder, pickFiles, resetFilter;
    private boolean compactWindow() {
        var config = getResources().getConfiguration();
        return config.screenWidthDp / config.fontScale < 385 || split;
    }
    private Button menu, back, stop, section, queueAction, editOrder, applyOrder, storageAccess, applyEditor;
    private TextView orderHint;
    private ProgressBar progress, orderProgress;
    private LinearLayout playerPanel;
    private Button playButton;
    private SeekBar positionBar;
    private TextView playbackTime;
    private TrackPlayer player;
    private boolean seeking;
    private final Handler playbackHandler = new Handler(Looper.getMainLooper());
    private final Runnable playbackTick = new Runnable() {
        @Override public void run() {
            if (player != null && player.playing()) updatePlayback();
            playbackHandler.postDelayed(this, 300);
        }
    };
    private final List<View> detailActions = new ArrayList<>();
    private int seenList = -1, seenDetail = -1, builtTab = -1, tab;
    private Workspace.Row renderedRow;
    private boolean split, compact, backRegistered, shownSelection, selectionDrag;
    private Set<Workspace.Row> rangeBase = new LinkedHashSet<>();
    private Workspace.Row draggedTrack;
    private int dragStart, dragY;
    private final Runnable dragScroll = this::scrollDraggedTrack;
    private String shownQuery;
    private int shownFilter = -1;
    private OnBackInvokedCallback backCallback;

    @Override
    protected void attachBaseContext(Context base) {
        int mode = appearance(base).getInt(NIGHT_MODE, 0);
        if (mode == 1 || mode == 2) {
            var override = new Configuration();
            override.fontScale = 0;
            override.uiMode = mode == 1 ? Configuration.UI_MODE_NIGHT_NO : Configuration.UI_MODE_NIGHT_YES;
            base = base.createConfigurationContext(override);
        }
        super.attachBaseContext(base);
    }

    private static SharedPreferences appearance(Context context) {
        return context.getSharedPreferences(APPEARANCE_PREFS, MODE_PRIVATE);
    }

    @Override
    public void onCreate(Bundle saved) {
        super.onCreate(saved);
        state = (Workspace) getLastNonConfigurationInstance();
        fromPlayer = this instanceof PlayerEditor;
        if (!fromPlayer && state == null) state = session;
        boolean fresh = state == null;
        if (fresh) {
            state = new Workspace(getApplicationContext());
            if (!fromPlayer) session = state;
        }
        tab = state.editorTab;
        if (saved != null) {
            tab = saved.getInt("tab");
            if (fresh) {
                state.search = saved.getString("search", "");
                state.filter = saved.getInt("filter");
                state.listIndex = saved.getInt("position");
                state.listOffset = saved.getInt("offset");
                String selected = saved.getString("selected");
                state.reopen = selected == null ? null : Uri.parse(selected);
            }
        }
        player = new TrackPlayer(this, this::updatePlayback, state::setMessage);
        build();
        if (fresh && fromPlayer) {
            if (!PlayerEditor.PLAYER.equals(getCallingPackage()) || !Intent.ACTION_EDIT.equals(getIntent().getAction())) {
                finish();
                return;
            }
            if (session != null && (session.busy || session.orderPreview != null ||
                    (session.detail != null && !session.draft.toString().equals(
                            Workspace.fieldsCopy(session.detail.tags().fields()).toString())))) {
                android.widget.Toast.makeText(this, "Сначала завершите изменения в TagCleaner.",
                        android.widget.Toast.LENGTH_LONG).show();
                finish();
                return;
            }
            state.openFromPlayer(getApplicationContext(), getIntent().getData(), getIntent().getStringExtra("path"));
        } else if (fresh) state.restoreLibrary();
    }

    @Override
    protected void onStart() {
        super.onStart();
        state.listener = this::render;
        playbackHandler.post(playbackTick);
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateStorageAccess();
    }

    @Override
    protected void onStop() {
        rememberListPosition();
        playbackHandler.removeCallbacks(playbackTick);
        player.release();
        if (!fromPlayer) state.rememberView(tab);
        state.listener = null;
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (fullscreenCoverDialog != null) fullscreenCoverDialog.dismiss();
        if (coverPreviewDialog != null) coverPreviewDialog.dismiss();
        playbackHandler.removeCallbacks(playbackTick);
        player.release();
        if (backRegistered && Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        }
        if (!isChangingConfigurations() && state != null) state.close();
        super.onDestroy();
    }

    @Override
    public Object onRetainNonConfigurationInstance() {
        rememberListPosition();
        return state;
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        rememberListPosition();
        out.putInt("tab", tab);
        out.putInt("filter", state.filter);
        out.putInt("position", state.listIndex);
        out.putInt("offset", state.listOffset);
        out.putString("search", state.search);
        if (state.showDetail && state.detail != null) out.putString("selected", state.detail.row().track.uri().toString());
        super.onSaveInstanceState(out);
    }

    private void build() {
        root = column();
        root.setFocusableInTouchMode(true);
        root.setBackgroundColor(color(R.color.background));
        boolean lightBars = getResources().getBoolean(R.bool.light_system_bars);
        if (Build.VERSION.SDK_INT < 26) {
            getWindow().setNavigationBarColor(color(R.color.legacy_navigation));
        } else if (Build.VERSION.SDK_INT < 35) {
            View decor = getWindow().getDecorView();
            int current = decor.getSystemUiVisibility();
            int flag = View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            decor.setSystemUiVisibility(lightBars ? current | flag : current & ~flag);
        }
        if (Build.VERSION.SDK_INT >= 35) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                var padding = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                        | WindowInsets.Type.ime());
                view.setPadding(padding.left, padding.top, padding.right, padding.bottom);
                return insets;
            });
        }
        setContentView(root);
        root.requestFocus();
        if (Build.VERSION.SDK_INT >= 35) {
            root.post(() -> {
                int flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                WindowInsetsController controller = root.getWindowInsetsController();
                if (controller != null) controller.setSystemBarsAppearance(lightBars ? flags : 0, flags);
            });
        }
        root.requestApplyInsets();

        LinearLayout toolbar = line();
        toolbar.setBackgroundColor(color(R.color.surface));
        toolbar.setPadding(dp(12), 0, dp(8), 0);
        toolbar.setMinimumHeight(dp(56));
        back = button("‹", false, this::navigateBack);
        back.setContentDescription("К списку треков");
        back.setTextSize(26);
        toolbar.addView(back, new LinearLayout.LayoutParams(dp(48), WRAP));
        var mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_tagcleaner);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        toolbar.addView(mark, new LinearLayout.LayoutParams(dp(28), dp(28)));
        heading = label("TagCleaner", 20, R.color.text, true);
        heading.setPadding(dp(10), 0, 0, 0);
        heading.setSingleLine(true);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        toolbar.addView(heading, new LinearLayout.LayoutParams(0, WRAP, 1));
        storageAccess = button("Доступ к файлам", false, () -> openStorageSettings(null));
        storageAccess.setMaxWidth(dp(132));
        var storageSize = new LinearLayout.LayoutParams(WRAP, WRAP);
        storageSize.setMarginStart(dp(6));
        storageSize.setMarginEnd(dp(6));
        toolbar.addView(storageAccess, storageSize);
        menu = button("⋮", false, this::openMenu);
        menu.setContentDescription("Действия с библиотекой");
        menu.setTextSize(24);
        toolbar.addView(menu, new LinearLayout.LayoutParams(dp(48), WRAP));
        applyEditor = button("✓", true, this::saveEditor);
        applyEditor.setTextSize(21);
        var saveSize = new LinearLayout.LayoutParams(dp(52), WRAP);
        saveSize.setMarginStart(dp(6));
        toolbar.addView(applyEditor, saveSize);
        applyOrder = button("✓", true, state::applyOrder);
        applyOrder.setTextSize(21);
        applyOrder.setContentDescription("Применить порядок треков");
        toolbar.addView(applyOrder, new LinearLayout.LayoutParams(dp(52), WRAP));
        root.addView(toolbar, new LinearLayout.LayoutParams(MATCH, WRAP));
        root.addView(divider(), new LinearLayout.LayoutParams(MATCH, dp(1)));

        body = line();
        body.setGravity(Gravity.TOP);
        library = buildLibrary();
        details = new FrameLayout(this);
        details.setBackgroundColor(color(R.color.surface));
        inspector = column();
        details.addView(inspector, new FrameLayout.LayoutParams(MATCH, MATCH));
        buildInspector();
        body.addView(library);
        body.addView(details);
        root.addView(body, new LinearLayout.LayoutParams(MATCH, 0, 1));

        statusBar = line();
        statusBar.setPadding(dp(12), dp(4), dp(8), dp(4));
        statusBar.setBackgroundColor(color(R.color.surface));
        progress = new ProgressBar(this);
        LinearLayout.LayoutParams progressSize = new LinearLayout.LayoutParams(dp(20), dp(20));
        progressSize.setMarginEnd(dp(10));
        statusBar.addView(progress, progressSize);
        statusText = label("", 13, R.color.muted, false);
        statusText.setMaxLines(2);
        statusText.setEllipsize(TextUtils.TruncateAt.END);
        statusText.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        statusText.setOnClickListener(view -> new AlertDialog.Builder(this).setMessage(state.statusMessage())
                .setPositiveButton("Закрыть", null).show());
        statusBar.addView(statusText, new LinearLayout.LayoutParams(0, WRAP, 1));
        stop = button("Стоп", false, state::cancel);
        statusBar.addView(stop, new LinearLayout.LayoutParams(WRAP, WRAP));
        orderProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        orderProgress.setProgressTintList(ColorStateList.valueOf(color(R.color.accent)));
        orderProgress.setProgressBackgroundTintList(ColorStateList.valueOf(color(R.color.outline)));
        orderProgress.setContentDescription("Прогресс сохранения порядка");
        var barSize = new LinearLayout.LayoutParams(MATCH, dp(8));
        barSize.setMargins(dp(12), 0, dp(12), 0);
        root.addView(orderProgress, barSize);
        root.addView(statusBar, new LinearLayout.LayoutParams(MATCH, WRAP));

        body.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int width = right - left;
            boolean narrow = width < dp(COMPACT_WIDTH_DP) || getResources().getConfiguration().fontScale >= 1.4f;
            boolean wide = !fromPlayer && width >= dp(getResources().getConfiguration().fontScale >= 1.4f ? 880 : SPLIT_WIDTH_DP);
            if (wide != split || (wide && width != oldRight - oldLeft)) {
                split = wide;
                setPanes();
            }
            if (narrow != compact) {
                compact = narrow;
                updateStorageAccess();
                updateFilterLabel();
            }
        });
        setPanes();
    }

    private LinearLayout buildLibrary() {
        LinearLayout panel = column();
        LinearLayout filters = libraryFilters = line();
        filters.setPadding(dp(12), dp(8), dp(12), dp(8));
        EditText query = queryField = new EditText(this);
        query.setHint("Поиск треков");
        query.setTextSize(15);
        query.setTextColor(color(R.color.text));
        query.setHintTextColor(color(R.color.muted));
        query.setInputType(InputType.TYPE_CLASS_TEXT);
        query.setSingleLine(true);
        query.setMinHeight(dp(48));
        query.setPadding(dp(12), 0, dp(12), 0);
        query.setBackground(inputBackground());
        query.setText(state.search);
        watch(query, value -> {
            state.search = value;
            state.listIndex = 0;
            state.listOffset = 0;
            render();
        });
        var querySize = new LinearLayout.LayoutParams(0, WRAP, 1);
        querySize.setMarginEnd(dp(8));
        filters.addView(query, querySize);
        section = button("Разделы", false, this::chooseSection);
        section.setMaxWidth(dp(152));
        filters.addView(section, new LinearLayout.LayoutParams(WRAP, WRAP));
        panel.addView(filters, new LinearLayout.LayoutParams(MATCH, WRAP));
        queueAction = button("Вшить обложки", true, () -> confirmBatch(null));
        add(panel, queueAction, 0, 6, 12);
        libraryTools = line();
        trackCount = label("", 13, R.color.muted, true);
        libraryTools.addView(trackCount, new LinearLayout.LayoutParams(0, WRAP, 1));
        editOrder = button("Изменить порядок", false, () -> {
            hideKeyboard();
            state.startOrder();
        });
        editOrder.setMaxWidth(dp(160));
        editOrder.setContentDescription("Изменить порядок треков по дате");
        if (getResources().getConfiguration().fontScale > 1.15f) editOrder.setText("Порядок");
        libraryTools.addView(editOrder, new LinearLayout.LayoutParams(WRAP, WRAP));
        add(panel, libraryTools, 0, 8, 12);
        orderHint = label("Зажмите трек и перетащите. Галочка сохранит новый порядок.", 14, R.color.muted, false);
        add(panel, orderHint, 10, 10, 16);

        var stack = new FrameLayout(this);
        trackList = new ListView(this);
        trackList.setDivider(shape(R.color.separator, 0, 0));
        trackList.setDividerHeight(dp(1));
        trackList.setPadding(dp(10), 0, dp(10), 0);
        trackList.setClipToPadding(false);
        trackList.setScrollBarStyle(View.SCROLLBARS_INSIDE_OVERLAY);
        trackList.setDrawSelectorOnTop(true);
        trackList.setSelector(new RippleDrawable(ColorStateList.valueOf(color(R.color.ripple)), null,
                shape(R.color.surface, 0, 8)));
        adapter = new TrackAdapter();
        trackList.setAdapter(adapter);
        trackList.setOnItemClickListener((parent, view, position, id) -> {
            if (state.busy || state.orderPreview != null) return;
            hideKeyboard();
            Workspace.Row row = adapter.getItem(position);
            if (!state.selectedRows.isEmpty()) {
                if (!state.selectedRows.remove(row)) state.selectedRows.add(row);
                render();
                return;
            }
            if (state.detail != null && state.detail.row() == row) state.open(row);
            else confirmDiscard(() -> {
                if (state.filter >= 1 && state.filter <= 4) tab = 1;
                state.open(row);
            });
        });
        trackList.setOnItemLongClickListener((parent, view, position, id) -> {
            if (state.busy) return false;
            draggedTrack = adapter.getItem(position);
            dragStart = position;
            selectionDrag = state.orderPreview == null;
            if (selectionDrag) {
                hideKeyboard();
                rangeBase = new LinkedHashSet<>(state.selectedRows);
                rangeBase.add(draggedTrack);
                state.selectedRows.add(draggedTrack);
                state.showDetail = false;
            }
            if (view.startDragAndDrop(null, new View.DragShadowBuilder(view), draggedTrack, 0)) return true;
            draggedTrack = null;
            if (selectionDrag) {
                selectionDrag = false;
                render();
                return true;
            }
            return false;
        });
        trackList.setOnDragListener((view, event) -> dragTrack(event));
        stack.addView(trackList, new FrameLayout.LayoutParams(MATCH, MATCH));

        var empty = new ScrollView(this);
        empty.setFillViewport(true);
        LinearLayout actions = column();
        actions.setGravity(Gravity.CENTER);
        actions.setPadding(dp(20), dp(14), dp(20), dp(14));
        emptyText = label("Выберите папку или файлы с музыкой", 17, R.color.muted, false);
        emptyText.setGravity(Gravity.CENTER);
        add(actions, emptyText, 0, 12, 0);
        pickFolder = button("Выбрать папку", true, () -> chooseAudio(FOLDER));
        pickFiles = button("Выбрать файлы", false, () -> chooseAudio(FILES));
        resetFilter = button("Показать все треки", true, () -> {
            state.filter = 0;
            state.listIndex = state.listOffset = 0;
            queryField.setText("");
            hideKeyboard();
            render();
        });
        add(actions, pickFolder, 0, 8, 0);
        add(actions, pickFiles, 0, 0, 0);
        add(actions, resetFilter, 0, 0, 0);
        empty.addView(actions, new ScrollView.LayoutParams(MATCH, WRAP));
        stack.addView(empty, new FrameLayout.LayoutParams(MATCH, MATCH));
        trackList.setEmptyView(empty);
        panel.addView(stack, new LinearLayout.LayoutParams(MATCH, 0, 1));
        return panel;
    }

    private void buildInspector() {
        detailScroll = new ScrollView(this);
        detailScroll.setFillViewport(true);
        detailScroll.setClipToPadding(false);
        detailContent = new CappedColumn();
        detailContent.setPadding(dp(16), dp(14), dp(16), dp(16));
        detailContent.setFocusableInTouchMode(true);
        detailScroll.addView(detailContent, new ScrollView.LayoutParams(MATCH, WRAP, Gravity.CENTER_HORIZONTAL));
        inspector.addView(detailScroll, new LinearLayout.LayoutParams(MATCH, 0, 1));
        playerPanel = column();
        playerPanel.setBackgroundColor(color(R.color.surface));
        playerPanel.setPadding(dp(12), dp(6), dp(12), dp(8));
        var controls = line();
        playButton = button("▶", true, player::toggle);
        playButton.setTextSize(20);
        controls.addView(playButton, new LinearLayout.LayoutParams(dp(52), WRAP));
        var timeline = column();
        var timelineSize = new LinearLayout.LayoutParams(0, WRAP, 1);
        timelineSize.setMarginStart(dp(10));
        controls.addView(timeline, timelineSize);
        positionBar = new SeekBar(this);
        positionBar.setMax(1000);
        positionBar.setContentDescription("Позиция воспроизведения");
        positionBar.setProgressTintList(ColorStateList.valueOf(color(R.color.accent)));
        positionBar.setThumbTintList(ColorStateList.valueOf(color(R.color.accent)));
        positionBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar progress) { seeking = true; }
            @Override public void onProgressChanged(SeekBar progress, int value, boolean user) {
                if (user) playbackTime.setText(getString(R.string.playback_time, playbackClock(value), playbackClock(player.duration())));
            }
            @Override public void onStopTrackingTouch(SeekBar progress) {
                seeking = false;
                player.seek(progress.getProgress());
            }
        });
        add(timeline, positionBar, 0, 0, 0);
        playbackTime = label("", 12, R.color.muted, false);
        playbackTime.setGravity(Gravity.CENTER_HORIZONTAL);
        add(timeline, playbackTime, 0, 0, 0);
        add(playerPanel, controls, 0, 0, 0);
        inspector.addView(playerPanel, new LinearLayout.LayoutParams(MATCH, WRAP));
        playerPanel.setVisibility(View.GONE);
    }

    private static String playbackClock(int millis) {
        int seconds = Math.max(0, millis / 1000);
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    private void updatePlayback() {
        if (playButton == null || playbackTime == null || player == null) return;
        playButton.setText(player.preparing() ? "…" : player.playing() ? "Ⅱ" : "▶");
        playButton.setContentDescription(player.playing() ? "Приостановить" : "Прослушать трек");
        playButton.setEnabled(!player.preparing());
        if (!seeking) {
            int duration = Math.max(1, player.duration()), position = player.position();
            positionBar.setMax(duration);
            positionBar.setProgress(position);
            playbackTime.setText(getString(R.string.playback_time, playbackClock(position), playbackClock(player.duration())));
        }
    }

    private boolean dragTrack(DragEvent event) {
        if (draggedTrack == null || event.getLocalState() != draggedTrack) return false;
        switch (event.getAction()) {
            case DragEvent.ACTION_DRAG_STARTED -> render();
            case DragEvent.ACTION_DRAG_LOCATION -> {
                dragY = Math.round(event.getY());
                if (selectionDrag) selectRangeAtPointer();
                else moveTrackAtPointer(false);
                trackList.removeCallbacks(dragScroll);
                if (edgeScroll() != 0) trackList.postOnAnimation(dragScroll);
            }
            case DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DROP -> trackList.removeCallbacks(dragScroll);
            case DragEvent.ACTION_DRAG_ENDED -> {
                trackList.removeCallbacks(dragScroll);
                Workspace.Row finished = draggedTrack;
                draggedTrack = null;
                if (!selectionDrag && !event.getResult()) state.moveTrack(finished, dragStart);
                selectionDrag = false;
                rangeBase.clear();
                render();
            }
        }
        return true;
    }

    private int edgeScroll() {
        int edge = Math.min(dp(64), trackList.getHeight() / 4);
        if (dragY < edge && trackList.canScrollList(-1)) return -dp(12);
        if (dragY > trackList.getHeight() - edge && trackList.canScrollList(1)) return dp(12);
        return 0;
    }

    private void scrollDraggedTrack() {
        int step = edgeScroll();
        if (draggedTrack == null || step == 0) return;
        trackList.scrollListBy(step);
        if (selectionDrag) selectRangeAtPointer();
        else moveTrackAtPointer(true);
        trackList.postOnAnimation(dragScroll);
    }

    private void selectRangeAtPointer() {
        if (adapter.rows.isEmpty()) return;
        int y = Math.max(0, Math.min(trackList.getHeight() - 1, dragY));
        int position = trackList.pointToPosition(trackList.getWidth() / 2, y);
        if (position == ListView.INVALID_POSITION) {
            position = dragY < trackList.getHeight() / 2 ? trackList.getFirstVisiblePosition()
                    : trackList.getLastVisiblePosition();
        }
        if (position < 0 || position >= adapter.rows.size()) return;
        var range = new LinkedHashSet<>(rangeBase);
        range.addAll(adapter.rows.subList(Math.min(dragStart, position), Math.max(dragStart, position) + 1));
        if (!range.equals(state.selectedRows)) {
            state.selectedRows.clear();
            state.selectedRows.addAll(range);
            updateSelectionUi();
        }
    }

    private void moveTrackAtPointer(boolean scrolling) {
        int position = trackList.pointToPosition(trackList.getWidth() / 2, dragY);
        int current = adapter.rows.indexOf(draggedTrack);
        if (position == ListView.INVALID_POSITION || position == current) return;
        View target = trackList.getChildAt(position - trackList.getFirstVisiblePosition());
        if (target == null) return;
        int middle = (target.getTop() + target.getBottom()) / 2;
        if (scrolling || (position < current && dragY < middle) || (position > current && dragY > middle)) {
            state.moveTrack(draggedTrack, position);
        }
    }

    private void setPanes() {
        if (trackList.getVisibility() == View.VISIBLE && library.getVisibility() == View.VISIBLE) rememberListPosition();
        boolean editing = state.orderPreview != null;
        boolean selecting = !state.selectedRows.isEmpty();
        shownSelection = selecting;
        boolean twoPanes = split && !editing && !selecting;
        int libraryWidth = Math.max(dp(300), Math.min(dp(460), Math.round(body.getWidth() * 0.41f)));
        library.setLayoutParams(new LinearLayout.LayoutParams(twoPanes ? libraryWidth : MATCH, MATCH));
        details.setLayoutParams(new LinearLayout.LayoutParams(twoPanes ? 0 : MATCH, MATCH, twoPanes ? 1f : 0));
        library.setVisibility(editing || selecting || split || !state.showDetail ? View.VISIBLE : View.GONE);
        details.setVisibility(!editing && !selecting && (split || state.showDetail) ? View.VISIBLE : View.GONE);
        updateNavigation();
    }

    private void updateNavigation() {
        boolean editing = state.orderPreview != null, selecting = !state.selectedRows.isEmpty();
        boolean detailOpen = !split && state.showDetail;
        boolean searching = !state.search.isEmpty() && !detailOpen && !editing && !selecting;
        back.setVisibility(editing || selecting || detailOpen || searching ? View.VISIBLE : View.GONE);
        back.setText(editing || selecting || searching ? "×" : "‹");
        back.setContentDescription(editing ? "Отменить перестановку" : selecting ? "Снять выделение"
                : searching ? "Очистить поиск" : fromPlayer ? "Вернуться в Retro Personal" : "К списку треков");
        heading.setText(editing ? "Порядок треков" : selecting ? "Выбрано: " + state.selectedRows.size()
                : detailOpen ? "Трек" : "TagCleaner");
        if (Build.VERSION.SDK_INT >= 33) {
            boolean shouldRegister = editing || selecting || detailOpen || searching;
            if (shouldRegister && !backRegistered) {
                backCallback = this::navigateBack;
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
            } else if (!shouldRegister && backRegistered) {
                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            }
            backRegistered = shouldRegister;
        }
    }

    private void updateSelectionUi() {
        updateNavigation();
        boolean selecting = !state.selectedRows.isEmpty();
        trackCount.setText(selecting ? "Выбрано · " + state.selectedRows.size()
                : getString(R.string.track_count, adapter.rows.size()));
        for (int i = 0; i < trackList.getChildCount(); i++) {
            View child = trackList.getChildAt(i);
            int position = trackList.getFirstVisiblePosition() + i;
            if (child instanceof TrackTile tile && position < adapter.rows.size()) {
                tile.bind(adapter.rows.get(position), position);
            }
        }
    }

    private void render() {
        if (fromPlayer && !state.busy && !isFinishing()) {
            if (state.detail == null) {
                android.widget.Toast.makeText(this, state.message, android.widget.Toast.LENGTH_LONG).show();
                setResult(RESULT_FIRST_USER);
                finish();
                return;
            }
            if (leavingPlayer && !state.waitingForMedia()) {
                returnToPlayer();
                return;
            }
        }
        boolean editing = state.orderPreview != null;
        boolean selecting = !state.selectedRows.isEmpty();
        boolean listVisible = editing || selecting || split || !state.showDetail;
        if ((library.getVisibility() == View.VISIBLE) != listVisible
                || (applyOrder.getVisibility() == View.VISIBLE) != editing || shownSelection != selecting) setPanes();
        updateNavigation();
        applyOrder.setVisibility(editing ? View.VISIBLE : View.GONE);
        applyOrder.setEnabled(!state.busy && draggedTrack == null && state.orderChanged());
        back.setEnabled((!editing && !selecting) || (!state.busy && draggedTrack == null));
        menu.setVisibility(editing || fromPlayer ? View.GONE : View.VISIBLE);
        updateStorageAccess();
        orderHint.setVisibility(editing ? View.VISIBLE : View.GONE);
        editOrder.setVisibility(!editing && !selecting && state.filter == 0 && state.search.trim().isEmpty() && state.rows.size() > 1
                ? View.VISIBLE : View.GONE);
        editOrder.setEnabled(!state.busy);
        libraryTools.setVisibility(!editing && !selecting && !state.rows.isEmpty() ? View.VISIBLE : View.GONE);
        boolean sectionChanged = shownFilter != state.filter || !state.search.equals(shownQuery);
        if (seenList != state.listRevision || sectionChanged) {
            if (!sectionChanged) rememberListPosition();
            seenList = state.listRevision;
            shownFilter = state.filter;
            shownQuery = state.search;
            adapter.rows = editing ? state.orderPreview : state.filtered();
            adapter.notifyDataSetChanged();
            if (!adapter.rows.isEmpty()) trackList.setSelectionFromTop(
                    Math.min(state.listIndex, adapter.rows.size() - 1), state.listOffset);
            updateFilterLabel();
            trackCount.setText(getString(R.string.track_count, adapter.rows.size()));
        }
        boolean emptyLibrary = state.rows.isEmpty();
        boolean loading = emptyLibrary && state.busy;
        emptyText.setText(loading ? "Загружаем библиотеку…" : emptyLibrary
                ? "Выберите папку с музыкой или отдельные треки"
                : state.search.trim().isEmpty() ? "В этом разделе пока нет треков" : "Ничего не найдено");
        pickFolder.setVisibility(emptyLibrary && !loading ? View.VISIBLE : View.GONE);
        pickFiles.setVisibility(pickFolder.getVisibility());
        resetFilter.setVisibility(emptyLibrary ? View.GONE : View.VISIBLE);
        libraryFilters.setVisibility(editing || emptyLibrary ? View.GONE : View.VISIBLE);
        menu.setContentDescription(selecting ? "Действия с выбранными треками"
                : !split && state.showDetail ? "Действия с треком" : "Действия с библиотекой");
        if (seenDetail != state.detailRevision || builtTab != tab) renderDetail();
        updateSelectionUi();
        Workspace.Detail active = state.detail;
        boolean canListen = !editing && !selecting && (split || state.showDetail) && active != null;
        player.bind(canListen ? active.row().track.uri() : null,
                canListen ? (int) Math.min(Integer.MAX_VALUE, active.tags().duration() * 1000) : 0);
        playerPanel.setVisibility(canListen ? View.VISIBLE : View.GONE);
        updatePlayback();
        updateEditorAction();
        menu.setEnabled(!state.busy);
        trackList.setEnabled(!state.busy);
        for (View action : detailActions) action.setEnabled(!state.busy);
        stateMessage();
        int queued = state.queueSize();
        queueAction.setVisibility(!editing && !selecting && state.filter == 4 && queued > 0 ? View.VISIBLE : View.GONE);
        queueAction.setEnabled(!state.busy);
        queueAction.setText(getString(R.string.apply_queued, queued));
        if (state.backupInfo != null) showBackupDialog();
        if (state.storageNotice != null) {
            Workspace.StorageRequest request = state.storageNotice;
            state.storageNotice = null;
            showStorageAccess(request);
        }
        if (state.showReleaseResults) {
            state.showReleaseResults = false;
            showReleaseOptions();
        }
        if (state.reviewNotice != null) {
            var review = state.reviewNotice;
            state.reviewNotice = null;
            showLibraryReview(review, "", -1);
        }
        if (state.publicationNotice != null) {
            var result = state.publicationNotice;
            state.publicationNotice = null;
            if (state.detail != null) showPublication(result);
        }
        if (state.releaseNotice != null) {
            ReleaseCatalog.Choice choice = state.releaseNotice;
            state.releaseNotice = null;
            showReleasePreview(choice);
        }
        if (state.renameNotice != null) {
            String name = state.renameNotice;
            state.renameNotice = null;
            showRenamePreview(name);
        }
        if (state.recognitionNotice != null) {
            Workspace.RecognitionCheck check = state.recognitionNotice;
            state.recognitionNotice = null;
            showRecognition(check);
        }
        if (state.recognitionBatchNotice != null) {
            List<Workspace.RecognitionCheck> checks = state.recognitionBatchNotice;
            state.recognitionBatchNotice = null;
            showRecognitionBatch(checks);
        }
        if (state.comparisonNotice != null) {
            List<Workspace.LocalComparison> comparisons = state.comparisonNotice;
            state.comparisonNotice = null;
            showComparisons(comparisons);
        }
        if (state.showCoverResults) {
            state.showCoverResults = false;
            showCoverOptions();
        }
        if (state.coverPreview != null && coverPreviewDialog == null) showCoverPreview(state.coverPreview);
    }

    private void updateStorageAccess() {
        boolean available = Build.VERSION.SDK_INT >= 30 && state.orderPreview == null
                && state.selectedRows.isEmpty() && (split || !state.showDetail);
        boolean needed = available && !DocumentTimes.hasFullAccess();
        storageAccess.setVisibility(needed ? View.VISIBLE : View.GONE);
        if (!needed) return;
        storageAccess.setText(compact ? "Доступ" : "Доступ к файлам");
        storageAccess.setContentDescription("Доступ к файлам. Открыть настройки");
        storageAccess.setEnabled(!state.busy);
    }

    private void updateEditorAction() {
        Workspace.Detail data = state.detail;
        boolean visible = state.orderPreview == null && state.selectedRows.isEmpty() && (split || state.showDetail)
                && data != null && data.readFailure() == null;
        applyEditor.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (!visible) return;
        boolean cover = tab == 1;
        boolean writable = data.row().track.writable();
        boolean ready = cover ? state.queued != null
                && state.queued.artwork().signature().equals(data.tags().signature())
                : !writable || hasTagChanges();
        String description = cover ? (writable ? "Вшить обложку в трек" : "Сохранить копию с обложкой")
                : (writable ? "Сохранить теги" : "Сохранить копию с тегами");
        applyEditor.setContentDescription(description);
        if (Build.VERSION.SDK_INT >= 26) applyEditor.setTooltipText(description);
        applyEditor.setEnabled(ready && !state.busy);
    }

    private boolean hasTagChanges() {
        if (state.detail == null) return false;
        var saved = state.detail.tags().fields();
        for (String field : Workspace.FIELDS) {
            if (!saved.optString(field).equals(state.draft.optString(field))) return true;
        }
        return false;
    }

    private void saveEditor() {
        if (!applyEditor.isEnabled() || state.detail == null) return;
        hideKeyboard();
        player.release();
        if (!state.detail.row().track.writable()) export(tab == 1);
        else if (tab == 1) state.applyQueue(state.detail.row());
        else state.save(null, false);
    }

    private void updateFilterLabel() {
        section.setContentDescription("Фильтр. " + Workspace.FILTERS[state.filter]);
        queryField.setHint(state.filter == Workspace.ARTISTS ? "Имя исполнителя" : "Поиск треков");
        section.setText(state.filter == 0 ? "Фильтр" : compact ? "Фильтр •" : Workspace.FILTERS[state.filter]);
    }

    private void stateMessage() {
        statusBar.setVisibility(state.message.isEmpty() ? View.GONE : View.VISIBLE);
        boolean savingOrder = state.busy && state.orderTotal > 0;
        boolean recognizing = state.busy && state.recognitionTotal > 0;
        boolean scanning = state.busy && state.scanTotal > 0;
        orderProgress.setVisibility(savingOrder || recognizing || scanning ? View.VISIBLE : View.GONE);
        if (scanning) {
            orderProgress.setMax(state.scanTotal);
            orderProgress.setProgress(state.scanDone, true);
            orderProgress.setContentDescription("Чтение тегов · " + state.scanDone + " из " + state.scanTotal);
        }
        if (savingOrder || recognizing) {
            orderProgress.setMax(savingOrder ? state.orderTotal : state.recognitionTotal);
            orderProgress.setProgress(savingOrder ? state.orderDone : state.recognitionDone, true);
            orderProgress.setContentDescription(recognizing ? "Прогресс анализа аудио" : "Прогресс сохранения порядка");
        }
        progress.setVisibility(state.busy && !scanning && !savingOrder && !recognizing ? View.VISIBLE : View.GONE);
        stop.setVisibility(state.busy && state.canCancel ? View.VISIBLE : View.GONE);
        String current = state.statusMessage();
        if (scanning) current = (100L * state.scanDone / state.scanTotal) + "%  ·  " + current;
        if (!statusText.getText().toString().equals(current)) statusText.setText(current);
    }

    private void renderDetail() {
        seenDetail = state.detailRevision;
        Workspace.Detail data = state.detail;
        Workspace.Row row = data == null ? null : data.row();
        int previousScroll = row == renderedRow && tab == builtTab ? detailScroll.getScrollY() : 0;
        renderedRow = row;
        builtTab = tab;
        detailActions.clear();
        detailContent.removeAllViews();
        if (data == null) {
            add(detailContent, label("Выберите трек в библиотеке", 17, R.color.muted, false), 12, 0, 0);
            return;
        }

        String title = data.tags().fields().optString("title");
        TextView trackTitle = label(title.isEmpty() ? row.track.name() : title, 23, R.color.text, true);
        trackTitle.setMaxLines(3);
        trackTitle.setEllipsize(TextUtils.TruncateAt.END);
        if (Build.VERSION.SDK_INT >= 28) trackTitle.setAccessibilityHeading(true);
        add(detailContent, trackTitle, 0, 3, 0);
        TextView filename = label(row.track.name(), 13, R.color.muted, false);
        filename.setMaxLines(2);
        filename.setEllipsize(TextUtils.TruncateAt.END);
        add(detailContent, filename, 0, 3, 0);
        if (row.modified > 0) {
            String modified = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                    .format(new Date(row.modified));
            add(detailContent, label("Дата изменения · " + modified, 12, R.color.muted, false), 0, 12, 0);
        }
        if (data.readFailure() != null) {
            add(detailContent, label(data.readFailure(), 15, R.color.error, false), 0, 12, 0);
            action("Распознать по звуку", false, () -> state.recognizeAudio(Collections.singletonList(data.row())));
            showBackupAction(data);
            return;
        }
        LinearLayout tabs = line();
        tabs.setBackground(shape(R.color.background, R.color.separator, 14));
        tabs.setPadding(dp(4), dp(4), dp(4), dp(4));
        Button tagTab = button("Теги", tab == 0, () -> setTab(0));
        Button coverTab = button("Обложка", tab == 1, () -> setTab(1));
        tagTab.setSelected(tab == 0);
        coverTab.setSelected(tab == 1);
        LinearLayout.LayoutParams tabSize = new LinearLayout.LayoutParams(0, WRAP, 1);
        tabSize.setMarginEnd(dp(8));
        tabs.addView(tagTab, tabSize);
        tabs.addView(coverTab, new LinearLayout.LayoutParams(0, WRAP, 1));
        add(detailContent, tabs, 0, 14, 0);
        if (row.error != null) add(detailContent, label(row.error, 14, R.color.error, false), 0, 10, 0);
        if (tab == 0) showTags(data);
        else showCover(data);
        detailScroll.post(() -> detailScroll.scrollTo(0, previousScroll));
    }

    private void showTags(Workspace.Detail data) {
        Workspace.RecognitionCheck check = state.audioChecks.get(data.row());
        var release = button(state.releases.isEmpty() ? "Найти релиз" : "Релизы · " + state.releases.size(),
                false, () -> { if (state.releases.isEmpty()) searchCatalog(false); else showReleaseOptions(); });
        var audio = button(check == null ? "Распознать по звуку" : "Сверить результат", false, () -> {
            if (check == null) state.recognizeAudio(Collections.singletonList(data.row()));
            else showRecognition(check);
        });
        detailActions.add(release);
        detailActions.add(audio);
        if (compactWindow()) {
            add(detailContent, release, 0, 7, 0);
            add(detailContent, audio, 0, 7, 0);
        } else {
            var tools = line();
            var left = new LinearLayout.LayoutParams(0, MATCH, 1);
            left.setMarginEnd(dp(8));
            tools.addView(release, left);
            tools.addView(audio, new LinearLayout.LayoutParams(0, MATCH, 1));
            add(detailContent, tools, 0, 12, 0);
        }
        if (state.chosenEdition != null) {
            add(detailContent, label(state.chosenEdition.name() + " · " + state.chosenEdition.provider().label,
                    14, R.color.accent, false), 0, 10, 0);
        }
        addTagGroup("Трек и участники", 0, 1, 7);
        addTagGroup("Альбом и нумерация", 2, 3, 4, 5, 6, 8);
        add(detailContent, label("Инструменты", 16, R.color.text, true), 8, 10, 0);
        action("Исправить оформление тегов", false, state::clean);
        action("Заполнить из имени файла", false, this::fillFromFilename);
        if (!fromPlayer) action("Переименовать файл по тегам", false, () -> {
            if (hasTagChanges()) {
                state.setMessage("Сначала подтвердите изменения тегов галочкой.");
            } else state.suggestRename();
        });
        if (data.row().track.writable()) action("Сохранить копию", false, () -> export(false));
        showBackupAction(data);
    }

    private void addTagGroup(String heading, int... indices) {
        var group = column();
        group.setPadding(dp(14), dp(12), dp(14), dp(4));
        group.setBackground(shape(R.color.surface, R.color.separator, 14));
        TextView title = label(heading, 16, R.color.text, true);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        add(group, title, 0, 9, 0);
        for (int index : indices) {
            String field = Workspace.FIELDS[index];
            var editor = new EditText(this);
            editor.setId(View.generateViewId());
            TextView fieldLabel = label(Workspace.LABELS[index], 13, R.color.muted, true);
            fieldLabel.setLabelFor(editor.getId());
            add(group, fieldLabel, 0, 4, 0);
            editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            editor.setTextSize(16);
            editor.setTextColor(color(R.color.text));
            editor.setMinHeight(dp(48));
            editor.setMaxLines(4);
            editor.setPadding(dp(12), dp(8), dp(12), dp(8));
            editor.setBackground(inputBackground());
            editor.setText(state.draft.optString(field));
            watch(editor, value -> {
                Workspace.put(state.draft, field, value);
                updateEditorAction();
            });
            detailActions.add(editor);
            add(group, editor, 0, 10, 0);
            if ("label".equals(field)) add(group, button("Проверить в SoundCloud", false, this::requestPublication), 0, 6, 0);
            if ("label".equals(field)) add(group, label("Сверьте лейбл с изданием. Издатель и ℗ сохранятся.", 13, R.color.muted, false), 0, 8, 0);
            if ("artist".equals(field)) {
                var tip = label("Несколько исполнителей  ·  Подробнее", 13, R.color.accent, true);
                tip.setMinHeight(dp(44));
                tip.setGravity(Gravity.CENTER_VERTICAL);
                tip.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("Несколько исполнителей")
                        .setMessage("Для обычного отображения используйте Oliverse & Myro. Если в имени группы есть &, пишите Dodge & Fuski x Virtual Riot.\n\nТочка с запятой создаёт отдельные значения в полях исполнителя, исполнителя альбома и ремиксера. Некоторые плееры покажут только одно из них.")
                        .setPositiveButton("Понятно", null).show());
                add(group, tip, 0, 4, 0);
            }
        }
        add(detailContent, group, 0, 12, 0);
    }

    private void requestPublication() {
        var form = column();
        String artist = state.draft.optString("artist").trim(), title = state.draft.optString("title").trim();
        if (!artist.isEmpty() && !title.isEmpty()) {
            add(form, label(artist + " — " + title, 15, R.color.text, true), 0, 6, 0);
        }
        var link = catalogField(form, "Или вставьте ссылку на трек или подборку", "");
        link.setHint("https://soundcloud.com/…");
        link.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        link.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(2048)});
        add(form, label("Вставьте полный адрес публикации. Проверим данные страницы без отправки файла.",
                14, R.color.muted, false), 0, 8, 0);
        var dialog = new AlertDialog.Builder(this).setTitle("Проверка SoundCloud").setView(editionScroll(form))
                .setNegativeButton("Отмена", null)
                .setPositiveButton("По ссылке", (d, w) -> state.inspectPublication(link.getText().toString().trim()));
        if (!artist.isEmpty() && !title.isEmpty()) {
            dialog.setNeutralButton("По тегам", (d, w) -> state.inspectPublication(null));
        }
        var window = dialog.show();
        var submit = window.getButton(AlertDialog.BUTTON_POSITIVE);
        submit.setEnabled(false);
        watch(link, value -> submit.setEnabled(!value.trim().isEmpty()));
    }

    private void showPublication(org.json.JSONObject result) {
        var links = result.optJSONArray("links");
        if (links != null) {
            if (links.length() == 0) {
                state.setMessage("Точная версия не найдена. Попробуйте ссылку на публикацию.");
            } else if (links.length() == 1) {
                state.inspectPublication(links.optString(0));
            } else {
                String[] items = new String[links.length()];
                for (int i = 0; i < items.length; i++) items[i] = links.optString(i).replace("https://soundcloud.com/", "");
                new AlertDialog.Builder(this).setTitle("Выберите публикацию")
                        .setItems(items, (d, i) -> state.inspectPublication(links.optString(i)))
                        .setNegativeButton("Отмена", null).show();
            }
            return;
        }
        var form = column();
        for (String line : result.optString("text").split("\n")) {
            add(form, label(line, 15, R.color.text, false), 0, 10, 0);
        }
        var dialog = new AlertDialog.Builder(this).setTitle("Сведения SoundCloud")
                .setView(editionScroll(form)).setNegativeButton("Закрыть", null);
        String name = result.optString("candidate");
        var selected = state.detail;
        if (!name.isEmpty() && selected.row().track.writable()) {
            dialog.setPositiveButton("Лейбл в черновик", (d, w) -> {
                if (state.detail != selected || state.busy) return;
                Workspace.put(state.draft, "label", name);
                state.detailRevision++;
                state.setMessage("Проверьте лейбл и подтвердите изменения галочкой.");
            });
        }
        dialog.show();
    }

    private void showBackupAction(Workspace.Detail data) {
        if (data.backup() && data.row().track.writable()) {
            action("Вернуть теги и обложку из копии", false, () -> confirm("Восстановить трек из копии?",
                    "Последняя резервная копия заменит текущие теги и обложку с сохранением времени изменения файла.",
                    "Восстановить", () -> { player.release(); state.restore(); }));
        }
    }

    private void fillFromFilename() {
        String name = state.detail.row().track.name();
        String[] parts = name.substring(0, name.lastIndexOf('.')).split("\\s+[-–—]\\s+", 2);
        if (parts.length != 2 || parts[0].trim().isEmpty() || parts[1].trim().isEmpty()) {
            state.setMessage("Нужно имя файла в формате «Исполнитель - Название».");
            return;
        }
        Workspace.put(state.draft, "artist", parts[0].trim());
        Workspace.put(state.draft, "title", parts[1].trim());
        state.detailRevision++;
        state.clean();
    }

    private void showRenamePreview(String suggested) {
        if (state.detail == null) return;
        String original = state.detail.row().track.name();
        var content = column();
        content.setPadding(dp(20), dp(8), dp(20), 0);
        add(content, label("Текущее имя", 13, R.color.muted, true), 0, 3, 0);
        add(content, label(original, 15, R.color.text, false), 0, 12, 0);
        EditText name = catalogField(content, "Новое имя файла", suggested);
        var dialog = new AlertDialog.Builder(this).setTitle("Переименовать по тегам")
                .setView(editionScroll(content)).setNegativeButton("Отмена", null)
                .setPositiveButton("Переименовать", null).create();
        dialog.show();
        Button apply = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        apply.setEnabled(!original.equals(suggested));
        watch(name, text -> apply.setEnabled(!text.isEmpty() && !text.equals(original)));
        apply.setOnClickListener(view -> {
            dialog.dismiss();
            hideKeyboard();
            player.release();
            state.rename(name.getText().toString());
        });
    }

    private void showRecognition(Workspace.RecognitionCheck check) {
        var content = column();
        add(content, label(check.row().track.name(), 15, R.color.text, true), 0, 8, 0);
        AudioRecognition.Result result = check.result();
        if (result == null || result.candidates().isEmpty()) {
            String warning = result == null ? check.error() : result.warning();
            add(content, label(warning.isEmpty() ? "Совпадение по звучанию не найдено." : warning,
                    14, R.color.muted, false), 0, 8, 0);
        } else {
            add(content, label("Одна запись может быть опубликована под разными именами. Сверьте версию на слух.",
                    13, R.color.muted, false), 0, 8, 0);
            if (!result.warning().isEmpty()) add(content, label(result.warning(), 13, R.color.muted, false), 0, 8, 0);
            if (result.candidates().size() > 1) {
                add(content, label("Фрагменты дали разные ответы. Прослушайте трек и проверьте версию.", 14,
                        R.color.error, false), 0, 8, 0);
            }
        }
        var dialog = new AlertDialog.Builder(this).setTitle("Проверка по звучанию")
                .setView(editionScroll(content)).setNegativeButton("Закрыть", null)
                .setNeutralButton("Сравнить файлы", (window, which) -> {
                    state.selectedRows.clear();
                    state.selectedRows.add(check.row());
                    state.showDetail = false;
                    render();
                    state.setMessage("Выберите другой трек и откройте «Сравнить звучание» в меню.");
                }).create();
        add(content, button("Распознать ещё раз", false, () -> {
            dialog.dismiss();
            state.recognizeAudio(Collections.singletonList(check.row()));
        }), 0, 8, 0);
        if (result != null) for (AudioRecognition.Candidate candidate : result.candidates()) {
            var card = column();
            card.setPadding(dp(12), dp(12), dp(12), dp(12));
            card.setBackground(shape(R.color.background, R.color.outline, 12));
            add(card, label(candidate.title(), 17, R.color.text, true), 0, 4, 0);
            add(card, label(candidate.artist(), 14, R.color.text, false), 0, 6, 0);
            String evidence = "Shazam · " + candidate.votes() + " из " + result.attempts() + " фрагментов";
            add(card, label(evidence, 13, R.color.accent, true), 0, 4, 0);
            if (candidate.skewed() || candidate.votes() < 2) {
                add(card, label("Требуется проверка версии", 13, R.color.error, false), 0, 4, 0);
            }
            if (!candidate.album().isEmpty()) add(card, label(candidate.album(), 13, R.color.muted, false), 0, 4, 0);
            if (!candidate.year().isEmpty()) add(card, label(candidate.year(), 13, R.color.muted, false), 0, 4, 0);
            add(card, button("Заполнить черновик", true, () -> {
                dialog.dismiss();
                setTab(0);
                state.useAudioMatch(check, candidate);
            }), 4, 0, 0);
            add(content, card, 6, 8, 0);
        }
        dialog.show();
    }

    private void showRecognitionBatch(List<Workspace.RecognitionCheck> checks) {
        String[] descriptions = new String[checks.size()];
        for (int i = 0; i < checks.size(); i++) {
            Workspace.RecognitionCheck check = checks.get(i);
            AudioRecognition.Result result = check.result();
            String summary = result != null && !result.candidates().isEmpty()
                    ? result.candidates().get(0).artist() + " – " + result.candidates().get(0).title()
                    : "Совпадение не найдено";
            descriptions[i] = check.row().track.name() + "\n" + summary;
        }
        new AlertDialog.Builder(this).setTitle("Результаты распознавания")
                .setItems(descriptions, (dialog, which) -> confirmDiscard(() -> {
                    setTab(0);
                    state.reviewAudio(checks.get(which));
                })).setNegativeButton("Закрыть", null).show();
    }

    private void showComparisons(List<Workspace.LocalComparison> comparisons) {
        var content = column();
        if (!comparisons.isEmpty()) {
            add(content, label("Первый выбранный файл", 12, R.color.muted, true), 0, 3, 0);
            add(content, label(comparisons.get(0).reference().track.name(), 15, R.color.text, true), 0, 8, 0);
        }
        for (Workspace.LocalComparison comparison : comparisons) {
            var card = column();
            card.setPadding(dp(12), dp(12), dp(12), dp(12));
            card.setBackground(shape(R.color.background, R.color.outline, 12));
            add(card, label(comparison.compared().track.name(), 15, R.color.text, true), 0, 5, 0);
            AudioRecognition.Comparison result = comparison.result();
            if (result == null) add(card, label(comparison.error(), 13, R.color.error, false), 0, 0, 0);
            else {
                String verdict = result.consistent() ? "Совпали все проверенные фрагменты"
                        : result.windows().size() == 3 ? "Совпадение в середине трека не подтверждено"
                        : "Совпадение записи не подтверждено";
                add(card, label(verdict,
                        14, result.consistent() ? R.color.accent : R.color.muted, true), 0, 5, 0);
                StringBuilder evidence = new StringBuilder("Сходство отпечатков");
                for (SoundFingerprint.Overlap overlap : result.windows()) evidence.append(" · ").append(Math.round(overlap.similarity() * 100)).append("%");
                add(card, label(evidence.toString(), 13, R.color.muted, false), 0, 0, 0);
            }
            add(content, card, 6, 8, 0);
        }
        new AlertDialog.Builder(this).setTitle("Сравнение звучания").setView(editionScroll(content))
                .setNegativeButton("Закрыть", null).show();
    }

    private void showCover(Workspace.Detail data) {
        LinearLayout currentCover = artworkCard(R.color.surface);
        add(currentCover, label(data.tags().hasCover() ? "Встроенная обложка" : "Встроенной обложки нет",
                16, R.color.text, true), 0, 3, 0);
        Documents.EmbeddedCover embedded = data.tags().coverImage();
        if (embedded != null) {
            String dimensions = coverDimensions(embedded.width(), embedded.height());
            add(currentCover, label(dimensions, 14, R.color.muted, true), 0, 0, 0);
            image(currentCover, embedded.bitmap(), "Встроенная обложка", dimensions);
        }
        if (data.tags().hasCover() && (embedded == null || embedded.bitmap() == null)) {
            add(currentCover, label("Не удалось отобразить изображение", 13, R.color.muted, false), 5, 0, 0);
        }
        if (state.candidates.isEmpty()) action("Найти обложки", true, () -> searchCatalog(true));
        else action("Выбрать обложку · " + state.candidates.size(), true, this::showCoverOptions);
        action("Выбрать изображение", false, this::chooseImageSource);
        if (state.chosenEdition != null) {
            action("Обложка выбранного релиза", false, () -> openEditionCover(state.chosenEdition));
        }
        if (state.queued != null) {
            LinearLayout pendingCover = artworkCard(R.color.highlight);
            Documents.Artwork pending = state.queued.artwork();
            add(pendingCover, label("Новая обложка", 17, R.color.text, true), 0, 3, 0);
            add(pendingCover, label(coverSize(pending), 14, R.color.muted, true), 0, 0, 0);
            image(pendingCover, state.queued.preview(), "Новая обложка", coverSize(pending));
            boolean stale = !state.queued.artwork().signature().equals(data.tags().signature());
            if (stale) {
                add(pendingCover, label("Файл изменился. Выберите обложку заново.", 14, R.color.error, false), 0, 8, 0);
            } else {
                String hint = data.row().track.writable() ? "Галочка вшивает обложку в трек"
                        : "Галочка сохраняет копию с обложкой";
                add(pendingCover, label(hint, 14, R.color.text, false), 0, 8, 0);
            }
            detailAction(pendingCover, "Убрать из очереди", false, () -> state.removeQueue(data.row()));
        }
    }

    private LinearLayout artworkCard(int background) {
        var card = column();
        card.setBackground(shape(background, R.color.separator, 14));
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        add(detailContent, card, 4, 8, 0);
        return card;
    }

    private void searchCatalog(boolean covers) {
        if (state.detail == null || state.busy) return;
        var form = column();
        form.setPadding(dp(20), dp(12), dp(20), 0);
        add(form, label((covers ? "Cover Art Archive" : "MusicBrainz") + " · Apple Music · Deezer",
                13, R.color.muted, false), 0, 10, 0);
        String title = state.draft.optString("title").trim(), artist = state.draft.optString("artist").trim();
        String file = state.detail.row().track.name();
        String[] parts = file.substring(0, file.lastIndexOf('.')).split("\\s+[-–—]\\s+", 2);
        if (parts.length == 2) {
            if (artist.isEmpty()) artist = parts[0].trim();
            if (title.isEmpty()) title = parts[1].trim();
        }
        EditText artistEntry = catalogField(form, "Исполнитель", artist);
        EditText titleEntry = catalogField(form, "Название трека", title);
        EditText albumEntry = catalogField(form, "Название релиза (необязательно)", "");
        var scroll = new ScrollView(this);
        scroll.addView(form);
        var dialog = new AlertDialog.Builder(this).setTitle(covers ? "Поиск обложек" : "Поиск релизов")
                .setView(scroll).setNegativeButton("Отмена", null).setPositiveButton("Найти", null).create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            ReleaseCatalog.Query query = state.catalogQuery(artistEntry.getText().toString(),
                    titleEntry.getText().toString(), albumEntry.getText().toString());
            if (query.artist().isEmpty() || query.title().isEmpty()) {
                (query.artist().isEmpty() ? artistEntry : titleEntry).setError("Заполните поле для поиска.");
                return;
            }
            dialog.dismiss();
            detailScroll.scrollTo(0, 0);
            if (covers) state.searchCovers(query, null);
            else state.searchReleases(query);
        });
    }

    private EditText catalogField(LinearLayout form, String name, String value) {
        var input = new EditText(this);
        input.setId(View.generateViewId());
        var caption = label(name, 13, R.color.muted, true);
        caption.setLabelFor(input.getId());
        add(form, caption, 0, 2, 0);
        input.setTextColor(color(R.color.text));
        input.setTextSize(16);
        input.setSingleLine(true);
        input.setMinHeight(dp(48));
        input.setPadding(dp(12), 0, dp(12), 0);
        input.setBackground(inputBackground());
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(250)});
        input.setText(value);
        add(form, input, 0, 10, 0);
        return input;
    }

    private void showReleaseOptions() {
        if (state.detail == null || state.releases.isEmpty()) return;
        var choices = column();
        var dialog = new AlertDialog.Builder(this).setTitle("Выберите релиз")
                .setView(editionScroll(choices)).setNegativeButton("Закрыть", null)
                .setNeutralButton("Новый поиск", (window, which) -> searchCatalog(false)).create();
        for (ReleaseCatalog.Edition edition : state.releases) {
            var card = line();
            card.setPadding(dp(14), dp(12), dp(14), dp(12));
            card.setBackground(new RippleDrawable(ColorStateList.valueOf(color(R.color.ripple)),
                    shape(R.color.background, R.color.outline, 14), null));
            var info = column();
            String metadata = editionMetadata(edition);
            String warning = editionWarning(edition);
            String duration = editionDuration(edition);
            var source = line();
            source.addView(label(edition.provider().label, 12, R.color.accent, true),
                    new LinearLayout.LayoutParams(0, WRAP, 1));
            if (!duration.isEmpty()) source.addView(label(duration, 12, R.color.muted, true));
            add(info, source, 0, 4, 0);
            add(info, label(edition.name(), 17, R.color.text, true), 0, 0, 0);
            if (!edition.artist().isEmpty())
                add(info, label(LibraryText.credit(edition.artist()), 14, R.color.text, false), 3, 0, 0);
            String track = edition.trackTitle();
            if (!track.isEmpty() && !track.equalsIgnoreCase(edition.name())) {
                add(info, label("Трек · " + track, 13, R.color.muted, false), 5, 0, 0);
            }
            if (!metadata.isEmpty()) add(info, label(metadata, 13, R.color.muted, false), 5, 0, 0);
            if (!warning.isEmpty()) add(info, label(warning, 13, R.color.accent, false), 5, 0, 0);
            info.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            card.addView(info, new LinearLayout.LayoutParams(0, WRAP, 1));
            var arrow = label("›", 24, R.color.muted, false);
            arrow.setGravity(Gravity.END);
            arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            card.addView(arrow, new LinearLayout.LayoutParams(dp(26), WRAP));
            card.setFocusable(true);
            String description = edition.name() + ". " + edition.artist() + ". " + edition.provider().label;
            if (!track.isEmpty() && !track.equalsIgnoreCase(edition.name())) description += ". Трек " + track;
            if (!metadata.isEmpty()) description += ". " + metadata;
            if (!duration.isEmpty()) description += ". " + duration;
            if (!warning.isEmpty()) description += ". " + warning;
            card.setContentDescription(description);
            card.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override
                public void onInitializeAccessibilityNodeInfo(View view, AccessibilityNodeInfo node) {
                    super.onInitializeAccessibilityNodeInfo(view, node);
                    node.setClassName(Button.class.getName());
                }
            });
            card.setOnClickListener(view -> {
                dialog.dismiss();
                state.resolveRelease(edition);
            });
            add(choices, card, 0, 8, 0);
        }
        dialog.show();
    }

    private ScrollView editionScroll(LinearLayout content) {
        content.setPadding(dp(16), dp(8), dp(16), dp(8));
        var scroll = new ScrollView(this);
        scroll.setClipToPadding(false);
        scroll.addView(content);
        return scroll;
    }

    private String editionMetadata(ReleaseCatalog.Edition edition) {
        var parts = new ArrayList<String>();
        if (!edition.date().isEmpty()) parts.add(edition.date());
        if (!edition.country().isEmpty()) parts.add(edition.country().equals("XW") ? "Весь мир" : edition.country());
        if (!edition.format().isEmpty()) parts.add(edition.format());
        if (edition.position() > 0) parts.add("Трек " + edition.position());
        if (state.releases.stream().anyMatch(other -> other != edition && other.provider() == edition.provider()
                && other.name().equalsIgnoreCase(edition.name()) && !other.id().equals(edition.id()))) {
            parts.add("ID " + edition.id().substring(0, Math.min(12, edition.id().length())));
        }
        if (!edition.official()) parts.add("Неофициальное издание");
        return String.join(" · ", parts);
    }

    private String editionDuration(ReleaseCatalog.Edition edition) {
        return formatDuration(edition.length());
    }

    private static String formatDuration(long millis) {
        long seconds = Math.round(millis / 1000.0);
        return seconds <= 0 ? "" : String.format(Locale.getDefault(), "%d:%02d", seconds / 60, seconds % 60);
    }

    private String editionWarning(ReleaseCatalog.Edition edition) {
        long local = Math.round(state.detail.tags().duration() * 1000);
        return ReleaseCatalog.durationDiffers(local, edition.length())
                ? "Длительность отличается · в файле " + formatDuration(local) : "";
    }

    private void showReleasePreview(ReleaseCatalog.Choice choice) {
        var content = column();
        add(content, label(choice.edition().provider().label, 13, R.color.accent, true), 0, 8, 0);
        String album = choice.tags().get("album");
        if (album != null && !album.equals(choice.edition().name())
                && album.equals(state.preferredAlbum(new org.json.JSONObject(choice.tags())))) {
            add(content, label("Название альбома из ваших правок", 13, R.color.accent, false), 0, 8, 0);
        }
        String warning = editionWarning(choice.edition());
        if (!choice.review().isEmpty()) add(content, label(choice.review(), 14, R.color.accent, false), 0, 8, 0);
        if (!warning.isEmpty()) add(content, label(warning, 13, R.color.accent, false), 0, 8, 0);
        var fields = column();
        fields.setBackground(shape(R.color.background, R.color.outline, 12));
        fields.setPadding(dp(14), dp(12), dp(14), dp(12));
        var historical = new android.widget.CheckBox(this);
        var imprint = new android.widget.CheckBox(this);
        if (!choice.tags().getOrDefault("label", "").isEmpty()) {
            imprint.setText("Перенести лейбл в черновик");
            imprint.setTextColor(getColor(R.color.text));
            add(content, imprint, 0, 8, 0);
        }
        historical.setChecked(true);
        historical.setText("Как в публикации артиста или лейбла");
        historical.setTextColor(getColor(R.color.text));
        if (choice.storeTags() != null) add(content, historical, 0, 8, 0);
        Runnable renderCredit = () -> {
            fields.removeAllViews();
            var tags = historical.isChecked() ? choice.tags() : choice.storeTags();
            for (int i = 0; i < Workspace.FIELDS.length; i++) {
                String value = tags.get(Workspace.FIELDS[i]);
                if (value != null && !value.isEmpty()) addReleaseField(fields, Workspace.LABELS[i], value);
            }
            if (!choice.barcode().isEmpty()) addReleaseField(fields, "Штрихкод", choice.barcode());
        };
        historical.setOnCheckedChangeListener((view, checked) -> renderCredit.run());
        renderCredit.run();
        add(content, fields, 0, 0, 0);
        var dialog = new AlertDialog.Builder(this).setTitle(choice.edition().name())
                .setView(editionScroll(content))
                .setNegativeButton("Назад", (view, which) -> showReleaseOptions())
                .setPositiveButton("Заполнить теги", (view, which) -> {
                    setTab(0);
                    var chosen = new java.util.LinkedHashMap<>(historical.isChecked() ? choice.tags() : choice.storeTags());
                    if (!imprint.isChecked()) chosen.remove("label");
                    state.useRelease(choice, chosen);
                }).create();
        add(content, button("Обложка этого релиза", false, () -> {
            dialog.dismiss();
            openEditionCover(choice.edition());
        }), 8, 0, 0);
        dialog.show();
    }

    private void addReleaseField(LinearLayout fields, String name, String value) {
        if (fields.getChildCount() != 0) {
            View separator = divider();
            separator.setMinimumHeight(dp(1));
            add(fields, separator, 8, 8, 0);
        }
        add(fields, label(name, 12, R.color.muted, true), 0, 2, 0);
        add(fields, label(value, 16, R.color.text, false), 0, 0, 0);
    }

    private void showCoverOptions() {
        if (state.detail == null || state.candidates.isEmpty()) return;
        var choices = column();
        var dialog = new AlertDialog.Builder(this).setTitle("Выберите обложку")
                .setView(editionScroll(choices)).setNegativeButton("Закрыть", null)
                .setNeutralButton("Новый поиск", (window, which) -> searchCatalog(true)).create();
        for (ReleaseCatalog.Cover candidate : state.candidates) {
            ReleaseCatalog.Edition edition = candidate.edition();
            var row = line();
            row.setPadding(dp(12), dp(12), dp(12), dp(12));
            row.setBackground(shape(R.color.background, R.color.outline, 12));
            var thumbnail = new ImageView(this);
            thumbnail.setImageBitmap(candidate.preview());
            thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
            thumbnail.setContentDescription("Обложка издания «" + edition.name() + "»");
            int thumbnailSize = dp(compact ? 64 : 84);
            row.addView(thumbnail, new LinearLayout.LayoutParams(thumbnailSize, thumbnailSize));
            var info = column();
            var infoSize = new LinearLayout.LayoutParams(0, WRAP, 1);
            infoSize.setMarginStart(dp(12));
            row.addView(info, infoSize);
            add(info, label(edition.name(), 16, R.color.text, true), 0, 3, 0);
            add(info, label(coverDimensions(candidate.width(), candidate.height()), 14, R.color.text, true), 0, 6, 0);
            if (candidate.lowDetail()) {
                add(info, label("Мало деталей · проверьте в предпросмотре", 13, R.color.accent, false), 0, 5, 0);
            }
            add(info, label(candidate.source(), 12, R.color.accent, true), 0, 4, 0);
            String metadata = editionMetadata(edition);
            if (!metadata.isEmpty()) add(info, label(metadata, 13, R.color.muted, false), 0, 5, 0);
            String warning = editionWarning(edition);
            if (!warning.isEmpty()) add(info, label(warning, 13, R.color.accent, false), 0, 5, 0);
            add(info, button("В предпросмотр", false, () -> {
                dialog.dismiss();
                setTab(1);
                detailScroll.scrollTo(0, 0);
                state.chooseCover(null, candidate);
            }), 0, 0, 0);
            add(choices, row, 6, 9, 0);
        }
        dialog.show();
    }

    private void showCoverPreview(Workspace.PreparedCover preview) {
        var content = column();
        add(content, label(coverSize(preview.artwork()), 17, R.color.text, true), 0, 3, 0);
        add(content, label("Размер для записи", 13, R.color.muted, false), 0, 8, 0);
        image(content, preview.preview(), "Предпросмотр обложки", coverSize(preview.artwork()));
        coverPreviewDialog = new AlertDialog.Builder(this).setTitle("Предпросмотр обложки")
                .setView(editionScroll(content))
                .setNegativeButton("Отмена", (window, which) -> state.discardCoverPreview())
                .setPositiveButton("Выбрать обложку", (window, which) -> state.queueCoverPreview())
                .setOnCancelListener(window -> state.discardCoverPreview())
                .create();
        coverPreviewDialog.setOnDismissListener(dialog -> coverPreviewDialog = null);
        coverPreviewDialog.show();
    }

    private static String coverSize(Documents.Artwork artwork) {
        String format = "image/png".equals(artwork.mime()) ? "PNG" : "JPEG";
        return coverDimensions(artwork.width(), artwork.height()) + " · " + format;
    }

    private static String coverDimensions(int width, int height) {
        return width + " × " + height + " пикс.";
    }

    private void openEditionCover(ReleaseCatalog.Edition edition) {
        if (state.detail == null || state.busy) return;
        setTab(1);
        detailScroll.scrollTo(0, 0);
        ReleaseCatalog.Query query = new ReleaseCatalog.Query(edition.artist(), edition.trackTitle(), "", edition.name(),
                Math.round(state.detail.tags().duration() * 1000));
        state.searchCovers(query, edition);
    }

    private void action(String text, boolean primary, Runnable handler) {
        detailAction(detailContent, text, primary, handler);
    }

    private void detailAction(LinearLayout parent, String text, boolean primary, Runnable handler) {
        Button button = button(text, primary, handler);
        detailActions.add(button);
        add(parent, button, 0, 7, 0);
    }

    private void image(LinearLayout parent, Bitmap bitmap, String description, String dimensions) {
        if (bitmap == null) return;
        var frame = new FrameLayout(this);
        frame.setContentDescription(description + ". Открыть на весь экран");
        frame.setFocusable(true);
        frame.setOnClickListener(view -> showFullscreenCover(bitmap, description, dimensions));
        if (Build.VERSION.SDK_INT >= 26) frame.setTooltipText("На весь экран");
        var view = new ImageView(this);
        view.setImageBitmap(bitmap);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        view.setBackground(shape(R.color.background, R.color.outline, 10));
        view.setClipToOutline(true);
        frame.addView(view, new FrameLayout.LayoutParams(MATCH, MATCH));
        var expand = new ImageView(this);
        expand.setImageResource(R.drawable.ic_expand_cover);
        expand.setImageTintList(ColorStateList.valueOf(color(R.color.text)));
        expand.setBackground(shape(R.color.surface, R.color.outline, 8));
        expand.setPadding(dp(7), dp(7), dp(7), dp(7));
        expand.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        var expandSize = new FrameLayout.LayoutParams(dp(32), dp(32), Gravity.BOTTOM | Gravity.END);
        expandSize.setMargins(dp(6), dp(6), dp(6), dp(6));
        frame.addView(expand, expandSize);
        int size = dp(compact ? 144 : 176);
        var params = new LinearLayout.LayoutParams(size, size);
        params.gravity = Gravity.CENTER_HORIZONTAL;
        params.setMargins(0, dp(8), 0, dp(10));
        parent.addView(frame, params);
    }

    private void showFullscreenCover(Bitmap bitmap, String title, String dimensions) {
        if (fullscreenCoverDialog != null) return;
        var dialog = new Dialog(this, R.style.Theme_TagCleaner);
        fullscreenCoverDialog = dialog;
        var content = column();
        content.setBackgroundColor(color(R.color.background));

        var toolbar = line();
        toolbar.setPadding(dp(16), dp(6), dp(8), dp(6));
        var info = column();
        add(info, label(title, 17, R.color.text, true), 0, 2, 0);
        add(info, label(dimensions, 13, R.color.muted, false), 0, 0, 0);
        toolbar.addView(info, new LinearLayout.LayoutParams(0, WRAP, 1));
        Button close = button("×", false, dialog::dismiss);
        close.setTextSize(24);
        close.setContentDescription("Закрыть просмотр обложки");
        toolbar.addView(close, new LinearLayout.LayoutParams(dp(48), WRAP));
        content.addView(toolbar, new LinearLayout.LayoutParams(MATCH, WRAP));

        var image = new ImageView(this);
        image.setImageBitmap(bitmap);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setContentDescription(title + ". " + dimensions);
        var imageSize = new LinearLayout.LayoutParams(MATCH, 0, 1);
        imageSize.setMargins(dp(8), dp(4), dp(8), dp(8));
        content.addView(image, imageSize);

        dialog.setContentView(content);
        dialog.setOnDismissListener(window -> fullscreenCoverDialog = null);
        dialog.show();
        var window = dialog.getWindow();
        if (window != null) {
            window.setLayout(MATCH, MATCH);
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(false);
                content.setOnApplyWindowInsetsListener((view, insets) -> {
                    var padding = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    view.setPadding(padding.left, padding.top, padding.right, padding.bottom);
                    return insets;
                });
                int flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                var controller = window.getInsetsController();
                if (controller != null) controller.setSystemBarsAppearance(
                        getResources().getBoolean(R.bool.light_system_bars) ? flags : 0, flags);
                content.requestApplyInsets();
            }
        }
    }

    private void setTab(int tab) {
        hideKeyboard();
        this.tab = tab;
        render();
    }

    private void chooseSection() {
        new AlertDialog.Builder(this).setTitle("Разделы библиотеки")
                .setSingleChoiceItems(Workspace.FILTERS, state.filter, (dialog, selected) -> {
                    state.filter = selected;
                    state.listIndex = 0;
                    state.listOffset = 0;
                    dialog.dismiss();
                    render();
                }).setNegativeButton("Отмена", null).show();
    }

    private void showLibraryReview(Workspace.Review review, String kind, int groupIndex) {
        var report = review.report();
        boolean saved = report.optBoolean("saved");
        var groups = report.optJSONArray("groups");
        var choices = new ArrayList<AlbumOption>();
        var actions = new ArrayList<Runnable>();
        var builder = new AlertDialog.Builder(this);
        if (kind.isEmpty()) {
            builder.setTitle(saved ? "Подтверждённые решения" : "Проверка библиотеки");
            String summary = (saved ? "Подтверждено · " : "С замечаниями · ") + report.optInt("affected") + " из " + report.optInt("total")
                    + "\nСверено по звуку · " + report.optInt("checked") + "   Пропущено · " + report.optInt("skipped")
                    + "\nПроверка по сохранённым данным, без сети.";
            choices.add(new AlbumOption("Итоги",summary,"Как сверить треки по звуку"));
            actions.add(() -> new AlertDialog.Builder(this).setTitle("Проверка звучания")
                    .setMessage("Выделите группу в отчёте или зажмите трек в библиотеке. В меню выберите «Распознать по звуку». После распознавания откройте проверку заново.")
                    .setPositiveButton("Назад",(d,w) -> showLibraryReview(review,"",-1)).show());
            var counts = new java.util.LinkedHashMap<String, Set<Integer>>();
            for (int i=0; i<groups.length(); i++) {
                var group = groups.optJSONObject(i);
                String label = group.optString("label");
                var ids = counts.computeIfAbsent(label, unused -> new LinkedHashSet<>());
                var members = group.optJSONArray("members");
                for (int n=0; n<members.length(); n++) ids.add(members.optJSONObject(n).optInt("i"));
            }
            counts.forEach((label,ids) -> {
                choices.add(new AlbumOption(label,"","Треков · " + ids.size()));
                actions.add(() -> showLibraryReview(review,label,-1));
            });
            builder.setNegativeButton("Закрыть",null)
                    .setNeutralButton(saved ? "К проверке" : "Подтверждённые",
                            (d,w) -> state.reviewLibrary(!saved,new org.json.JSONArray()));
        } else if (groupIndex < 0) {
            builder.setTitle(kind);
            for (int i=0; i<groups.length(); i++) {
                var group = groups.optJSONObject(i);
                if (!kind.equals(group.optString("label"))) continue;
                int index = i;
                var members = group.optJSONArray("members");
                choices.add(new AlbumOption(group.optString("scope"),
                        members.optJSONObject(0).optJSONArray("reasons").optString(0),"Треков · " + members.length()));
                actions.add(() -> showLibraryReview(review,kind,index));
                if ("album".equals(group.optString("kind")) && !saved)
                    builder.setPositiveButton("Сверить названия",(d,w) -> chooseAlbum());
            }
            builder.setNegativeButton("Назад",(d,w) -> showLibraryReview(review,"",-1));
        } else {
            var group = groups.optJSONObject(groupIndex);
            builder.setTitle(group.optString("scope"));
            var members = group.optJSONArray("members");
            var targets = new LinkedHashSet<Workspace.Row>();
            var receipts = new org.json.JSONArray();
            for (int i=0; i<members.length(); i++) {
                var member = members.optJSONObject(i);
                var row = review.rows().get(member.optInt("i"));
                targets.add(row);
                var reasons = member.optJSONArray("reasons");
                var keys = member.optJSONArray("keys");
                var text = new StringBuilder();
                for (int n=0; n<keys.length(); n++) {
                    if (n>0) text.append('\n');
                    text.append(reasons.optString(n));
                    receipts.put(keys.optString(n));
                }
                choices.add(new AlbumOption(member.optString("title"),text.toString(),member.optString("file")));
                actions.add(() -> confirmDiscard(() -> {
                    if (!state.rows.contains(row)) { state.setMessage("Повторите проверку библиотеки."); return; }
                    tab = "cover".equals(group.optString("kind")) ? 1 : 0;
                    state.open(row);
                }));
            }
            builder.setNegativeButton("Назад",(d,w) -> showLibraryReview(review,kind,-1))
                    .setNeutralButton("Выделить",(d,w) -> confirmDiscard(() -> {
                        state.selectedRows.clear();
                        state.selectedRows.addAll(targets);
                        state.selectedRows.retainAll(state.rows);
                        state.showDetail = false;
                        render();
                    }))
                    .setPositiveButton(saved ? "Вернуть" : "Оставить",(d,w) ->
                        confirm(saved ? "Вернуть замечания?" : "Оставить как есть?",
                                "Треков в группе · " + targets.size() + "\nФайлы не изменятся. Решение можно отменить.",
                                "Подтвердить",() -> state.reviewLibrary(saved,receipts)));
        }
        builder.setAdapter(new AlbumAdapter(choices),(dialog,index) -> actions.get(index).run()).show();
    }

    private void chooseAlbum() {
        var groups = state.albumGroups();
        if (groups.isEmpty()) {
            state.setMessage("Разных названий одного альбома не найдено.");
            return;
        }
        var albums = new ArrayList<>(groups.keySet());
        var choices = new ArrayList<AlbumOption>();
        for (var album : albums) {
            choices.add(new AlbumOption(album.name(), album.artist() + (album.scope().isEmpty() ? "" : " · " + album.scope()), "В библиотеке · " + groups.get(album).size()));
        }
        new AlertDialog.Builder(this).setTitle("Названия альбомов")
                .setAdapter(new AlbumAdapter(choices), (dialog, index) -> {
                    var album = albums.get(index);
                    chooseAlbumName(album, groups.get(album));
                }).setNegativeButton("Закрыть", null).show();
    }

    private record AlbumOption(String title, String subtitle, String count) {}

    private final class AlbumAdapter extends BaseAdapter {
        private final List<AlbumOption> choices;

        AlbumAdapter(List<AlbumOption> choices) { this.choices = choices; }
        public int getCount() { return choices.size(); }
        public AlbumOption getItem(int position) { return choices.get(position); }
        public long getItemId(int position) { return position; }

        public View getView(int position, View recycled, ViewGroup parent) {
            LinearLayout container;
            if (recycled instanceof LinearLayout existing) {
                container = existing;
            } else {
                container = column();
                var card = column();
                card.setPadding(dp(14), dp(12), dp(14), dp(12));
                card.setBackground(shape(R.color.background, R.color.separator, 12));
                add(card, label("", 16, R.color.text, true), 0, 4, 0);
                add(card, label("", 14, R.color.muted, false), 0, 0, 0);
                add(card, label("", 13, R.color.accent, true), 4, 0, 0);
                add(container, card, 4, 4, 16);
            }
            var choice = getItem(position);
            var card = (LinearLayout) container.getChildAt(0);
            ((TextView) card.getChildAt(0)).setText(choice.title());
            var caption = (TextView) card.getChildAt(1);
            caption.setText(choice.subtitle());
            caption.setVisibility(choice.subtitle().isEmpty() ? View.GONE : View.VISIBLE);
            ((TextView) card.getChildAt(2)).setText(choice.count());
            return container;
        }
    }

    private void chooseAlbumName(Workspace.Album album, List<Workspace.Row> group) {
        var counts = new java.util.LinkedHashMap<String, Integer>();
        for (var row : group) counts.merge(row.tags.fields().optString("album"), 1, Integer::sum);
        counts.putIfAbsent(album.name(), 0);
        counts.putIfAbsent(album.name() + " EP", 0);
        counts.putIfAbsent(album.name() + " - EP", 0);
        counts.putIfAbsent(album.name() + " - Single", 0);
        var choices = new ArrayList<AlbumOption>();
        counts.forEach((name, count) -> choices.add(new AlbumOption(name, name.endsWith(" EP") && !name.endsWith(" - EP") ? "EP входит в название" : "",
                count == 0 ? "Новый вариант" : "Уже так названо · " + count + " из " + group.size())));
        new AlertDialog.Builder(this).setTitle("Название для всего альбома")
                .setAdapter(new AlbumAdapter(choices), (dialog, index) -> {
                    String name = choices.get(index).title();
                    int count = group.size() - counts.get(name);
                    confirm("Изменить название альбома?", album.artist() + " — " + name
                                    + "\nТреков к записи · " + count + "\nДата изменения файлов сохранится.",
                            "Применить", () -> confirmDiscard(() -> state.renameAlbum(group, name)));
                }).setNegativeButton("Назад", (dialog, which) -> chooseAlbum()).show();
    }

    private void openMenu() {
        if (!state.selectedRows.isEmpty()) {
            openSelectionMenu();
            return;
        }
        boolean track = state.detail != null && (state.showDetail || split);
        var sheet = new AlertDialog.Builder(this).create();
        var scroll = new ScrollView(this);
        var panel = column();
        panel.setPadding(dp(16), dp(12), dp(16), dp(12));
        scroll.addView(panel);
        class Items {
            void group(String title) {
                var heading = label(title, 15, R.color.accent, true);
                if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
                add(panel, heading, 10, 8, 4);
            }
            void item(String text, Runnable task) {
                var row = button(text, false, () -> { sheet.dismiss(); task.run(); });
                row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                row.setPaddingRelative(dp(14),dp(6),dp(14),dp(6));
                add(panel, row, 0, 5, 0);
            }
        }
        var items = new Items();
        if (track) {
            items.group("Трек");
            Workspace.Detail selected = state.detail;
            if (selected != null && selected.backup()) {
                items.item("Удалить резервную копию трека", () -> confirm("Удалить резервную копию?",
                        "Вернуть прежние теги и обложку из этой копии больше не получится. Музыкальный файл останется на месте.",
                        "Удалить копию", () -> state.deleteTrackBackup(selected)));
            }
            items.item("Перечитать теги из файла", () -> confirmDiscard(state::refreshTrack));
        }
        if (!track || split) {
            items.group("Библиотека");
            if (!state.rows.isEmpty()) items.item("Проверить библиотеку", () -> state.reviewLibrary(false, new org.json.JSONArray()));
            if (state.rows.size() > 1) items.item("Сверить названия альбомов", this::chooseAlbum);
            if (state.queueSize() > 0 && state.filter != 4) items.item("Вшить обложки из очереди · " + state.queueSize(), () -> confirmBatch(null));
            if (state.folder != null || !state.pickedFiles.isEmpty())
                items.item("Пересканировать файлы", () -> confirmDiscard(state::load));
            if (!state.rows.isEmpty()) {
                items.group("Открыть музыку");
                items.item("Выбрать папку", () -> chooseAudio(FOLDER));
                items.item("Выбрать отдельные файлы", () -> chooseAudio(FILES));
            }
        }
        items.group("Настройки");
        items.item("Резервные копии", state::showBackups);
        if (Build.VERSION.SDK_INT >= 30 && storageAccess.getVisibility() != View.VISIBLE)
            items.item("Доступ к файлам" + (DocumentTimes.hasFullAccess() ? " · включён" : ""), () -> openStorageSettings(null));
        items.item("Тема оформления", this::showThemeOptions);
        sheet.setView(scroll);
        sheet.setButton(AlertDialog.BUTTON_NEGATIVE, "Закрыть", (d,w) -> d.dismiss());
        sheet.show();
        var window = sheet.getWindow();
        if (window != null) {
            window.setGravity(Gravity.BOTTOM);
            int width = Math.min(dp(520), getResources().getDisplayMetrics().widthPixels);
            window.setLayout(width, WRAP);
        }
    }

    private void openSelectionMenu() {
        var popup = new PopupMenu(this, menu);
        var entries = popup.getMenu();
        List<Workspace.Row> chosen = new ArrayList<>(state.selectedRows);
        entries.add(0, 1, 0, "Распознать по звуку");
        entries.add(0, 2, 1, "Перечитать теги");
        if (chosen.size() >= 2) entries.add(0, 6, 1, "Сравнить звучание");
        int queued = 0;
        for (Workspace.Row row : chosen) if (state.cover(row) != null) queued++;
        if (queued > 0) entries.add(0, 3, 2, "Вшить обложки · " + queued);
        entries.add(0, 4, 3, "Выделить все в списке");
        entries.add(0, 5, 4, "Снять выделение");
        popup.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1 -> confirm("Распознать треки?", "Выбрано " + chosen.size()
                        + ". Для каждого трека будут проверены аудиоотпечатки. Результаты можно просмотреть перед записью.",
                        "Распознать", () -> state.recognizeAudio(chosen));
                case 2 -> state.rereadSelected(chosen);
                case 3 -> confirm("Вшить выбранные обложки?", "Будут записаны обложки из очереди для выделенных треков.",
                        "Вшить", () -> state.applyQueueFor(new LinkedHashSet<>(chosen)));
                case 4 -> {
                    state.selectedRows.addAll(adapter.rows);
                    render();
                }
                case 5 -> {
                    state.selectedRows.clear();
                    render();
                }
                case 6 -> state.compareAudio(chosen);
                default -> { return false; }
            }
            return true;
        });
        popup.show();
    }

    private void showThemeOptions() {
        SharedPreferences preferences = appearance(this);
        int selected = Math.max(0, Math.min(THEMES.length - 1, preferences.getInt(NIGHT_MODE, 0)));
        new AlertDialog.Builder(this).setTitle("Тема оформления")
                .setSingleChoiceItems(THEMES, selected, (dialog, choice) -> {
                    dialog.dismiss();
                    if (choice == selected) return;
                    preferences.edit().putInt(NIGHT_MODE, choice).apply();
                    recreate();
                }).setNegativeButton("Закрыть", null).show();
    }

    private void showStorageAccess(Workspace.StorageRequest request) {
        if (Build.VERSION.SDK_INT < 30) return;
        confirm("Доступ для сохранения дат",
                "В системных настройках включите «Доступ ко всем файлам». TagCleaner использует его для сохранения исходного времени изменения выбранных вами треков.",
                "Открыть настройки", () -> openStorageSettings(request));
    }

    private void openStorageSettings(Workspace.StorageRequest request) {
        if (Build.VERSION.SDK_INT < 30) return;
        hideKeyboard();
        state.storageSettings = request;
        Intent settings = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.fromParts("package", getPackageName(), null));
        try {
            startActivityForResult(settings, STORAGE_ACCESS);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            try {
                startActivityForResult(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION), STORAGE_ACCESS);
            } catch (ActivityNotFoundException | SecurityException missingSettings) {
                state.storageSettings = null;
                state.setMessage("Не удалось открыть системные настройки доступа к файлам.");
            }
        }
    }

    private void confirmBatch(Workspace.Row row) {
        String message = row == null ? "Вшить выбранные обложки в треки текущей библиотеки?"
                : "Вшить выбранную обложку в трек «" + row.track.name() + "»?";
        confirm("Вшить обложки?", message, "Вшить", () -> state.applyQueue(row));
    }

    private void confirmDiscard(Runnable action) {
        if (!hasTagChanges() || state.detail.readFailure() != null) action.run();
        else confirm("Закрыть черновик?", "Несохранённые правки тегов будут сброшены.", "Продолжить", action);
    }

    private void confirm(String title, String message, String positive, Runnable action) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(message).setNegativeButton("Отмена", null)
                .setPositiveButton(positive, (dialog, button) -> action.run()).show();
    }

    private void showBackupDialog() {
        Documents.BackupStats stats = state.backupInfo;
        state.backupInfo = null;
        String size = Formatter.formatFileSize(this, stats.bytes());
        var dialog = new AlertDialog.Builder(this).setTitle("Резервные копии")
                .setMessage("Оригиналов: " + stats.count() + " · " + size)
                .setNegativeButton("Закрыть", null);
        if (stats.count() != 0) dialog.setPositiveButton("Удалить все", (view, which) -> confirm(
                "Удалить резервные копии?", "Восстановить прежние теги и обложки из этих копий больше не получится.",
                "Удалить", state::deleteBackups));
        dialog.show();
    }

    private void chooseAudio(int request) {
        if (state.busy) return;
        confirmDiscard(() -> {
            Intent intent;
            if (request == FOLDER) {
                intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            } else {
                intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
                        .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "video/mp4", "application/ogg", "application/octet-stream"})
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            launchPicker(intent, request);
        });
    }

    private void chooseImageSource() {
        new AlertDialog.Builder(this).setTitle("Выбрать изображение")
                .setItems(new String[]{"Из галереи", "Из файлов"}, (dialog, source) -> pickImage(source == 0))
                .setNegativeButton("Отмена", null).show();
    }

    private void pickImage(boolean gallery) {
        if (state.detail == null || state.busy) return;
        state.imageTarget = state.detail.row().track.uri();
        hideKeyboard();
        if (gallery) {
            if (Build.VERSION.SDK_INT >= 33 || (Build.VERSION.SDK_INT >= 30
                    && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2)) {
                try {
                    startActivityForResult(new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*"), ARTWORK);
                    return;
                } catch (ActivityNotFoundException unavailable) {
                    // This device can still provide an image through the standard content picker.
                }
            }
            try {
                startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
                        .addCategory(Intent.CATEGORY_OPENABLE), ARTWORK);
                return;
            } catch (ActivityNotFoundException unavailable) {
                // Fall through to the document picker.
            }
        }
        launchPicker(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), ARTWORK);
    }

    private void export(boolean coverOnly) {
        if (state.detail == null) return;
        player.release();
        if (coverOnly && (state.queued == null || !state.queued.artwork().signature().equals(state.detail.tags().signature()))) {
            state.setMessage("Выберите обложку заново перед сохранением копии.");
            return;
        }
        state.exportCover = coverOnly;
        String name = state.detail.row().track.name();
        int dot = name.lastIndexOf('.');
        String filename = dot < 0 ? name + " (копия)" : name.substring(0, dot) + " (копия)" + name.substring(dot);
        String mime = dot < 0 ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                name.substring(dot + 1).toLowerCase(Locale.ROOT));
        launchPicker(new Intent(Intent.ACTION_CREATE_DOCUMENT).setType(mime == null ? "application/octet-stream" : mime)
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE, filename), EXPORT);
    }

    private void launchPicker(Intent intent, int request) {
        hideKeyboard();
        try {
            startActivityForResult(intent, request);
        } catch (ActivityNotFoundException error) {
            state.setMessage("Системное приложение для выбора файлов недоступно.");
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == STORAGE_ACCESS) {
            Workspace.StorageRequest storage = state.storageSettings;
            state.storageSettings = null;
            if (!DocumentTimes.hasFullAccess()) {
                state.setMessage("Доступ к файлам не выдан.");
            } else if (storage != null && storage.copy() && state.detail != null) {
                export(state.exportCover);
            } else if (storage != null && storage.retry() != null) {
                storage.retry().run();
            } else {
                state.setMessage("Доступ к файлам включён.");
            }
            return;
        }
        if (request == ARTWORK) {
            Uri target = state.imageTarget;
            state.imageTarget = null;
            if (result != RESULT_OK || data == null || data.getData() == null) return;
            if (state.detail == null || !state.detail.row().track.uri().equals(target)) {
                state.setMessage("Откройте нужный трек и выберите изображение заново.");
            } else {
                state.chooseCover(data.getData(), null);
            }
            return;
        }
        if (result != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (request == EXPORT && state.detail == null) {
            state.setMessage("Откройте трек повторно и продолжите операцию.");
            return;
        }
        if (request == EXPORT && uri != null) {
            state.save(uri, state.exportCover);
        } else if (request == FOLDER && uri != null) {
            persist(uri, data.getFlags());
            state.setSource(uri, new ArrayList<>());
        } else if (request == FILES) {
            var selected = new ArrayList<Uri>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                    Uri item = data.getClipData().getItemAt(i).getUri();
                    if (item != null) selected.add(item);
                }
            } else if (uri != null) selected.add(uri);
            for (Uri item : selected) persist(item, data.getFlags());
            if (!selected.isEmpty()) state.setSource(null, selected);
        }
    }

    private void persist(Uri uri, int flags) {
        try {
            getContentResolver().takePersistableUriPermission(uri, flags & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        } catch (SecurityException ignored) {
            // Keep using the session grant if the provider doesn't offer persistence.
        }
    }

    private void showLibrary() {
        hideKeyboard();
        state.showDetail = false;
        render();
    }

    private void navigateBack() {
        if (Build.VERSION.SDK_INT >= 30 && root.getRootWindowInsets() != null
                && root.getRootWindowInsets().isVisible(WindowInsets.Type.ime())) {
            hideKeyboard();
        } else if (fromPlayer) {
            returnToPlayer();
        } else if (!state.selectedRows.isEmpty()) {
            if (!state.busy && draggedTrack == null) {
                state.selectedRows.clear();
                render();
            }
        } else if (state.orderPreview == null) {
            if (!split && state.showDetail) showLibrary();
            else if (!state.search.isEmpty()) {
                queryField.setText("");
                hideKeyboard();
            } else showLibrary();
        } else if (!state.busy && draggedTrack == null) {
            if (state.orderChanged()) {
                confirm("Отменить перестановку?", "Черновик порядка будет сброшен.", "Сбросить", state::closeOrder);
            } else {
                state.closeOrder();
            }
        }
    }

    @Override
    @SuppressLint("GestureBackNavigation") // API 33+ uses OnBackInvokedDispatcher above.
    public void onBackPressed() {
        if (Build.VERSION.SDK_INT < 33 && (state.orderPreview != null || !state.selectedRows.isEmpty()
                || (!split && state.showDetail) || !state.search.isEmpty())) navigateBack();
        else super.onBackPressed();
    }

    private void rememberListPosition() {
        if (library != null && library.isShown() && trackList.getChildCount() > 0) {
            state.listIndex = trackList.getFirstVisiblePosition();
            state.listOffset = trackList.getChildAt(0).getTop() - trackList.getPaddingTop();
        }
    }

    private void hideKeyboard() {
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(), 0);
    }

    private LinearLayout column() {
        var layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout line() {
        var layout = new LinearLayout(this);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private void add(LinearLayout parent, View child, int top, int bottom, int sides) {
        var params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.setMargins(dp(sides), dp(top), dp(sides), dp(bottom));
        parent.addView(child, params);
    }

    private View divider() {
        var view = new View(this);
        view.setBackgroundColor(color(R.color.separator));
        return view;
    }

    private TextView label(String text, int size, int color, boolean prominent) {
        var view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color(color));
        if (prominent) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private Button button(String text, boolean primary, Runnable onClick) {
        var view = new Button(this);
        view.setAllCaps(false);
        view.setText(text);
        view.setTextSize(14);
        view.setMinWidth(0);
        view.setMinHeight(dp(48));
        view.setMinimumHeight(dp(48));
        view.setPadding(dp(10), dp(4), dp(10), dp(4));
        int[][] states = {{-android.R.attr.state_enabled}, {}};
        view.setTextColor(new ColorStateList(states,
                new int[]{color(R.color.disabled), color(primary ? R.color.accent_text : R.color.text)}));
        var background = new StateListDrawable();
        background.addState(new int[]{-android.R.attr.state_enabled}, shape(R.color.background, R.color.separator, 11));
        background.addState(new int[0], shape(primary ? R.color.accent : R.color.surface, primary ? 0 : R.color.outline, 11));
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(color(R.color.ripple)), background, null));
        view.setStateListAnimator(null);
        view.setOnClickListener(clicked -> onClick.run());
        return view;
    }

    private GradientDrawable shape(int fill, int outline, int radius) {
        var background = new GradientDrawable();
        background.setColor(color(fill));
        background.setCornerRadius(dp(radius));
        if (outline != 0) background.setStroke(dp(1), color(outline));
        return background;
    }

    private StateListDrawable inputBackground() {
        var background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_focused}, shape(R.color.surface, R.color.accent, 10));
        background.addState(new int[0], shape(R.color.surface, R.color.outline, 10));
        return background;
    }

    private static void watch(EditText view, Consumer<String> callback) {
        view.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { callback.accept(s.toString()); }
            @Override public void afterTextChanged(Editable s) {}
        });
    }

    private int color(int resource) { return getColor(resource); }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private final class CappedColumn extends LinearLayout {
        CappedColumn() {
            super(MainActivity.this);
            setOrientation(VERTICAL);
        }

        @Override
        protected void onMeasure(int width, int height) {
            int cap = dp(720);
            if (MeasureSpec.getMode(width) != MeasureSpec.UNSPECIFIED && MeasureSpec.getSize(width) > cap) {
                width = MeasureSpec.makeMeasureSpec(cap, MeasureSpec.EXACTLY);
            }
            super.onMeasure(width, height);
        }
    }

    private final class TrackAdapter extends BaseAdapter {
        List<Workspace.Row> rows = new ArrayList<>();

        @Override public int getCount() { return rows.size(); }
        @Override public Workspace.Row getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View recycled, ViewGroup parent) {
            TrackTile tile = recycled instanceof TrackTile old ? old : new TrackTile();
            tile.bind(getItem(position), position);
            return tile;
        }
    }

    private final class TrackTile extends LinearLayout {
        private final TextView title, subtitle, coverStatus, dragHandle;
        private Workspace.Row boundRow;

        TrackTile() {
            super(MainActivity.this);
            setOrientation(VERTICAL);
            setPadding(dp(12), dp(10), dp(12), dp(10));
            setMinimumHeight(dp(64));
            title = label("", 16, R.color.text, true);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout titleLine = line();
            titleLine.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1));
            dragHandle = label("≡", 23, R.color.accent, true);
            dragHandle.setGravity(Gravity.END);
            dragHandle.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            titleLine.addView(dragHandle, new LinearLayout.LayoutParams(dp(32), WRAP));
            subtitle = label("", 13, R.color.muted, false);
            subtitle.setMaxLines(1);
            subtitle.setEllipsize(TextUtils.TruncateAt.END);
            coverStatus = label("", 12, R.color.accent, false);
            addView(titleLine, new LinearLayout.LayoutParams(MATCH, WRAP));
            addView(subtitle, new LinearLayout.LayoutParams(MATCH, WRAP));
            addView(coverStatus, new LinearLayout.LayoutParams(MATCH, WRAP));
            setAccessibilityDelegate(new AccessibilityDelegate() {
                private final int up = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.getId();
                private final int down = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.getId();

                @Override public void onInitializeAccessibilityNodeInfo(View view, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(view, info);
                    if (state.orderPreview == null || state.busy) return;
                    int position = state.orderPreview.indexOf(boundRow);
                    if (position > 0) info.addAction(new AccessibilityNodeInfo.AccessibilityAction(up, "Переместить выше"));
                    if (position >= 0 && position + 1 < state.orderPreview.size()) {
                        info.addAction(new AccessibilityNodeInfo.AccessibilityAction(down, "Переместить ниже"));
                    }
                }

                @Override public boolean performAccessibilityAction(View view, int action, Bundle args) {
                    if (state.orderPreview != null && !state.busy && (action == up || action == down)) {
                        int position = state.orderPreview.indexOf(boundRow);
                        state.moveTrack(boundRow, position + (action == up ? -1 : 1));
                        return true;
                    }
                    return super.performAccessibilityAction(view, action, args);
                }
            });
        }

        void bind(Workspace.Row row, int position) {
            boundRow = row;
            boolean editing = state.orderPreview != null;
            boolean selecting = !state.selectedRows.isEmpty(), selected = state.selectedRows.contains(row);
            String titleText = row.tags == null ? "" : row.tags.fields().optString("title");
            String artist = row.tags == null ? "" : row.tags.fields().optString("artist");
            String extension = row.track.name().substring(row.track.name().lastIndexOf('.') + 1).toUpperCase(Locale.ROOT);
            String name = titleText.isEmpty() ? row.track.name() : titleText;
            title.setText(editing ? (position + 1) + ". " + name : name);
            subtitle.setText(artist.isEmpty() ? extension : artist + " · " + extension);
            coverStatus.setText(row.error != null ? "Ошибка" : state.cover(row) != null ? "В очереди"
                    : row.tags == null ? "Ожидает проверки" : row.tags.hasCover() ? "С обложкой"
                    : row.noCandidate ? "Обложка не найдена" : "Без обложки");
            coverStatus.setTextColor(color(row.error != null ? R.color.error
                    : state.cover(row) != null ? R.color.accent : R.color.muted));
            dragHandle.setText(selecting ? (selected ? "✓" : "○") : "≡");
            dragHandle.setContentDescription(selecting ? (selected ? "Выбран" : "Не выбран") : "Перетащить");
            dragHandle.setVisibility(editing || selecting ? View.VISIBLE : View.GONE);
            coverStatus.setVisibility(editing ? View.GONE : View.VISIBLE);
            setSelected(selected);
            setBackgroundColor(draggedTrack == row || selected
                    || (!editing && !selecting && state.detail != null && state.detail.row() == row)
                    ? color(R.color.highlight) : color(R.color.background));
        }
    }
}
