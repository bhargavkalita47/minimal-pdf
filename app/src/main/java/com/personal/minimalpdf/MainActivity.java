package com.personal.minimalpdf;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONException;
import java.util.HashSet;
import java.util.Set;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.cos.COSName;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int OPEN_FILE = 101;
    private static final int SAVE_FILE = 102;
    private UiPalette colors;
    private final ArrayList<View> documentButtons = new ArrayList<>();

    private static final class DocumentSession {
        final Uri uri;
        final String name;
        final ArrayList<Integer> order = new ArrayList<>();
        int page;
        float progress;
        final Set<Integer> bookmarks = new HashSet<>(); // Original page indexes
        final ArrayList<Chapter> chapters = new ArrayList<>();
        boolean chaptersLoaded;
        boolean chaptersLoading;
        // In-memory only; never included in saved library or instance state.
        String password;
        DocumentSession(Uri uri, String name) { this.uri = uri; this.name = name; }
    }
    private static final class Chapter {
        final String title;
        final int originalPage;
        Chapter(String title, int originalPage) {
            this.title = title;
            this.originalPage = originalPage;
        }
    }

    private static final String LIBRARY_PREF = "minimal_pdf_library_v2";
    private final ArrayList<DocumentSession> documents = new ArrayList<>();
    private final ArrayList<DocumentSession> recentDocuments = new ArrayList<>();
    private boolean restoringLibrary;
    private volatile int searchGeneration;
    private final ExecutorService indexWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService chapterWorker = Executors.newSingleThreadExecutor();
    private FrameLayout searchOverlay;
    private EditText searchInput;
    private TextView searchStatus;
    private Button searchPrevious, searchNext;
    private int searchMatchIndex = -1;
    private Runnable searchDebounce;
    private DocumentIndex.SearchResult activeSearch;
    private boolean hapticsEnabled = true;
    private final Runnable saveLibraryRunnable = () -> persistLibrary();
    private int activeDocument = -1;
    private Uri sourceUri;
    private ParcelFileDescriptor sourceFd;
    private PdfRenderer renderer;
    // The order contains ORIGINAL zero-based page numbers, not rendered bitmaps.
    private final ArrayList<Integer> pageOrder = new ArrayList<>();
    private int pageIndex = 0;
    private String documentName = "document.pdf";
    private PdfPageList pdfPages;
    private FrameLayout host;
    private View headerView, footerView, topDivider, bottomDivider;
    private boolean chromeVisible = true;
    private FrameLayout focusOverlay;
    private FocusPageView focusPage;
    private TextView focusPageTitle;
    private int focusedPosition = -1;
    private boolean focusedBitmapReady;
    private Bitmap pendingFocusSwap;
    private Button focusZoomButton;
    private View focusToolbar;
    private TextView focusLoading;
    private int focusGeneration = 0;
    private static final int[] ZOOM_LEVELS = {100, 125, 150, 200, 300, 400};
    private View emptyView;
    private TextView fileLabel;
    private TextView pageLabel;
    private ReaderIcon saveButton;
    private ReaderIcon bookmarkButton;
    private TextView bookmarkCaption;
    private ReaderIcon shareButton;
    private ReaderIcon openButton;
    private PageScrubber pageScrubber;
    private TextView documentSelector;
    private TextView pageSelector;
    private FrameLayout wheelOverlay;
    private PickerWheel pickerWheel;
    private FrameLayout dragPreviewOverlay;
    private PickerWheel dragPreviewWheel;
    private Runnable dragPreviewHide;
    private final android.os.Handler uiHandler =
        new android.os.Handler(android.os.Looper.getMainLooper());
    private final ExecutorService documentWorker = Executors.newSingleThreadExecutor();
    private Runnable pendingDocumentSwitch;
    private int requestedDocument = -1;
    private volatile int documentSwitchGeneration;
    private AlertDialog passwordDialog;
    private boolean pageJumpQueued;
    private int pendingPageJump;
    private boolean editMenuOpen;
    private FrameLayout editOverlay;
    private int barBackground, barForeground, barMuted;
    private boolean busy = false;

    private ArrayList<Integer> pendingSavePages;
    private final ExecutorService background = Executors.newSingleThreadExecutor();

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        colors = UiPalette.from(this);
        barBackground = colors.dark ? Color.rgb(14, 15, 18) : Color.rgb(28, 29, 33);
        barForeground = Color.rgb(245, 247, 250);
        barMuted = Color.rgb(169, 174, 183);
        styleSystemBars();
        PDFBoxResourceLoader.init(getApplicationContext());
        hapticsEnabled = getSharedPreferences(LIBRARY_PREF, MODE_PRIVATE)
            .getBoolean("haptics", true);
        buildInterface();
        if (state != null) {
            ArrayList<Bundle> stored = state.getParcelableArrayList("open_documents");
            if (stored != null) {
                for (Bundle entry : stored) {
                    if (entry == null || entry.getString("uri") == null) continue;
                    DocumentSession session = new DocumentSession(
                        Uri.parse(entry.getString("uri")),
                        entry.getString("name", "document.pdf"));
                    ArrayList<Integer> order = entry.getIntegerArrayList("order");
                    if (order != null) session.order.addAll(order);
                    session.page = entry.getInt("page", 0);
                    session.progress = entry.getFloat("progress", session.page);
                    ArrayList<Integer> marks = entry.getIntegerArrayList("bookmarks");
                    if (marks != null) session.bookmarks.addAll(marks);
                    documents.add(session);
                }
                if (!documents.isEmpty()) {
                    switchDocument(Math.max(0, Math.min(documents.size() - 1,
                        state.getInt("active_document", 0))));
                }
            }
            chromeVisible = state.getBoolean("chrome_visible", true);
            applyChrome();
        }
        if (state == null) restoreSavedLibrary();
        else restoreRecentOnly();
        Uri incoming = getIntent() == null ? null : getIntent().getData();
        if (incoming != null) addDocuments(java.util.Collections.singletonList(incoming));
        if (state != null) {
            chromeVisible = state.getBoolean("chrome_visible", true);
            applyChrome();
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getData() != null && !busy)
            addDocuments(java.util.Collections.singletonList(intent.getData()));
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + .5f);
    }

    private void styleSystemBars() {
        getWindow().setStatusBarColor(barBackground);
        getWindow().setNavigationBarColor(barBackground);
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            getWindow().setNavigationBarContrastEnforced(false);
        }
        getWindow().getDecorView().setSystemUiVisibility(0);
    }

    private TextView text(String value, int size, int color, boolean medium) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setGravity(Gravity.CENTER_VERTICAL);
        if (medium) view.setTypeface(android.graphics.Typeface.create(
            "sans-serif-medium", android.graphics.Typeface.NORMAL));
        return view;
    }

    private Button button(String title, View.OnClickListener onClick) {
        Button item = new Button(this);
        item.setText(title);
        item.setTextSize(13);
        item.setAllCaps(false);
        item.setTypeface(android.graphics.Typeface.create(
            "sans-serif-medium", android.graphics.Typeface.NORMAL));
        item.setTextColor(colors.foreground);
        item.setPadding(dp(13), 0, dp(13), 0);
        item.setMinWidth(0);
        item.setMinimumWidth(0);
        item.setMinHeight(0);
        item.setMinimumHeight(0);
        item.setElevation(0);
        item.setStateListAnimator(null);
        item.setBackground(colors.rounded(this, colors.surface, Color.TRANSPARENT, 11));
        item.setOnClickListener(onClick);
        return item;
    }

    private void primary(Button item) {
        item.setTextColor(colors.onAccent);
        item.setBackground(colors.rounded(this, colors.accent, Color.TRANSPARENT, 11));
    }

    private void quiet(Button item) {
        item.setBackground(colors.rounded(this, colors.surface, Color.TRANSPARENT, 11));
    }

    private Button documentButton(String title, View.OnClickListener onClick) {
        Button item = button(title, onClick);
        documentButtons.add(item);
        return item;
    }

    private void addButton(LinearLayout row, Button item) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, dp(40));
        params.rightMargin = dp(7);
        row.addView(item, params);
    }

    private ReaderIcon iconButton(String icon, String label, View.OnClickListener action) {
        return new ReaderIcon(this, icon, barForeground, label, action);
    }

    private void buildInterface() {
        host = new FrameLayout(this);
        host.setBackgroundColor(colors.canvas);
        setContentView(host);

        FrameLayout content = new FrameLayout(this);
        content.setBackgroundColor(colors.canvas);
        host.addView(content, new FrameLayout.LayoutParams(-1, -1));

        pdfPages = new PdfPageList(this, new PdfPageList.PageListener() {
            @Override public void onVisiblePageChanged(int position) {
                if (renderer != null && pageIndex != position) {
                    pageIndex = position;
                    refreshUI();
                    showPageBadge();
                }
            }
            @Override public void onSingleTap() { toggleChrome(); }
            @Override public void onDoubleTap(int position) { showFocus(position); }
            @Override public void onZoomChanged(float zoom) { /* Focus-only zoom. */ }
            @Override public void onHorizontalSwipe(int fromPosition, int direction) {
                swipeNormalPage(fromPosition, direction);
            }
            @Override public void onScrollProgress(float fractionalPage) {
                if (pageScrubber != null && renderer != null)
                    pageScrubber.setScrollPosition(fractionalPage);
                if (activeDocument >= 0 && activeDocument < documents.size() && renderer != null) {
                    documents.get(activeDocument).progress = fractionalPage;
                    scheduleLibrarySave();
                }
            }
        });
        pdfPages.setBackgroundColor(colors.canvas);
        content.addView(pdfPages, new FrameLayout.LayoutParams(-1, -1));

        // A quiet empty state, consistent with the reader's dark toolbar.
        LinearLayout empty = new LinearLayout(this);
        empty.setOrientation(LinearLayout.VERTICAL);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(24), dp(24), dp(24), dp(24));
        empty.setBackgroundColor(colors.canvas);
        TextView emblem = text("PDF", 17, colors.accent, true);
        emblem.setGravity(Gravity.CENTER);
        emblem.setBackground(colors.rounded(this, colors.subtle, Color.TRANSPARENT, 18));
        LinearLayout.LayoutParams emblemParams = new LinearLayout.LayoutParams(dp(76), dp(76));
        emblemParams.bottomMargin = dp(18);
        empty.addView(emblem, emblemParams);
        TextView title = text("Your documents, simplified", 19, colors.foreground, true);
        title.setGravity(Gravity.CENTER);
        empty.addView(title, new LinearLayout.LayoutParams(-1, dp(35)));
        TextView description = text("Open a PDF to read, organize, extract and share.",
            13, colors.mutedText, false);
        description.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams descParams = new LinearLayout.LayoutParams(-1, dp(48));
        descParams.bottomMargin = dp(16);
        empty.addView(description, descParams);
        Button openEmpty = button("Open a PDF", view -> chooseDocument());
        primary(openEmpty);
        empty.addView(openEmpty, new LinearLayout.LayoutParams(-2, dp(47)));
        emptyView = empty;
        content.addView(empty, new FrameLayout.LayoutParams(-1, -1));

        pageScrubber = new PageScrubber(this, position -> {
            if (renderer == null || busy || position < 0 || position >= pageOrder.size()) return;
            if (pageIndex == position) return;
            pageIndex = position;
            pdfPages.scrollToPage(position);
            refreshUI();
        });
        pageScrubber.setPage(0, 0);
        FrameLayout.LayoutParams scrubParams = new FrameLayout.LayoutParams(
            dp(49), -1, Gravity.END);
        scrubParams.topMargin = dp(67);
        scrubParams.bottomMargin = dp(111);
        host.addView(pageScrubber, scrubParams);

        // Fixed overlays: hiding controls never resizes the document viewport.
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(4), 0, dp(4), 0);
        header.setBackgroundColor(barBackground);
        headerView = header;
        host.addView(header, new FrameLayout.LayoutParams(-1, dp(59), Gravity.TOP));

        ReaderIcon back = iconButton(ReaderIcon.BACK, "Back", view -> {
            if (renderer != null) {
                closeAllDocuments();
            } else finish();
        });
        header.addView(back, new LinearLayout.LayoutParams(dp(47), dp(49)));

        View hairline = new View(this);
        hairline.setBackgroundColor(Color.rgb(74, 77, 85));
        LinearLayout.LayoutParams hairlineParams = new LinearLayout.LayoutParams(dp(1), dp(26));
        hairlineParams.rightMargin = dp(9);
        header.addView(hairline, hairlineParams);

        LinearLayout meta = new LinearLayout(this);
        meta.setOrientation(LinearLayout.VERTICAL);
        meta.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(meta, new LinearLayout.LayoutParams(0, -1, 1));
        fileLabel = text("PDF", 14, barForeground, true);
        fileLabel.setSingleLine(true);
        fileLabel.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        meta.addView(fileLabel, new LinearLayout.LayoutParams(-1, dp(23)));
        pageLabel = text("Open a document", 11, barMuted, false);
        pageLabel.setSingleLine(true);
        pageLabel.setOnClickListener(view -> showLibraryManager());
        meta.addView(pageLabel, new LinearLayout.LayoutParams(-1, dp(19)));

        openButton = iconButton(ReaderIcon.OPEN, "Open PDF", view -> chooseDocument());
        header.addView(openButton, new LinearLayout.LayoutParams(dp(43), dp(48)));
        ReaderIcon more = iconButton(ReaderIcon.MORE, "More actions", this::showReaderMenu);
        header.addView(more, new LinearLayout.LayoutParams(dp(43), dp(48)));

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setBackgroundColor(barBackground);
        footerView = footer;
        host.addView(footer, new FrameLayout.LayoutParams(-1, dp(103), Gravity.BOTTOM));

        LinearLayout paging = new LinearLayout(this);
        paging.setGravity(Gravity.CENTER_VERTICAL);
        paging.setPadding(dp(13), dp(1), dp(12), 0);
        footer.addView(paging, new LinearLayout.LayoutParams(-1, dp(43)));

        // Similar to the stock/timeframe selector in the provided reference.
        // Each compact target opens its own vertical flick-to-select wheel.
        documentSelector = text("Choose PDF ▾", 13, barForeground, true);
        documentSelector.setSingleLine(true);
        documentSelector.setEllipsize(android.text.TextUtils.TruncateAt.END);
        documentSelector.setContentDescription("Choose loaded PDF");
        documentSelector.setOnClickListener(view -> showWheel(false));
        documentSelector.setOnTouchListener(new DirectWheelGesture(false));
        paging.addView(documentSelector, new LinearLayout.LayoutParams(0, dp(42), 1));

        pageSelector = text("— / — ▾", 12, barForeground, true);
        pageSelector.setSingleLine(true);
        pageSelector.setGravity(Gravity.CENTER);
        pageSelector.setContentDescription("Scroll to select a page");
        pageSelector.setOnClickListener(view -> showWheel(true));
        pageSelector.setOnTouchListener(new DirectWheelGesture(true));
        LinearLayout.LayoutParams pageParams = new LinearLayout.LayoutParams(dp(100), dp(42));
        pageParams.leftMargin = dp(4);
        paging.addView(pageSelector, pageParams);

        View rule = new View(this);
        rule.setBackgroundColor(Color.rgb(62, 64, 69));
        LinearLayout.LayoutParams ruleParams = new LinearLayout.LayoutParams(-1, dp(1));
        ruleParams.leftMargin = dp(14);
        ruleParams.rightMargin = dp(14);
        footer.addView(rule, ruleParams);

        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER);
        actions.setPadding(dp(4), dp(1), dp(4), dp(3));
        footer.addView(actions, new LinearLayout.LayoutParams(-1, dp(59)));
        addAction(actions, ReaderIcon.SEARCH, "Find", view -> searchPdf());
        bookmarkButton = addAction(actions, ReaderIcon.BOOKMARK, "Save",
            view -> toggleBookmark());
        bookmarkCaption = (TextView)((LinearLayout)bookmarkButton.getParent()).getChildAt(1);
        addAction(actions, ReaderIcon.PAGES, "Saved", view -> showBookmarks());
        saveButton = addAction(actions, ReaderIcon.MOVE, "Edit", view -> showEditMenu());
        shareButton = addAction(actions, ReaderIcon.SHARE, "Share", view ->
            sharePages(new ArrayList<>(pageOrder)));

        // Reader viewport must start below the header and end above the
        // bottom toolbar. Hidden bars release that space for full-screen reading.
        pdfPages.setReaderChromeVisible(chromeVisible);
        refreshUI();
    }

    private ReaderIcon addAction(LinearLayout actions, String symbol, String label,
                                 View.OnClickListener callback) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);
        cell.setContentDescription(label);
        cell.setOnClickListener(view -> {
            if (ready()) callback.onClick(view);
        });
        actions.addView(cell, new LinearLayout.LayoutParams(0, dp(57), 1));

        ReaderIcon icon = iconButton(symbol, label, view -> {
            if (ready()) callback.onClick(view);
        });
        cell.addView(icon, new LinearLayout.LayoutParams(dp(43), dp(37)));
        TextView caption = text(label, 10, barMuted, false);
        caption.setGravity(Gravity.CENTER);
        cell.addView(caption, new LinearLayout.LayoutParams(-1, dp(17)));
        documentButtons.add(icon);
        return icon;
    }

    private void showEditMenu() {
        if (!ready()) return;
        if (editOverlay != null) return;
        FrameLayout overlay = new FrameLayout(this);
        editOverlay = overlay;
        overlay.setBackgroundColor(Color.argb(110, 0, 0, 0));
        overlay.setOnClickListener(v -> dismissEditMenu());
        overlay.setAlpha(0f);
        host.addView(overlay, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(18), dp(14), dp(18), dp(24));
        sheet.setBackground(colors.rounded(this, barBackground,
            Color.TRANSPARENT, 20));
        FrameLayout.LayoutParams sheetParams = new FrameLayout.LayoutParams(
            -1, -2, Gravity.BOTTOM);
        overlay.addView(sheet, sheetParams);

        TextView heading = text("Edit PDF", 19, barForeground, true);
        heading.setPadding(dp(8), dp(4), 0, dp(14));
        sheet.addView(heading, new LinearLayout.LayoutParams(-1, dp(52)));

        editOption(sheet, "Rearrange pages", "Change the position of a page",
            () -> movePage());
        editOption(sheet, "Extract pages", "Save or share a selected range",
            () -> extractPages());
        editOption(sheet, "Remove page", "Remove the current page from the edited copy",
            () -> removeCurrentPage());
        editOption(sheet, "Reset pages", "Restore the original page order",
            () -> resetPages());
        editOption(sheet, "Save edited copy", "Export your changes as a new PDF",
            () -> chooseSaveDestination(new ArrayList<>(pageOrder), "-edited"));
        overlay.animate().alpha(1f).setDuration(155).start();
    }

    private void editOption(LinearLayout sheet, String name, String description,
                            Runnable action) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setPadding(dp(12), dp(8), dp(12), dp(8));
        TextView title = text(name, 15, barForeground, true);
        item.addView(title, new LinearLayout.LayoutParams(-1, dp(27)));
        TextView sub = text(description, 12, barMuted, false);
        item.addView(sub, new LinearLayout.LayoutParams(-1, dp(23)));
        item.setOnClickListener(v -> {
            dismissEditMenu();
            action.run();
        });
        sheet.addView(item, new LinearLayout.LayoutParams(-1, dp(68)));
    }

    private void dismissEditMenu() {
        FrameLayout overlay = editOverlay;
        editOverlay = null;
        if (overlay == null) return;
        overlay.animate().cancel();
        overlay.animate().alpha(0f).setDuration(130)
            .withEndAction(() -> {
                if (host != null && overlay.getParent() == host)
                    host.removeView(overlay);
            }).start();
    }

    /** A vertical swipe directly on the bottom-left label opens the same wheel
     * and preselects the swiped-to item; tapping still opens the wheel normally. */
    /** Direct selector drag: the wheel follows the finger while the actual
     * page/PDF is updated continuously; the full menu opens on tap only. */
    private void beginDragPreview(boolean pages, int startIndex) {
        dismissDragPreview(false);
        ArrayList<String> names = new ArrayList<>();
        if (pages) {
            for (int i = 0; i < pageOrder.size(); i++) names.add("Page " + (i + 1));
        } else {
            for (DocumentSession session : documents) names.add(shortName(session.name));
        }
        if (names.isEmpty()) return;

        FrameLayout overlay = new FrameLayout(this);
        dragPreviewOverlay = overlay;
        overlay.setAlpha(0f);
        overlay.setClickable(false);
        host.addView(overlay, new FrameLayout.LayoutParams(-1, -1));

        PickerWheel wheel = new PickerWheel(this, names, startIndex, selected -> { });
        dragPreviewWheel = wheel;
        wheel.setEnabled(false);
        int width = Math.min(dp(276), getResources().getDisplayMetrics().widthPixels - dp(28));
        int height = Math.min(dp(284), getResources().getDisplayMetrics().heightPixels - dp(185));
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
            width, Math.max(dp(150), height), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        params.bottomMargin = dp(107);
        overlay.addView(wheel, params);
        overlay.animate().alpha(1f).setDuration(105).start();
    }

    private void dismissDragPreview(boolean animate) {
        if (dragPreviewHide != null) {
            uiHandler.removeCallbacks(dragPreviewHide);
            dragPreviewHide = null;
        }
        FrameLayout overlay = dragPreviewOverlay;
        dragPreviewOverlay = null;
        dragPreviewWheel = null;
        if (overlay == null) return;
        overlay.animate().cancel();
        Runnable finish = () -> {
            if (host != null && overlay.getParent() == host) host.removeView(overlay);
        };
        if (animate) {
            overlay.animate().alpha(0f).setDuration(150)
                .withEndAction(finish).start();
        } else finish.run();
    }

    private void closeDragPreviewSoon(int selection) {
        if (dragPreviewWheel != null) dragPreviewWheel.animateTo(selection);
        if (dragPreviewHide != null) uiHandler.removeCallbacks(dragPreviewHide);
        dragPreviewHide = () -> dismissDragPreview(true);
        uiHandler.postDelayed(dragPreviewHide, 220);
    }

    private void jumpPageLive(int index) {
        if (renderer == null || index < 0 || index >= pageOrder.size()) return;
        pageIndex = index;
        pendingPageJump = index;
        if (pageSelector != null)
            pageSelector.setText((index + 1) + " / " + pageOrder.size() + "  ▾");
        if (pageScrubber != null) pageScrubber.setPage(index, pageOrder.size());
        if (pageJumpQueued) return;
        pageJumpQueued = true;
        pdfPages.postOnAnimation(() -> {
            pageJumpQueued = false;
            if (renderer != null && pendingPageJump >= 0 &&
                pendingPageJump < pageOrder.size()) {
                pdfPages.scrollToPage(pendingPageJump);
                refreshUI();
            }
        });
    }

    private final class DirectWheelGesture implements View.OnTouchListener {
        private final boolean pages;
        private final float threshold = dp(7);
        private final float rowDistance = dp(34);
        private float startY;
        private boolean dragging;
        private int initial;
        private int lastSelection;
        private long lastVibration;

        DirectWheelGesture(boolean pages) { this.pages = pages; }

        private int selectionAt(float rawY) {
            int max = pages ? pageOrder.size() : documents.size();
            if (max == 0) return 0;
            return Math.max(0, Math.min(max - 1,
                Math.round(initial + (startY - rawY) / rowDistance)));
        }

        private float progressAt(float rawY) {
            int max = pages ? pageOrder.size() : documents.size();
            return Math.max(0f, Math.min(Math.max(0, max - 1),
                initial + (startY - rawY) / rowDistance));
        }

        private void updateSelection(int selection) {
            if (selection == lastSelection) return;
            lastSelection = selection;
            long now = android.os.SystemClock.uptimeMillis();
            if (hapticsEnabled && now - lastVibration >= 85L) {
                (pages ? pageSelector : documentSelector).performHapticFeedback(
                    android.view.HapticFeedbackConstants.CLOCK_TICK);
                lastVibration = now;
            }
            if (pages) {
                jumpPageLive(selection);
            } else {
                if (documentSelector != null)
                    documentSelector.setText(shortName(documents.get(selection).name) + "  ▾");
                requestDocumentSwitchLive(selection, false);
            }
        }

        @Override public boolean onTouch(View view, android.view.MotionEvent event) {
            if (!ready() || focusOverlay != null) return false;
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    startY = event.getRawY();
                    initial = pages ? pageIndex : activeDocument;
                    lastSelection = initial;
                    dragging = false;
                    return true;
                case android.view.MotionEvent.ACTION_MOVE:
                    if (!dragging && Math.abs(startY - event.getRawY()) > threshold) {
                        dragging = true;
                        beginDragPreview(pages, initial);
                    }
                    if (dragging) {
                        if (dragPreviewWheel != null)
                            dragPreviewWheel.followDrag(progressAt(event.getRawY()));
                        updateSelection(selectionAt(event.getRawY()));
                    }
                    return true;
                case android.view.MotionEvent.ACTION_UP:
                    if (dragging) {
                        int selected = selectionAt(event.getRawY());
                        updateSelection(selected);
                        closeDragPreviewSoon(selected);
                    } else {
                        view.performClick();
                    }
                    dragging = false;
                    return true;
                case android.view.MotionEvent.ACTION_CANCEL:
                    if (dragging) {
                        if (pages) jumpPageLive(initial);
                        else requestDocumentSwitchLive(initial, true);
                        dismissDragPreview(true);
                    }
                    dragging = false;
                    return true;
            }
            return true;
        }
    }

    private void showReaderMenu(View anchor) {
        android.widget.PopupMenu popup = new android.widget.PopupMenu(this, anchor);
        popup.getMenu().add(0, 1, 0, "Manage open PDFs");
        popup.getMenu().add(0, 2, 1, "Search in PDF");
        popup.getMenu().add(0, 3, 2, "Chapters");
        popup.getMenu().add(0, 4, 3, "Add more PDFs");
        popup.getMenu().add(0, 5, 4,
            hapticsEnabled ? "Selection vibration: On" : "Selection vibration: Off");
        popup.getMenu().add(0, 6, 5, "Close all documents");
        popup.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1: showLibraryManager(); return true;
                case 2: searchPdf(); return true;
                case 3: showChapters(); return true;
                case 4: chooseDocument(); return true;
                case 5:
                    hapticsEnabled = !hapticsEnabled;
                    getSharedPreferences(LIBRARY_PREF, MODE_PRIVATE).edit()
                        .putBoolean("haptics", hapticsEnabled).apply();
                    toast(hapticsEnabled ? "Selection vibration enabled" :
                        "Selection vibration disabled");
                    return true;
                case 6: closeAllDocuments(); return true;
            }
            return false;
        });
        popup.show();
    }

    private void moveOpenDocument(int from, int to) {
        if (from < 0 || from >= documents.size() ||
            to < 0 || to >= documents.size() || from == to) return;
        cancelRequestedDocumentSwitch();
        saveActiveSession();
        DocumentSession active = activeDocument >= 0 ? documents.get(activeDocument) : null;
        DocumentSession item = documents.remove(from);
        documents.add(to, item);
        activeDocument = active == null ? -1 : documents.indexOf(active);
        scheduleLibrarySave();
    }

    private void closeOpenDocument(int index) {
        if (index < 0 || index >= documents.size()) return;
        cancelRequestedDocumentSwitch();
        saveActiveSession();
        boolean closingActive = index == activeDocument;
        if (closingActive) closeDocument();
        addToRecent(documents.get(index));
        documents.remove(index);
        if (closingActive) {
            activeDocument = -1;
            if (!documents.isEmpty()) {
                switchDocument(Math.min(index, documents.size() - 1));
            } else {
                pageOrder.clear();
                sourceUri = null;
                pageIndex = 0;
                documentName = "document.pdf";
                refreshUI();
            }
        } else if (index < activeDocument) {
            activeDocument--;
        }
        scheduleLibrarySave();
    }

    private void showLibraryManager() {
        LinearLayout frame = new LinearLayout(this);
        frame.setOrientation(LinearLayout.VERTICAL);
        frame.setPadding(dp(16), dp(8), dp(16), dp(12));
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list, new android.widget.ScrollView.LayoutParams(-1, -2));
        frame.addView(scroll, new LinearLayout.LayoutParams(-1,
            Math.min(dp(440), getResources().getDisplayMetrics().heightPixels / 2)));
        final AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle("Open PDFs")
            .setView(frame)
            .setPositiveButton("+ Add PDFs", (d, n) -> chooseDocument())
            .setNegativeButton("Done", null)
            .create();
        if (documents.isEmpty()) {
            TextView none = text("No documents open", 14, colors.mutedText, false);
            list.addView(none);
        }
        for (int i = 0; i < documents.size(); i++) {
            final int position = i;
            DocumentSession session = documents.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(4), 0, dp(4));
            list.addView(row, new LinearLayout.LayoutParams(-1, dp(65)));

            TextView name = text((i == activeDocument ? "●  " : "") +
                shortName(session.name) + "\nPage " + (session.page + 1) +
                (session.bookmarks.isEmpty() ? "" :
                    "  · " + session.bookmarks.size() + " bookmarks"),
                13, colors.foreground, i == activeDocument);
            name.setMaxLines(2);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            name.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(name, new LinearLayout.LayoutParams(0, -1, 1));
            name.setOnClickListener(view -> {
                dialog.dismiss();
                switchDocument(position);
            });

            Button up = button("↑", view -> {
                moveOpenDocument(position, position - 1);
                dialog.dismiss();
                showLibraryManager();
            });
            up.setEnabled(position > 0);
            row.addView(up, new LinearLayout.LayoutParams(dp(38), dp(45)));
            Button down = button("↓", view -> {
                moveOpenDocument(position, position + 1);
                dialog.dismiss();
                showLibraryManager();
            });
            down.setEnabled(position < documents.size() - 1);
            row.addView(down, new LinearLayout.LayoutParams(dp(38), dp(45)));
            Button close = button("×", view -> {
                closeOpenDocument(position);
                dialog.dismiss();
                showLibraryManager();
            });
            close.setContentDescription("Close " + session.name);
            row.addView(close, new LinearLayout.LayoutParams(dp(38), dp(45)));
        }
        if (!recentDocuments.isEmpty()) {
            TextView heading = text("RECENTLY CLOSED", 11, colors.mutedText, true);
            heading.setPadding(0, dp(14), 0, dp(7));
            list.addView(heading);
            for (DocumentSession recent : new ArrayList<>(recentDocuments)) {
                TextView name = text(shortName(recent.name) + "  ·  Page " +
                    (recent.page + 1) + "    ↗", 13, colors.foreground, false);
                name.setGravity(Gravity.CENTER_VERTICAL);
                name.setPadding(dp(6), dp(4), dp(6), dp(4));
                list.addView(name, new LinearLayout.LayoutParams(-1, dp(47)));
                name.setOnClickListener(view -> {
                    recentDocuments.remove(recent);
                    documents.add(recent);
                    scheduleLibrarySave();
                    dialog.dismiss();
                    switchDocument(documents.size() - 1);
                });
            }
        }
        dialog.show();
    }

    private String shortName(String name) {
        if (name == null) return "PDF";
        if (name.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf"))
            return name.substring(0, name.length() - 4);
        return name;
    }

    private void updatePageCounter() {
        boolean has = renderer != null && !pageOrder.isEmpty();
        if (pageScrubber != null)
            pageScrubber.setPage(has ? pageIndex : 0, has ? pageOrder.size() : 0);
        if (pageLabel != null)
            pageLabel.setText(has
                ? documents.size() + (documents.size() == 1 ? " document" : " documents")
                    + " · " + pageOrder.size() + " pages"
                : "Open documents");
        if (documentSelector != null) {
            documentSelector.setText(has ? shortName(documentName) + "  ▾" : "Choose PDF ▾");
            documentSelector.setEnabled(has);
        }
        if (pageSelector != null) {
            pageSelector.setText(has
                ? (pageIndex + 1) + " / " + pageOrder.size() + "  ▾"
                : "— / —");
            pageSelector.setEnabled(has);
        }
    }

    private void showPageBadge() {
        // Kept as a compatibility point for navigation callbacks.
        updatePageCounter();
    }

    private void dismissWheel() {
        if (wheelOverlay != null) {
            FrameLayout shown = wheelOverlay;
            wheelOverlay = null;
            pickerWheel = null;
            shown.animate().cancel();
            shown.animate().alpha(0f).setDuration(130)
                .withEndAction(() -> {
                    if (host != null && shown.getParent() == host) host.removeView(shown);
                }).start();
        }
    }

    private void showWheel(boolean pages) {
        if (!ready()) return;
        dismissDragPreview(false);
        dismissWheel();

        ArrayList<String> items = new ArrayList<>();
        if (pages) {
            for (int i = 0; i < pageOrder.size(); i++)
                items.add("Page " + (i + 1));
        } else {
            for (int i = 0; i < documents.size(); i++) {
                DocumentSession session = documents.get(i);
                items.add((i == activeDocument ? "● " : "") +
                    shortName(session.name) + "  · p " + (session.page + 1));
            }
        }
        if (items.isEmpty()) return;

        FrameLayout overlay = new FrameLayout(this);
        wheelOverlay = overlay;
        overlay.setBackgroundColor(Color.argb(48, 0, 0, 0));
        overlay.setOnClickListener(view -> dismissWheel());
        overlay.setAlpha(0f);
        host.addView(overlay, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(colors.rounded(this, Color.rgb(26, 29, 33),
            Color.TRANSPARENT, 18));
        card.setClickable(true);
        int availableWidth = Math.max(dp(190),
            getResources().getDisplayMetrics().widthPixels - dp(30));
        int availableHeight = Math.max(dp(150),
            getResources().getDisplayMetrics().heightPixels - dp(210));
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
            Math.min(dp(292), availableWidth), Math.min(dp(376), availableHeight),
            Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        params.bottomMargin = dp(108);
        overlay.addView(card, params);
        card.setTranslationY(dp(12));

        TextView heading = text(pages ? "PAGES" : "OPEN DOCUMENTS", 11,
            Color.rgb(170, 177, 187), true);
        heading.setLetterSpacing(.09f);
        heading.setPadding(dp(22), 0, 0, 0);
        card.addView(heading, new LinearLayout.LayoutParams(-1, dp(35)));

        PickerWheel wheel = new PickerWheel(this, items,
            pages ? pageIndex : Math.max(0, activeDocument), selected -> {
                if (wheelOverlay != overlay) return;
                if (pages) {
                    if (renderer != null && selected >= 0 && selected < pageOrder.size()) {
                        pageIndex = selected;
                        pdfPages.scrollToPage(selected);
                        refreshUI();
                    }
                } else {
                    switchDocument(selected);
                }
            });
        pickerWheel = wheel;
        card.addView(wheel, new LinearLayout.LayoutParams(-1, 0, 1));

        TextView hint = text(pages ? "Scroll to jump to a page" :
            "Scroll to switch PDFs", 12, Color.rgb(157, 164, 176), false);
        hint.setGravity(Gravity.CENTER);
        card.addView(hint, new LinearLayout.LayoutParams(-1, dp(36)));

        if (!pages) {
            TextView add = text("+ Add more PDFs", 13, Color.rgb(169, 198, 255), true);
            add.setGravity(Gravity.CENTER);
            add.setOnClickListener(view -> {
                dismissWheel();
                chooseDocument();
            });
            card.addView(add, new LinearLayout.LayoutParams(-1, dp(43)));
            TextView manage = text("Manage open PDFs", 13, Color.WHITE, true);
            manage.setGravity(Gravity.CENTER);
            manage.setOnClickListener(view -> {
                dismissWheel();
                showLibraryManager();
            });
            card.addView(manage, new LinearLayout.LayoutParams(-1, dp(40)));
        } else {
            // Same vertical wheel center for documents and pages.
            card.addView(new View(this), new LinearLayout.LayoutParams(-1, dp(43)));
        }
        overlay.animate().alpha(1f).setDuration(150).start();
        card.animate().translationY(0f).setDuration(165)
            .setInterpolator(new android.view.animation.DecelerateInterpolator(1.5f))
            .start();
    }

    private void applyChrome() {
        if (pdfPages != null) pdfPages.setReaderChromeVisible(chromeVisible);
        if (pageScrubber != null) pageScrubber.setChromeVisible(chromeVisible);
        animateBar(headerView, chromeVisible, true);
        animateBar(footerView, chromeVisible, false);

    }

    private void animateBar(View bar, boolean show, boolean top) {
        if (bar == null) return;
        // Match the reader's inset animation duration and easing. Previously
        // the bar faded in 165-185ms while the PDF viewport snapped instantly.
        // Both transitions now move together, even if a second tap reverses one.
        bar.animate().cancel();
        int displacement = top ? -1 : 1;
        float hiddenY = displacement * dp(top ? 18 : 22);
        android.view.animation.DecelerateInterpolator ease =
            new android.view.animation.DecelerateInterpolator(1.45f);
        if (show) {
            bar.setVisibility(View.VISIBLE);
            bar.animate().alpha(1f).translationY(0f).setDuration(240)
                .setInterpolator(ease).start();
        } else {
            bar.animate().alpha(0f).translationY(hiddenY)
                .setDuration(240).setInterpolator(ease)
                .withEndAction(() -> {
                    if (!chromeVisible) bar.setVisibility(View.GONE);
                }).start();
        }
    }

    private void toggleChrome() {
        if (renderer == null || focusOverlay != null) return;
        chromeVisible = !chromeVisible;
        applyChrome();
    }

    private String zoomTitle(float zoom) {
        return Math.round(zoom * 100) + "% ▾";
    }

    /** Zoom remains available only when a single page is in focus mode. */
    private void chooseZoom(boolean focused) {
        if (focusPage == null) return;
        String[] labels = new String[ZOOM_LEVELS.length];
        float current = focusPage.getZoom();
        int selected = 0;
        float closest = Float.MAX_VALUE;
        for (int i = 0; i < ZOOM_LEVELS.length; i++) {
            labels[i] = ZOOM_LEVELS[i] + "%";
            float distance = Math.abs(current * 100f - ZOOM_LEVELS[i]);
            if (distance < closest) { selected = i; closest = distance; }
        }
        new AlertDialog.Builder(this)
            .setTitle("Focus zoom")
            .setSingleChoiceItems(labels, selected, (dialog, index) -> {
                if (focusPage != null) focusPage.animateToZoom(ZOOM_LEVELS[index] / 100f);
                dialog.dismiss();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    /** Swipes advance exactly one page in the continuous reader while a brief
     * directional transition separates the old and new page. Vertical scroll
     * remains uninterrupted. */
    private void swipeNormalPage(int fromPosition, int direction) {
        if (!ready() || focusOverlay != null) return;
        int next = fromPosition + direction;
        if (next < 0 || next >= pageOrder.size()) return;
        pdfPages.animate().cancel();
        pdfPages.animate()
            .translationX(-direction * dp(13)).alpha(.83f).setDuration(85)
            .withEndAction(() -> {
                if (!ready() || focusOverlay != null) return;
                pageIndex = next;
                pdfPages.scrollToPage(next);
                refreshUI();
                pdfPages.setTranslationX(direction * dp(13));
                pdfPages.animate().translationX(0).alpha(1f).setDuration(145)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.4f))
                    .start();
            }).start();
    }

    private void showFocus(int position) {
        if (!ready() || position < 0 || position >= pageOrder.size()) return;
        closeFocus(false);
        focusOverlay = new FrameLayout(this);
        focusOverlay.setBackgroundColor(Color.argb(
            colors.dark ? 225 : 190, 14, 18, 25));

        focusPage = new FocusPageView(this, new FocusPageView.Actions() {
            @Override public void onDoubleTap() { closeFocus(); }
            @Override public void onSingleTap() {
                if (focusToolbar != null) {
                    focusToolbar.animate().cancel();
                    boolean visible = focusToolbar.getVisibility() == View.VISIBLE;
                    if (visible) {
                        focusToolbar.animate().alpha(0f).translationY(-dp(12))
                            .setDuration(145).withEndAction(() -> {
                                if (focusToolbar != null) focusToolbar.setVisibility(View.GONE);
                            }).start();
                    } else {
                        focusToolbar.setVisibility(View.VISIBLE);
                        focusToolbar.setAlpha(0f);
                        focusToolbar.setTranslationY(-dp(12));
                        focusToolbar.animate().alpha(1f).translationY(0f)
                            .setDuration(165).start();
                    }
                }
            }
            @Override public void onZoomChanged(float zoom) {
                if (focusZoomButton != null) focusZoomButton.setText(zoomTitle(zoom));
            }
            @Override public void onHorizontalSwipe(int direction) {
                swipeFocusedPage(direction);
            }
        });
        focusOverlay.addView(focusPage, new FrameLayout.LayoutParams(-1, -1));
        focusLoading = text("Loading page…", 14, Color.WHITE, false);
        focusLoading.setGravity(Gravity.CENTER);
        focusOverlay.addView(focusLoading,
            new FrameLayout.LayoutParams(-1, dp(50), Gravity.CENTER));

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(12), dp(6), dp(12), dp(6));
        bar.setBackgroundColor(barBackground);
        focusToolbar = bar;
        focusOverlay.addView(bar, new FrameLayout.LayoutParams(-1, dp(58), Gravity.TOP));

        ReaderIcon close = iconButton(ReaderIcon.CLOSE, "Close focused page",
            view -> closeFocus());
        bar.addView(close, new LinearLayout.LayoutParams(dp(48), dp(46)));

        focusPageTitle = text("Page " + (position + 1) + " of " + pageOrder.size(),
            15, barForeground, true);
        bar.addView(focusPageTitle, new LinearLayout.LayoutParams(0, -1, 1));

        focusZoomButton = button("100% ▾", v -> chooseZoom(true));
        focusZoomButton.setTextColor(barForeground);
        focusZoomButton.setBackground(colors.rounded(this, Color.TRANSPARENT,
            Color.TRANSPARENT, 9));
        focusZoomButton.setContentDescription("Focused zoom level");
        bar.addView(focusZoomButton, new LinearLayout.LayoutParams(-2, dp(42)));

        focusOverlay.setAlpha(0f);
        host.addView(focusOverlay, new FrameLayout.LayoutParams(-1, -1));
        focusOverlay.animate().alpha(1f).setDuration(170)
            .setInterpolator(new android.view.animation.DecelerateInterpolator(1.4f))
            .start();
        focusedBitmapReady = false;
        renderFocusedPage(position, 0);
    }

    private void swipeFocusedPage(int direction) {
        if (focusOverlay == null || focusPage == null || !ready()) return;
        int target = focusedPosition + direction;
        if (target < 0 || target >= pageOrder.size()) return;
        pageIndex = target;
        pdfPages.scrollToPage(target);
        refreshUI();
        renderFocusedPage(target, direction);
    }

    /** Keep the existing image visible during the next page's background render,
     * then cross-slide by a few pixels without rebuilding the focus overlay. */
    private void renderFocusedPage(int position, int direction) {
        if (focusOverlay == null || position < 0 || position >= pageOrder.size()) return;
        // Cancel a pending cross-slide without leaking its not-yet-displayed bitmap.
        if (pendingFocusSwap != null) {
            if (!pendingFocusSwap.isRecycled()) pendingFocusSwap.recycle();
            pendingFocusSwap = null;
        }
        if (focusPage != null && focusedBitmapReady) {
            focusPage.animate().cancel();
            focusPage.setTranslationX(0f);
            focusPage.setAlpha(1f);
        }
        focusedPosition = position;
        if (focusPageTitle != null)
            focusPageTitle.setText("Page " + (position + 1) + " of " + pageOrder.size());
        final int originalPage = pageOrder.get(position);
        final int request = ++focusGeneration;
        final Uri source = sourceUri;
        final String password = activePassword();

        background.execute(() -> {
            Bitmap rendered = null;
            String error = null;
            try {
                OpenedPdf focused = openPdf(source, password);
                try (PdfRenderer focusedRenderer = focused.renderer;
                     PdfRenderer.Page page = focusedRenderer.openPage(originalPage)) {
                    float scale = Math.min(3.5f,
                        3000f / Math.max(page.getWidth(), page.getHeight()));
                    rendered = Bitmap.createBitmap(
                        Math.max(1, Math.round(page.getWidth() * scale)),
                        Math.max(1, Math.round(page.getHeight() * scale)),
                        Bitmap.Config.ARGB_8888);
                    rendered.eraseColor(Color.WHITE);
                    page.render(rendered, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                }
            } catch (Exception ex) {
                if (rendered != null) rendered.recycle();
                rendered = null;
                error = errorMessage(ex);
            }
            final Bitmap result = rendered;
            final String message = error;
            runOnUiThread(() -> {
                if (request != focusGeneration || focusOverlay == null ||
                    focusPage == null) {
                    if (result != null) result.recycle();
                    return;
                }
                if (result == null) {
                    toast("Unable to open focused page: " + message);
                    closeFocus();
                    return;
                }
                final FocusPageView current = focusPage;
                boolean first = !focusedBitmapReady;
                focusedBitmapReady = true;
                if (first || direction == 0) {
                    if (focusLoading != null) focusLoading.setVisibility(View.GONE);
                    current.setBitmap(result);
                    current.setAlpha(0f);
                    current.animate().alpha(1f).setDuration(170).start();
                    current.animateToZoom(1.5f);
                } else {
                    current.animate().cancel();
                    pendingFocusSwap = result;
                    current.animate().alpha(.58f)
                        .translationX(-direction * dp(20)).setDuration(90)
                        .withEndAction(() -> {
                            if (focusPage != current || request != focusGeneration ||
                                pendingFocusSwap != result) {
                                if (!result.isRecycled()) result.recycle();
                                return;
                            }
                            pendingFocusSwap = null;
                            if (focusLoading != null) focusLoading.setVisibility(View.GONE);
                            // Keep the exact user-selected zoom (100%-500%)
                            // across page swipes rather than forcing 150% again.
                            current.setBitmap(result, true);
                            current.setTranslationX(direction * dp(22));
                            current.animate().alpha(1f).translationX(0f)
                                .setDuration(155)
                                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.5f))
                                .start();
                        }).start();
                }
            });
        });
    }

    private void closeFocus() { closeFocus(true); }

    private void closeFocus(boolean animate) {
        focusGeneration++;
        if (pendingFocusSwap != null) {
            if (!pendingFocusSwap.isRecycled()) pendingFocusSwap.recycle();
            pendingFocusSwap = null;
        }
        if (focusPage != null) focusPage.animate().cancel();
        final FrameLayout overlay = focusOverlay;
        final FocusPageView page = focusPage;
        focusOverlay = null;
        focusPage = null;
        focusPageTitle = null;
        focusedPosition = -1;
        focusedBitmapReady = false;
        focusZoomButton = null;
        focusToolbar = null;
        focusLoading = null;
        if (overlay == null) return;
        overlay.animate().cancel();
        Runnable clean = () -> {
            if (host != null && overlay.getParent() == host) host.removeView(overlay);
            if (page != null) page.dispose();
        };
        if (animate) {
            overlay.animate().alpha(0f).setDuration(145)
                .setInterpolator(new android.view.animation.AccelerateInterpolator(1.2f))
                .withEndAction(clean).start();
        } else clean.run();
    }

    @Override public void onBackPressed() {
        if (searchOverlay != null) {
            dismissSearch();
        } else if (dragPreviewOverlay != null) {
            dismissDragPreview(true);
        } else if (editOverlay != null) {
            dismissEditMenu();
        } else if (wheelOverlay != null) {
            dismissWheel();
        } else if (focusOverlay != null) {
            closeFocus();
        } else if (!chromeVisible) {
            chromeVisible = true;
            applyChrome();
        } else {
            super.onBackPressed();
        }
    }

    private boolean ready() { return renderer != null && !pageOrder.isEmpty() && !busy; }

    private void refreshUI() {
        boolean has = renderer != null && !pageOrder.isEmpty();
        boolean enabled = has && !busy;
        if (saveButton != null) saveButton.setEnabled(enabled);
        if (shareButton != null) {
            shareButton.setEnabled(enabled);
            shareButton.setAlpha(enabled ? 1f : .40f);
        }
        if (openButton != null) openButton.setEnabled(!busy);
        for (View action : documentButtons) {
            action.setEnabled(enabled);
            action.setAlpha(enabled ? 1f : .40f);
        }
        fileLabel.setText(has ? documentName : "PDF");
        updatePageCounter();
        updateBookmarkAction();

    }

    private void setBusy(boolean value) {
        busy = value;
        if (saveButton != null)
            saveButton.setContentDescription(value ? "Saving PDF…" : "Save PDF");
        refreshUI();
    }

    private void chooseDocument() {
        if (busy) return;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.setType("application/pdf");
        picker.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(picker, OPEN_FILE);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == OPEN_FILE) {
            if (resultCode != RESULT_OK || data == null) return;
            ArrayList<Uri> picked = new ArrayList<>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                    Uri item = data.getClipData().getItemAt(i).getUri();
                    if (item != null && !picked.contains(item)) picked.add(item);
                }
            }
            if (data.getData() != null && !picked.contains(data.getData()))
                picked.add(data.getData());
            for (Uri item : picked) {
                try {
                    getContentResolver().takePersistableUriPermission(
                        item, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (SecurityException ignored) { }
            }
            addDocuments(picked);
        } else if (requestCode == SAVE_FILE) {
            ArrayList<Integer> selected = pendingSavePages;
            pendingSavePages = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null && selected != null) {
                exportToUri(data.getData(), selected);
            }
        }
    }

    private String getDocumentName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(
            uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && cursor.getString(0) != null)
                return cursor.getString(0);
        } catch (Exception ignored) { }
        return "document.pdf";
    }

    private void addDocuments(List<Uri> picked) {
        if (busy || picked == null || picked.isEmpty()) return;
        int firstNew = -1;
        for (Uri uri : picked) {
            if (uri == null) continue;
            int existing = -1;
            for (int i = 0; i < documents.size(); i++)
                if (documents.get(i).uri.equals(uri)) { existing = i; break; }
            if (existing >= 0) {
                if (firstNew < 0) firstNew = existing;
            } else {
                DocumentSession previous = null;
                for (DocumentSession item : recentDocuments) {
                    if (item.uri.equals(uri)) { previous = item; break; }
                }
                if (previous != null) recentDocuments.remove(previous);
                documents.add(previous == null ?
                    new DocumentSession(uri, getDocumentName(uri)) : previous);
                if (firstNew < 0) firstNew = documents.size() - 1;
            }
        }
        if (firstNew >= 0) switchDocument(firstNew);
    }

    private void saveActiveSession() {
        if (activeDocument < 0 || activeDocument >= documents.size() || renderer == null)
            return;
        DocumentSession current = documents.get(activeDocument);
        current.order.clear();
        current.order.addAll(pageOrder);
        current.page = pageIndex;
        current.progress = pdfPages == null ? pageIndex :
            Math.max(0f, pdfPages.getReadingProgress());
        scheduleLibrarySave();
    }

    private void scheduleLibrarySave() {
        if (restoringLibrary || host == null) return;
        uiHandler.removeCallbacks(saveLibraryRunnable);
        uiHandler.postDelayed(saveLibraryRunnable, 800);
    }

    private void addToRecent(DocumentSession session) {
        if (session == null) return;
        session.password = null;
        recentDocuments.removeIf(item -> item.uri.equals(session.uri));
        recentDocuments.add(0, session);
        while (recentDocuments.size() > 12)
            recentDocuments.remove(recentDocuments.size() - 1);
        scheduleLibrarySave();
    }

    private JSONObject sessionJson(DocumentSession session) throws JSONException {
        JSONObject item = new JSONObject();
        item.put("uri", session.uri.toString());
        item.put("name", session.name);
        item.put("page", session.page);
        item.put("progress", session.progress);
        JSONArray order = new JSONArray();
        for (Integer page : session.order) order.put(page);
        item.put("order", order);
        JSONArray marks = new JSONArray();
        for (Integer page : session.bookmarks) marks.put(page);
        item.put("bookmarks", marks);
        return item;
    }

    private DocumentSession sessionFromJson(JSONObject entry) {
        if (entry == null) return null;
        String value = entry.optString("uri", "");
        if (value.isEmpty()) return null;
        DocumentSession session = new DocumentSession(
            Uri.parse(value), entry.optString("name", "document.pdf"));
        session.page = Math.max(0, entry.optInt("page", 0));
        session.progress = (float)entry.optDouble("progress", session.page);
        JSONArray order = entry.optJSONArray("order");
        if (order != null)
            for (int j = 0; j < order.length(); j++) session.order.add(order.optInt(j));
        JSONArray marks = entry.optJSONArray("bookmarks");
        if (marks != null)
            for (int j = 0; j < marks.length(); j++) session.bookmarks.add(marks.optInt(j));
        return session;
    }

    private void persistLibrary() {
        if (restoringLibrary) return;
        try {
            JSONArray items = new JSONArray();
            for (DocumentSession session : documents) items.put(sessionJson(session));
            JSONArray recent = new JSONArray();
            for (DocumentSession session : recentDocuments) recent.put(sessionJson(session));
            JSONObject state = new JSONObject();
            state.put("active", activeDocument);
            state.put("documents", items);
            state.put("recent", recent);
            getSharedPreferences(LIBRARY_PREF, MODE_PRIVATE).edit()
                .putString("state", state.toString()).apply();
        } catch (JSONException ignored) { }
    }

    private void restoreSavedLibrary() {
        String saved = getSharedPreferences(LIBRARY_PREF, MODE_PRIVATE)
            .getString("state", null);
        if (saved == null || !documents.isEmpty()) return;
        restoringLibrary = true;
        try {
            JSONObject state = new JSONObject(saved);
            JSONArray items = state.optJSONArray("documents");
            if (items == null) return;
            for (int i = 0; i < items.length(); i++) {
                DocumentSession session = sessionFromJson(items.optJSONObject(i));
                if (session != null) documents.add(session);
            }
            JSONArray recent = state.optJSONArray("recent");
            if (recent != null) {
                for (int i = 0; i < recent.length(); i++) {
                    DocumentSession session = sessionFromJson(recent.optJSONObject(i));
                    if (session != null) recentDocuments.add(session);
                }
            }
            if (!documents.isEmpty())
                switchDocument(Math.max(0, Math.min(documents.size() - 1,
                    state.optInt("active", 0))));
        } catch (JSONException ignored) { }
        finally { restoringLibrary = false; }
    }

    /** PDF outlines are indexed off-thread and cached with each open document. */
    private void loadChapters(DocumentSession session) {
        if (session.chaptersLoaded || session.chaptersLoading) return;
        session.chaptersLoading = true;
        final String password = session.password;
        chapterWorker.execute(() -> {
            try {
                List<DocumentIndex.Chapter> found =
                    DocumentIndex.chapters(getContentResolver(), session.uri, password);
                runOnUiThread(() -> {
                    if (!documents.contains(session)) return;
                    session.chapters.clear();
                    for (DocumentIndex.Chapter part : found) {
                        session.chapters.add(new Chapter(part.title, part.originalPage));
                    }
                    session.chaptersLoading = false;
                    session.chaptersLoaded = true;
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    session.chaptersLoading = false;
                    session.chaptersLoaded = true;
                });
            }
        });
    }

    private void goToOriginalPage(int original) {
        int position = pageOrder.indexOf(original);
        if (position < 0 || !ready()) return;
        pageIndex = position;
        pdfPages.scrollToPage(position);
        refreshUI();
        if (hapticsEnabled && pageSelector != null)
            pageSelector.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
    }

    private void updateBookmarkAction() {
        if (bookmarkButton == null || bookmarkCaption == null) return;
        boolean saved = renderer != null && activeDocument >= 0 &&
            activeDocument < documents.size() && pageIndex >= 0 &&
            pageIndex < pageOrder.size() &&
            documents.get(activeDocument).bookmarks.contains(pageOrder.get(pageIndex));
        bookmarkButton.setSelected(saved);
        bookmarkButton.setContentDescription(saved ? "Remove saved page" : "Save current page");
        bookmarkCaption.setText(saved ? "Saved" : "Save");
        if (bookmarkButton.getParent() instanceof View)
            ((View)bookmarkButton.getParent()).setContentDescription(
                saved ? "Remove saved page" : "Save current page");
    }

    private void toggleBookmark() {
        if (!ready()) return;
        DocumentSession session = documents.get(activeDocument);
        int original = pageOrder.get(pageIndex);
        boolean saved = session.bookmarks.add(original);
        if (!saved) session.bookmarks.remove(original);
        updateBookmarkAction();
        scheduleLibrarySave();
        if (hapticsEnabled && bookmarkButton != null)
            bookmarkButton.performHapticFeedback(
                android.view.HapticFeedbackConstants.CLOCK_TICK);
        toast(saved ? "Page " + (pageIndex + 1) + " saved" : "Page removed from saved");
    }

    /** One-tap saved-page list. Saving/removing is a separate direct action. */
    private void showBookmarks() {
        if (!ready()) return;
        DocumentSession session = documents.get(activeDocument);
        ArrayList<Integer> ordered = new ArrayList<>(session.bookmarks);
        ordered.removeIf(original -> !pageOrder.contains(original));
        ordered.sort((a, b) -> Integer.compare(pageOrder.indexOf(a), pageOrder.indexOf(b)));

        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
            .setTitle("Saved pages")
            .setPositiveButton("Chapters", (d, which) -> showChapters())
            .setNegativeButton("Done", null);
        if (ordered.isEmpty()) {
            dialog.setMessage("No saved pages yet. Tap Save while reading to keep a page here.");
        } else {
            String[] labels = new String[ordered.size()];
            for (int i = 0; i < ordered.size(); i++) {
                int shownPage = pageOrder.indexOf(ordered.get(i)) + 1;
                labels[i] = "Page " + shownPage +
                    (shownPage - 1 == pageIndex ? "  ·  Current page" : "");
            }
            dialog.setItems(labels, (d, selected) -> goToOriginalPage(ordered.get(selected)));
        }
        dialog.show();
    }

    /** Embedded PDF table of contents lives outside the saved-page list. */
    private void showChapters() {
        if (!ready()) return;
        DocumentSession session = documents.get(activeDocument);
        if (!session.chaptersLoaded) {
            toast("Chapters are still loading");
            return;
        }
        ArrayList<Chapter> valid = new ArrayList<>();
        for (Chapter chapter : session.chapters) {
            if (pageOrder.contains(chapter.originalPage)) valid.add(chapter);
        }
        if (valid.isEmpty()) {
            toast("This PDF has no chapter list");
            return;
        }
        String[] labels = new String[valid.size()];
        for (int i = 0; i < valid.size(); i++) {
            Chapter chapter = valid.get(i);
            labels[i] = chapter.title + "  ·  Page " +
                (pageOrder.indexOf(chapter.originalPage) + 1);
        }
        new AlertDialog.Builder(this)
            .setTitle("Chapters")
            .setItems(labels, (dialog, selected) ->
                goToOriginalPage(valid.get(selected).originalPage))
            .setNegativeButton("Close", null)
            .show();
    }

    /** A small search bar over the document, not a blocking results dialog. */
    private void searchPdf() {
        if (!ready()) return;
        if (focusOverlay != null) closeFocus();
        if (searchOverlay != null) {
            if (searchInput != null) searchInput.requestFocus();
            return;
        }
        if (!chromeVisible) {
            chromeVisible = true;
            applyChrome();
        }

        FrameLayout overlay = new FrameLayout(this);
        searchOverlay = overlay;
        overlay.setAlpha(0f);
        FrameLayout.LayoutParams overlayParams = new FrameLayout.LayoutParams(
            -1, dp(85), Gravity.TOP);
        overlayParams.topMargin = dp(61);
        host.addView(overlay, overlayParams);

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(9), dp(5), dp(8), dp(4));
        panel.setElevation(dp(7));
        panel.setBackground(colors.rounded(this, barBackground,
            Color.TRANSPARENT, 14));
        FrameLayout.LayoutParams panelParams = new FrameLayout.LayoutParams(
            -1, -1);
        panelParams.leftMargin = dp(10);
        panelParams.rightMargin = dp(10);
        overlay.addView(panel, panelParams);

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        panel.addView(row, new LinearLayout.LayoutParams(-1, dp(53)));

        EditText input = new EditText(this);
        searchInput = input;
        input.setSingleLine(true);
        input.setTextSize(15);
        input.setTextColor(barForeground);
        input.setHintTextColor(barMuted);
        input.setHint("Find in PDF");
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        input.setPadding(dp(9), 0, dp(5), 0);
        input.setBackgroundColor(Color.TRANSPARENT);
        row.addView(input, new LinearLayout.LayoutParams(0, dp(47), 1));

        Button previous = button("↑", view -> moveSearchMatch(-1));
        searchPrevious = previous;
        compactSearchButton(previous, "Previous result");
        row.addView(previous, new LinearLayout.LayoutParams(dp(44), dp(48)));

        Button next = button("↓", view -> moveSearchMatch(1));
        searchNext = next;
        compactSearchButton(next, "Next result");
        row.addView(next, new LinearLayout.LayoutParams(dp(44), dp(48)));

        Button close = button("×", view -> dismissSearch());
        compactSearchButton(close, "Close search");
        close.setTextSize(22);
        row.addView(close, new LinearLayout.LayoutParams(dp(44), dp(48)));

        searchStatus = text("Type at least 2 letters", 11, barMuted, false);
        searchStatus.setPadding(dp(9), 0, 0, 0);
        panel.addView(searchStatus, new LinearLayout.LayoutParams(-1, dp(20)));
        updateSearchControls();

        final Uri document = sourceUri;
        final String password = activePassword();
        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start,
                                                     int count, int after) { }
            @Override public void onTextChanged(CharSequence value, int start,
                                                int before, int count) {
                final String query = value.toString().trim();
                final int generation = ++searchGeneration;
                if (searchDebounce != null) uiHandler.removeCallbacks(searchDebounce);
                activeSearch = null;
                searchMatchIndex = -1;
                pdfPages.setSearchHighlights(null);
                updateSearchControls();
                if (query.length() < 2) {
                    if (searchStatus != null)
                        searchStatus.setText("Type at least 2 letters");
                    return;
                }
                if (searchStatus != null) searchStatus.setText("Searching…");
                searchDebounce = () -> indexWorker.execute(() -> {
                    if (generation != searchGeneration) return;
                    DocumentIndex.SearchResult result = null;
                    String failure = null;
                    try {
                        result = DocumentIndex.search(getContentResolver(),
                            document, password, query, () -> generation != searchGeneration);
                    } catch (Exception error) {
                        failure = errorMessage(error);
                    }
                    final DocumentIndex.SearchResult completed = result;
                    final String message = failure;
                    runOnUiThread(() -> {
                        if (generation != searchGeneration || searchOverlay == null
                            || !document.equals(sourceUri)) return;
                        if (completed == null) {
                            if (searchStatus != null)
                                searchStatus.setText("Couldn't search: " + message);
                            return;
                        }
                        // Navigate in the reader's current page order, even if pages
                        // have been rearranged since the PDF was opened.
                        completed.matches.sort((a, b) -> Integer.compare(
                            pageOrder.indexOf(a.originalPage),
                            pageOrder.indexOf(b.originalPage)));
                        activeSearch = completed;
                        pdfPages.setSearchHighlights(completed.highlights);
                        if (completed.matches.isEmpty()) {
                            if (searchStatus != null)
                                searchStatus.setText("No matches in selectable text");
                            updateSearchControls();
                            return;
                        }
                        int first = 0;
                        for (int j = 0; j < completed.matches.size(); j++) {
                            if (pageOrder.indexOf(completed.matches.get(j).originalPage)
                                >= pageIndex) {
                                first = j;
                                break;
                            }
                        }
                        searchMatchIndex = first;
                        updateSearchControls();
                        // Show the first relevant match as soon as search completes.
                        showSearchMatch(false);
                    });
                });
                uiHandler.postDelayed(searchDebounce, 380);
            }
            @Override public void afterTextChanged(android.text.Editable editable) { }
        });
        input.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                hideSearchKeyboard();
                if (activeSearch != null && !activeSearch.matches.isEmpty())
                    showSearchMatch(false);
                return true;
            }
            return false;
        });

        overlay.animate().alpha(1f).setDuration(140).start();
        input.requestFocus();
        input.postDelayed(() -> {
            if (searchOverlay == overlay && searchInput == input) {
                android.view.inputmethod.InputMethodManager keyboard =
                    (android.view.inputmethod.InputMethodManager)
                        getSystemService(INPUT_METHOD_SERVICE);
                if (keyboard != null)
                    keyboard.showSoftInput(input,
                        android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            }
        }, 170);
    }

    private void compactSearchButton(Button button, String description) {
        button.setTextSize(20);
        button.setTextColor(barForeground);
        button.setContentDescription(description);
        button.setPadding(0, 0, 0, 0);
        button.setBackgroundColor(Color.TRANSPARENT);
    }

    private void updateSearchControls() {
        int total = activeSearch == null ? 0 : activeSearch.matches.size();
        boolean available = total > 0;
        if (searchPrevious != null) {
            searchPrevious.setEnabled(available);
            searchPrevious.setAlpha(available ? 1f : .35f);
        }
        if (searchNext != null) {
            searchNext.setEnabled(available);
            searchNext.setAlpha(available ? 1f : .35f);
        }
        if (available && searchStatus != null) {
            searchStatus.setText((searchMatchIndex + 1) + " of " + total +
                (activeSearch.truncated ? "  ·  First 200 matches" : ""));
        }
    }

    private void moveSearchMatch(int direction) {
        if (activeSearch == null || activeSearch.matches.isEmpty()) return;
        int size = activeSearch.matches.size();
        searchMatchIndex = (searchMatchIndex + direction + size) % size;
        showSearchMatch(true);
    }

    private void showSearchMatch(boolean hideKeyboard) {
        if (activeSearch == null || activeSearch.matches.isEmpty()
            || searchMatchIndex < 0 || !ready()) return;
        if (hideKeyboard) hideSearchKeyboard();
        updateSearchControls();
        goToOriginalPage(activeSearch.matches.get(searchMatchIndex).originalPage);
    }

    private void hideSearchKeyboard() {
        if (searchInput == null) return;
        android.view.inputmethod.InputMethodManager keyboard =
            (android.view.inputmethod.InputMethodManager)
                getSystemService(INPUT_METHOD_SERVICE);
        if (keyboard != null)
            keyboard.hideSoftInputFromWindow(searchInput.getWindowToken(), 0);
        searchInput.clearFocus();
    }

    private void dismissSearch() {
        ++searchGeneration;
        if (searchDebounce != null) {
            uiHandler.removeCallbacks(searchDebounce);
            searchDebounce = null;
        }
        hideSearchKeyboard();
        FrameLayout old = searchOverlay;
        searchOverlay = null;
        searchInput = null;
        searchStatus = null;
        searchPrevious = null;
        searchNext = null;
        activeSearch = null;
        searchMatchIndex = -1;
        if (pdfPages != null) pdfPages.setSearchHighlights(null);
        if (old != null) {
            old.animate().cancel();
            old.animate().alpha(0f).setDuration(120)
                .withEndAction(() -> {
                    if (host != null && old.getParent() == host) host.removeView(old);
                }).start();
        }
    }

    private void restoreRecentOnly() {
        String saved = getSharedPreferences(LIBRARY_PREF, MODE_PRIVATE)
            .getString("state", null);
        if (saved == null) return;
        try {
            JSONArray recent = new JSONObject(saved).optJSONArray("recent");
            if (recent == null) return;
            for (int i = 0; i < recent.length(); i++) {
                DocumentSession session = sessionFromJson(recent.optJSONObject(i));
                if (session != null && !recentDocuments.contains(session)) {
                    boolean alreadyOpen = false;
                    for (DocumentSession open : documents)
                        if (open.uri.equals(session.uri)) { alreadyOpen = true; break; }
                    if (!alreadyOpen) recentDocuments.add(session);
                }
            }
        } catch (JSONException ignored) { }
    }

    private void cancelRequestedDocumentSwitch() {
        documentSwitchGeneration++;
        if (passwordDialog != null) {
            passwordDialog.dismiss();
            passwordDialog = null;
        }
        if (pendingDocumentSwitch != null) {
            uiHandler.removeCallbacks(pendingDocumentSwitch);
            pendingDocumentSwitch = null;
        }
        requestedDocument = -1;
    }

    private void applyOpenedDocument(int position, ParcelFileDescriptor descriptor,
                                     PdfRenderer opened) {
        DocumentSession chosen = documents.get(position);
        saveActiveSession();
        dismissSearch(); // Close search before opening a different PDF.
        closeDocument();
        sourceFd = descriptor;
        renderer = opened;
        sourceUri = chosen.uri;
        documentName = chosen.name;
        activeDocument = position;
        requestedDocument = -1;
        pendingDocumentSwitch = null;

        pageOrder.clear();
        if (validOrder(chosen.order)) {
            pageOrder.addAll(chosen.order);
        } else {
            for (int index = 0; index < renderer.getPageCount(); index++)
                pageOrder.add(index);
            chosen.order.clear();
            chosen.order.addAll(pageOrder);
            chosen.page = 0;
        }
        pageIndex = pageOrder.isEmpty() ? 0 :
            Math.max(0, Math.min(pageOrder.size() - 1, chosen.page));
        // Bind and restore atomically; the old setDocument() forced a page-1
        // callback before this value could be applied.
        float restoredProgress = Float.isFinite(chosen.progress)
            ? Math.max(0f, Math.min(pageOrder.size() - 1f, chosen.progress)) : pageIndex;
        int firstVisible = Math.max(0, (int)Math.floor(restoredProgress));
        pdfPages.setDocument(renderer, pageOrder, firstVisible, restoredProgress);
        if (emptyView != null) emptyView.setVisibility(View.GONE);
        if (!chromeVisible) {
            chromeVisible = true;
            applyChrome();
        }
        refreshUI();
        scheduleLibrarySave();
        loadChapters(chosen);
    }

    private static final class OpenedPdf {
        final ParcelFileDescriptor descriptor;
        final PdfRenderer renderer;
        final String password;
        OpenedPdf(ParcelFileDescriptor descriptor, PdfRenderer renderer, String password) {
            this.descriptor = descriptor;
            this.renderer = renderer;
            this.password = password;
        }
    }

    private String activePassword() {
        return activeDocument >= 0 && activeDocument < documents.size()
            ? documents.get(activeDocument).password : null;
    }

    // PdfRenderer on older Android cannot accept passwords. Keep the normal
    // fast path and use the existing PDFBox library only when necessary.
    private OpenedPdf openPdf(Uri uri, String password) throws IOException {
        if (password == null) {
            ParcelFileDescriptor descriptor = getContentResolver().openFileDescriptor(uri, "r");
            if (descriptor == null) throw new IOException("Could not read file");
            try {
                return new OpenedPdf(descriptor, new PdfRenderer(descriptor), null);
            } catch (SecurityException protectedPdf) {
                descriptor.close();
                // Try the empty password first (some encrypted files open freely).
            } catch (IOException | RuntimeException failure) {
                descriptor.close();
                throw failure;
            }
        }

        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IOException("Could not read file");
            try (PDDocument document = PDDocument.load(input, password == null ? "" : password)) {
                // Open a private, seekable file and unlink it BEFORE writing any
                // decrypted content. The OS releases it when descriptors close,
                // including if the app is killed. Never modify the original.
                File temporary = File.createTempFile("reader-", ".tmp", getCacheDir());
                ParcelFileDescriptor descriptor = null;
                try {
                    try (FileOutputStream output = new FileOutputStream(temporary)) {
                        descriptor = ParcelFileDescriptor.open(temporary,
                            ParcelFileDescriptor.MODE_READ_ONLY);
                        if (!temporary.delete())
                            throw new IOException("Could not secure temporary PDF");
                        document.setAllSecurityToBeRemoved(true);
                        document.save(output);
                    }
                    PdfRenderer opened = new PdfRenderer(descriptor);
                    return new OpenedPdf(descriptor, opened, password == null ? "" : password);
                } catch (IOException | RuntimeException failure) {
                    if (descriptor != null) try { descriptor.close(); } catch (IOException ignored) { }
                    throw failure;
                } finally {
                    temporary.delete();
                }
            }
        }
    }

    private void switchDocument(int position) {
        requestDocumentSwitchLive(position, true);
    }

    /** Keep loading and password validation off the UI thread. */
    private void requestDocumentSwitchLive(int position, boolean immediate) {
        if (busy || position < 0 || position >= documents.size()) return;
        if (position == activeDocument && renderer != null) {
            cancelRequestedDocumentSwitch();
            return;
        }
        if (requestedDocument == position) return;
        cancelRequestedDocumentSwitch();
        requestedDocument = position;
        final int token = documentSwitchGeneration;
        final DocumentSession session = documents.get(position);
        Runnable request = () -> {
            pendingDocumentSwitch = null;
            openRequestedDocument(session, session.password, token);
        };
        pendingDocumentSwitch = request;
        uiHandler.postDelayed(request, immediate ? 0 : 55);
    }

    private void openRequestedDocument(DocumentSession session, String password, int token) {
        documentWorker.execute(() -> {
            if (token != documentSwitchGeneration) return;
            OpenedPdf result = null;
            boolean needsPassword = false;
            String error = null;
            try {
                result = openPdf(session.uri, password);
            } catch (InvalidPasswordException failure) {
                needsPassword = true;
            } catch (Exception failure) {
                error = errorMessage(failure);
            }
            final OpenedPdf opened = result;
            final boolean locked = needsPassword;
            final String message = error;
            runOnUiThread(() -> {
                int position = documents.indexOf(session);
                if (token != documentSwitchGeneration || isFinishing() ||
                    isDestroyed() || position < 0 || busy) {
                    if (opened != null) {
                        try { opened.renderer.close(); } catch (Exception ignored) { }
                    }
                    if (token == documentSwitchGeneration) requestedDocument = -1;
                    return;
                }
                if (opened != null) {
                    session.password = opened.password;
                    applyOpenedDocument(position, opened.descriptor, opened.renderer);
                } else if (locked) {
                    session.password = null;
                    showPasswordDialog(session, token, password != null);
                } else {
                    requestedDocument = -1;
                    refreshUI();
                    toast("Could not open PDF: " + message);
                }
            });
        });
    }

    private void showPasswordDialog(DocumentSession session, int token, boolean incorrect) {
        if (passwordDialog != null) passwordDialog.dismiss();
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint("PDF password");
        input.setSaveEnabled(false);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        LinearLayout content = new LinearLayout(this);
        content.setPadding(dp(24), dp(8), dp(24), 0);
        content.addView(input, new LinearLayout.LayoutParams(-1, -2));
        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle("Unlock PDF")
            .setMessage((incorrect ? "Incorrect password. Try again.\n" : "") + session.name)
            .setView(content)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Open", null)
            .create();
        passwordDialog = dialog;
        dialog.setOnCancelListener(ignored -> {
            if (token == documentSwitchGeneration) {
                requestedDocument = -1;
                refreshUI();
            }
        });
        dialog.setOnDismissListener(ignored -> {
            input.setText("");
            if (passwordDialog == dialog) passwordDialog = null;
        });
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> dialog.cancel());
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String entered = input.getText().toString();
                dialog.dismiss();
                if (token == documentSwitchGeneration)
                    openRequestedDocument(session, entered, token);
            });
        });
        input.requestFocus();
        if (dialog.getWindow() != null) dialog.getWindow().setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog.show();
    }

    private void closeAllDocuments() {
        dismissSearch();
        cancelRequestedDocumentSwitch();
        dismissDragPreview(false);
        dismissWheel();
        saveActiveSession();
        for (DocumentSession item : documents) addToRecent(item);
        closeDocument();
        documents.clear();
        activeDocument = -1;
        sourceUri = null;
        pageOrder.clear();
        pageIndex = 0;
        documentName = "document.pdf";
        refreshUI();
        scheduleLibrarySave();
    }

    private void closeDocument() {
        closeFocus(false);
        if (pdfPages != null) pdfPages.clearDocument();
        if (emptyView != null) emptyView.setVisibility(View.VISIBLE);
        if (renderer != null) { try { renderer.close(); } catch (Exception ignored) { } renderer = null; }
        if (sourceFd != null) { try { sourceFd.close(); } catch (Exception ignored) { } sourceFd = null; }
    }

    private void navigate(int distance) {
        if (!ready()) return;
        int target = pageIndex + distance;
        if (target < 0 || target >= pageOrder.size()) return;
        pageIndex = target;
        pdfPages.scrollToPage(pageIndex);
        refreshUI();
    }

    private void showPages() {
        if (!ready()) return;
        String[] labels = new String[pageOrder.size()];
        for (int i = 0; i < labels.length; i++)
            labels[i] = (i + 1) + "   ·   Original page " + (pageOrder.get(i) + 1);
        new AlertDialog.Builder(this)
            .setTitle("Pages (tap to view)")
            .setSingleChoiceItems(labels, pageIndex, (dialog, which) -> {
                pageIndex = which;
                dialog.dismiss();
                pdfPages.scrollToPage(pageIndex);
                refreshUI();
            })
            .setNegativeButton("Close", null)
            .show();
    }

    private EditText numberInput(int initial, String hint) {
        EditText input = new EditText(this);
        input.setText(String.valueOf(initial));
        input.setSelectAllOnFocus(true);
        input.setHint(hint);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setTextSize(16);
        return input;
    }

    private LinearLayout dialogFields(EditText... inputs) {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(24), dp(8), dp(24), dp(4));
        for (EditText field : inputs) container.addView(
            field, new LinearLayout.LayoutParams(-1, dp(55)));
        return container;
    }

    private int numeric(EditText input) {
        try { return Integer.parseInt(input.getText().toString().trim()); }
        catch (NumberFormatException ignored) { return -1; }
    }

    private void movePage() {
        if (!ready()) return;
        EditText to = numberInput(pageIndex + 1, "Position");
        new AlertDialog.Builder(this)
            .setTitle("Move page " + (pageIndex + 1) + " to position")
            .setView(dialogFields(to))
            .setPositiveButton("Move", (dialog, which) -> {
                int target = numeric(to) - 1;
                if (target < 0 || target >= pageOrder.size()) {
                    toast("Enter a position between 1 and " + pageOrder.size());
                    return;
                }
                Integer original = pageOrder.remove(pageIndex);
                pageOrder.add(target, original);
                pageIndex = target;
                pdfPages.pagesChanged(pageIndex);
                refreshUI();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void removeCurrentPage() {
        if (!ready()) return;
        if (pageOrder.size() == 1) { toast("Keep at least one page"); return; }
        new AlertDialog.Builder(this)
            .setMessage("Remove page " + (pageIndex + 1) + " from the saved copy?")
            .setPositiveButton("Remove", (dialog, which) -> {
                pageOrder.remove(pageIndex);
                pageIndex = Math.min(pageIndex, pageOrder.size() - 1);
                pdfPages.pagesChanged(pageIndex);
                refreshUI();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void resetPages() {
        if (!ready()) return;
        new AlertDialog.Builder(this)
            .setMessage("Restore all pages to their original order?")
            .setPositiveButton("Reset", (dialog, which) -> {
                pageOrder.clear();
                for (int i = 0; i < renderer.getPageCount(); i++) pageOrder.add(i);
                pageIndex = 0;
                pdfPages.pagesChanged(pageIndex);
                refreshUI();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void extractPages() {
        if (!ready()) return;
        EditText start = numberInput(1, "From page");
        EditText end = numberInput(pageOrder.size(), "To page (inclusive)");
        new AlertDialog.Builder(this)
            .setTitle("Extract page range")
            .setView(dialogFields(start, end))
            .setPositiveButton("Save range", (dialog, which) -> handleRange(start, end, false))
            .setNeutralButton("Share range", (dialog, which) -> handleRange(start, end, true))
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void handleRange(EditText startInput, EditText endInput, boolean share) {
        int start = numeric(startInput);
        int end = numeric(endInput);
        if (start < 1 || end < start || end > pageOrder.size()) {
            toast("Use a range between 1 and " + pageOrder.size());
            return;
        }
        ArrayList<Integer> range = new ArrayList<>(pageOrder.subList(start - 1, end));
        if (share) sharePages(range);
        else chooseSaveDestination(range, "-pages-" + start + "-" + end);
    }

    private String fileBaseName() {
        String name = documentName;
        if (name.toLowerCase().endsWith(".pdf")) name = name.substring(0, name.length() - 4);
        return name.replaceAll("[\\\\/\\u0000-\\u001f]", "_");
    }

    private void chooseSaveDestination(ArrayList<Integer> pages, String suffix) {
        if (!ready()) return;
        if (activePassword() != null && !isOriginalSelection(pages, renderer.getPageCount())) {
            toast("Edited export is unavailable for protected PDFs");
            return;
        }
        pendingSavePages = pages;
        Intent save = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        save.addCategory(Intent.CATEGORY_OPENABLE);
        save.setType("application/pdf");
        save.putExtra(Intent.EXTRA_TITLE, fileBaseName() + suffix + ".pdf");
        startActivityForResult(save, SAVE_FILE);
    }

    private void exportToUri(Uri destination, ArrayList<Integer> selection) {
        final Uri original = sourceUri;
        final int total = renderer.getPageCount();
        setBusy(true);
        background.execute(() -> {
            String error = null;
            try (OutputStream out = getContentResolver().openOutputStream(destination, "wt")) {
                if (out == null) throw new Exception("Cannot open destination");
                writeSelection(original, out, selection, total);
            } catch (Exception exception) { error = errorMessage(exception); }
            final String result = error;
            runOnUiThread(() -> {
                setBusy(false);
                if (result == null) toast("PDF copy saved");
                else showError(result);
            });
        });
    }

    private void sharePages(ArrayList<Integer> selection) {
        if (!ready()) return;
        if (activePassword() != null && !isOriginalSelection(selection, renderer.getPageCount())) {
            toast("Edited sharing is unavailable for protected PDFs");
            return;
        }
        final Uri original = sourceUri;
        final int total = renderer.getPageCount();
        setBusy(true);
        background.execute(() -> {
            File shared = null;
            String error = null;
            try {
                File directory = new File(getCacheDir(), "shared");
                if (!directory.exists() && !directory.mkdirs()) throw new Exception("Cannot create share cache");
                // Clean previous temporary shares to limit storage use.
                File[] old = directory.listFiles();
                if (old != null) for (File file : old) file.delete();
                shared = new File(directory, "shared-pdf.pdf");
                try (OutputStream out = new FileOutputStream(shared)) {
                    writeSelection(original, out, selection, total);
                }
            } catch (Exception exception) { error = errorMessage(exception); }
            final String result = error;
            final File completed = shared;
            runOnUiThread(() -> {
                setBusy(false);
                if (result == null && completed != null) showShareChooser(completed);
                else showError(result == null ? "Could not prepare the PDF" : result);
            });
        });
    }

    private void showShareChooser(File pdf) {
        try {
            Uri sharedUri = FileProvider.getUriForFile(
                this, getPackageName() + ".fileprovider", pdf);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("application/pdf");
            send.putExtra(Intent.EXTRA_STREAM, sharedUri);
            send.setClipData(ClipData.newUri(getContentResolver(), "PDF", sharedUri));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "Share PDF with"));
        } catch (Exception error) { showError(errorMessage(error)); }
    }

    /**
     * Write actual PDF page content without rendering pages as bitmaps.
     * Original content is copied byte-for-byte when the selection is unchanged.
     */
    private void writeSelection(Uri source, OutputStream destination, List<Integer> selection,
                                int totalPages) throws Exception {
        if (selection.isEmpty()) throw new Exception("Select at least one page");
        boolean unchanged = isOriginalSelection(selection, totalPages);
        try (InputStream input = new BufferedInputStream(getContentResolver().openInputStream(source))) {
            if (unchanged) {
                byte[] buffer = new byte[65536];
                int count;
                while ((count = input.read(buffer)) != -1) destination.write(buffer, 0, count);
            } else {
                try (PDDocument original = PDDocument.load(input);
                     PDDocument result = new PDDocument()) {
                    if (original.isEncrypted())
                        throw new IOException("Edited export is unavailable for protected PDFs");
                    for (int originalPage : selection) {
                        if (originalPage < 0 || originalPage >= original.getNumberOfPages())
                            throw new Exception("The source PDF has changed");
                        PDPage sourcePage = original.getPage(originalPage);
                        PDPage imported = result.importPage(sourcePage);
                        // Some PDFs inherit fonts, images, etc. from a parent page node.
                        if (sourcePage.getResources() != null &&
                            !imported.getCOSObject().containsKey(COSName.RESOURCES)) {
                            imported.setResources(sourcePage.getResources());
                        }
                        imported.setRotation(sourcePage.getRotation());
                        imported.setMediaBox(sourcePage.getMediaBox());
                        imported.setCropBox(sourcePage.getCropBox());
                    }
                    result.save(destination);
                }
            }
            destination.flush();
        }
    }

    private boolean isOriginalSelection(List<Integer> selection, int totalPages) {
        if (selection.size() != totalPages) return false;
        for (int i = 0; i < totalPages; i++)
            if (selection.get(i) != i) return false;
        return true;
    }

    private String errorMessage(Exception error) {
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    private void showError(String message) {
        new AlertDialog.Builder(this).setTitle("Could not complete")
            .setMessage(message).setPositiveButton("OK", null).show();
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private boolean validOrder(ArrayList<Integer> order) {
        if (renderer == null || order == null || order.isEmpty()
            || order.size() > renderer.getPageCount()) return false;
        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        for (Integer value : order) {
            if (value == null || value < 0 || value >= renderer.getPageCount()
                || !seen.add(value)) return false;
        }
        return true;
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("chrome_visible", chromeVisible);
        saveActiveSession();
        ArrayList<Bundle> entries = new ArrayList<>();
        for (DocumentSession session : documents) {
            Bundle item = new Bundle();
            item.putString("uri", session.uri.toString());
            item.putString("name", session.name);
            item.putIntegerArrayList("order", new ArrayList<>(session.order));
            item.putInt("page", session.page);
            item.putFloat("progress", session.progress);
            item.putIntegerArrayList("bookmarks", new ArrayList<>(session.bookmarks));
            entries.add(item);
        }
        state.putParcelableArrayList("open_documents", entries);
        state.putInt("active_document", activeDocument);
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
    }

    @Override protected void onStop() {
        saveActiveSession();
        uiHandler.removeCallbacks(saveLibraryRunnable);
        persistLibrary();
        super.onStop();
    }

    @Override protected void onDestroy() {
        uiHandler.removeCallbacks(saveLibraryRunnable);
        cancelRequestedDocumentSwitch();
        dismissDragPreview(false);
        documentWorker.shutdownNow();
        dismissSearch();
        indexWorker.shutdownNow();
        chapterWorker.shutdownNow();
        if (editOverlay != null) {
            editOverlay.animate().cancel();
            host.removeView(editOverlay);
            editOverlay = null;
        }
        if (wheelOverlay != null) {
            wheelOverlay.animate().cancel();
            host.removeView(wheelOverlay);
            wheelOverlay = null;
            pickerWheel = null;
        }
        closeDocument();
        if (pdfPages != null) pdfPages.dispose();
        background.shutdown();
        super.onDestroy();
    }
}
