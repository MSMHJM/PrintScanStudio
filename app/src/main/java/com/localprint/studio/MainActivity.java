package com.localprint.studio;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Network;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.print.PrintAttributes;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class MainActivity extends Activity {
    private static final int OPEN_PRINT = 101;
    private static final int SAVE_SCAN = 102;
    private static final int MATCH = LinearLayout.LayoutParams.MATCH_PARENT;
    private static final int WRAP = LinearLayout.LayoutParams.WRAP_CONTENT;
    private static final int PAGE_DEVICE = 0;
    private static final int PAGE_PRINT = 1;
    private static final int PAGE_SCAN = 2;
    private static final int SPLIT_MIN_WIDTH_DP = 600;
    private static final int MAX_COPIES = 999;
    private static final int[] PRINT_DPI = {150, 300, 600};
    private static final PrintAttributes.MediaSize[] MEDIA = {
            PrintAttributes.MediaSize.ISO_A4, PrintAttributes.MediaSize.NA_LETTER,
            PrintAttributes.MediaSize.ISO_A5, PrintAttributes.MediaSize.NA_INDEX_4X6,
            PrintAttributes.MediaSize.ISO_A4,
            new PrintAttributes.MediaSize("PHOTO_5X7", "7 寸相纸", 5000, 7000)
    };

    private static final PrintMedia[] PRINT_MEDIA = {
            PrintMedia.A4, PrintMedia.LETTER, PrintMedia.A5,
            PrintMedia.PHOTO_4X6, PrintMedia.A4_PHOTO, PrintMedia.PHOTO_5X7
    };
    private static final int[] LEGACY_PAPER_POSITIONS = {0, 0, 1, 1, 2, 3, 4, 4, 5};

    private final ExecutorService printWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService scanWorker = Executors.newSingleThreadExecutor();
    private static final int RECONNECT_PARALLELISM = 3;
    private static final int PROBES_PER_DEVICE = 3;
    private final ExecutorService connectionWorkers = Executors.newFixedThreadPool(RECONNECT_PARALLELISM * PROBES_PER_DEVICE);
    private final List<Future<?>> probeTasks = new ArrayList<>();
    private DeviceHistory history;
    private List<DeviceTarget> savedDevices = Collections.emptyList();
    private List<DeviceAttempt> reconnectBatch = Collections.emptyList();
    private int reconnectCursor;
    private int reconnectDestination = PAGE_DEVICE;
    private DeviceTarget restoreTarget;
    private int connectionGeneration;
    private boolean reconnecting;
    private boolean reconnectOnStart = true;
    private boolean automaticDiscovery;
    private boolean resumeAutomaticDiscovery;
    private LinearLayout savedDeviceList;
    private LinearLayout discoveredSection;
    private boolean searched;
    private final LinkedHashMap<String, DeviceTarget> discovered = new LinkedHashMap<>();
    private final LinkedHashMap<String, Network> discoveredNetworks = new LinkedHashMap<>();
    private LinearLayout connectionRecovery;
    private TextView recoveryDetails;
    private DeviceTarget lastAttemptedTarget;
    private String connectionReport;
    private PrinterTls printerTls;
    private Button certificateButton;
    private boolean readingCertificate;
    private DeviceAttempt diagnosticAttempt;
    private String activeEpsonModel;
    private boolean activeEpsonPrint;
    private Network activePrinterNetwork;
    private IppDirectPrint.Capabilities activeIppCapabilities;
    private EpsonDirectScan activeEpsonScanner;
    private StudioPalette palette;
    private int currentPage = PAGE_DEVICE;
    private ScannerDiscovery scanDiscovery;
    private LanPrinterDiscovery printerDiscovery;
    private ScrollView deviceScroll;
    private LinearLayout devicePanel;
    private LinearLayout deviceList;
    private Button deviceTab;
    private TextView connectedStrip;
    private TextView deviceState;
    private TextView deviceDetails;
    private LinearLayout savedSection;
    private LinearLayout printEmpty;
    private LinearLayout printFooter;
    private LinearLayout workspace;
    private LinearLayout mainPane;
    private LinearLayout tabletPreviewPane;
    private LinearLayout tabletPreviewSlot;
    private LinearLayout inlinePreviewSlot;
    private LinearLayout previewContent;
    private FrameLayout previewStage;
    private View splitDivider;
    private TextView tabletFileName;
    private TextView previewPlaceholder;
    private Button closePreviewButton;
    private LinearLayout rotateActions;
    private Button rotateLeftButton;
    private Button rotateRightButton;
    private boolean splitPreview;
    private LinearLayout navigation;
    private Button printShortcut;
    private Button scanShortcut;
    private TextView deviceSummary;
    private TextView discoveryStatus;
    private TextView connectionStatus;
    private Button discoverButton;
    private Button connectButton;
    private Button disconnectButton;
    private final List<Button> printerSettingsButtons = new ArrayList<>();
    private ProgressBar connectionProgress;
    private DeviceTarget connectedTarget;
    private IppPrinterProbe.Result activePrinter;
    private HpDeviceProbe.Result activeHpDevice;
    private LedmDeviceProbe.Result activeLedmDevice;
    private String connectedName;
    private int discoveryGeneration;
    private boolean discovering;
    private boolean connecting;
    private final RectF crop = new RectF(0, 0, 1, 1);
    private List<Integer> scanDpis = Collections.emptyList();

    private LinearLayout printPanel;
    private LinearLayout scanPanel;
    private ScrollView printScroll;
    private ScrollView scanScroll;
    private Button printTab;
    private Button scanTab;
    private PrintEngine engine;
    private PrintEngine.Source source;
    private Uri printUri;
    private Button openPrintButton;
    private Button printButton;
    private CancellationSignal directPrintCancellation;
    private TextView printDeviceStatus;
    private EditText printCopies;
    private Button cropButton;
    private Button resetCropButton;
    private Button externalButton;
    private TextView fileLabel;
    private TextView printStatus;
    private TextView pageLabel;
    private TextView cropLabel;
    private PagePreview preview;
    private Spinner paper;
    private Spinner dpi;
    private Spinner mode;
    private EditText pages;
    private LinearLayout printOptions;
    private ProgressBar printProgress;
    private int previewToken;
    private int previewQuarterTurns;
    private boolean printBusy;
    private boolean choosingCrop;

    private Spinner scanResolution;
    private TextView scanStatus;
    private TextView scanDeviceLabel;
    private Button scanButton;
    private ProgressBar scanProgress;
    private LinearLayout scanResultPanel;
    private ImageView scanPreview;
    private Button imageSaveButton;
    private EsclClient activeScanner;
    private File scanFile;
    private String imageMime;
    private File pendingOutput;
    private boolean scanBusy;

    @Override protected void onCreate(Bundle state) {
        String appearance = getPreferences(MODE_PRIVATE).getString("appearance", "light");
        boolean dark = "dark".equals(appearance) || ("system".equals(appearance)
                && (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES);
        palette = StudioPalette.of(dark);
        setTheme(dark ? R.style.StudioThemeDark : R.style.StudioTheme);
        super.onCreate(state);
        printerTls = new PrinterTls(this);
        engine = new PrintEngine(this);
        scanDiscovery = new ScannerDiscovery(this);
        printerDiscovery = new LanPrinterDiscovery(this);
        history = new DeviceHistory(getPreferences(MODE_PRIVATE));
        savedDevices = history.load();
        makeUi();
        if (state != null) {
            int legacyPaper = state.getInt("paper", 0);
            int defaultPaper = legacyPaper >= 0 && legacyPaper < LEGACY_PAPER_POSITIONS.length
                    ? LEGACY_PAPER_POSITIONS[legacyPaper] : 0;
            int savedPaper = state.getInt("portraitPaper", defaultPaper);
            paper.setSelection(Math.max(0, Math.min(MEDIA.length - 1, savedPaper)));
            dpi.setSelection(state.getInt("dpi", 1));
            mode.setSelection(state.getInt("color", 0));
            printCopies.setText(state.getString("copyCountText", Integer.toString(state.getInt("copies", 0) + 1)));
            pages.setText(state.getString("pages", ""));
            String restored = state.getString("printUri");
            if (restored != null) {
                loadPrintFile(Uri.parse(restored), state.getInt("previewPage", 0),
                        state.getParcelable("previewCrop"), state.getInt("previewQuarterTurns", 0));
            }
            String image = state.getString("scanFile");
            String mime = state.getString("imageMime");
            if (image != null && ("image/jpeg".equals(mime) || "image/png".equals(mime))) {
                File cached = new File(getCacheDir(), image);
                if (cached.isFile()) restoreScan(cached, mime);
            }
            String output = state.getString("pendingOutput");
            if (output != null && output.equals(image)) pendingOutput = new File(getCacheDir(), output);
            String[] target = state.getStringArray("connectedTarget");
            if (target != null && target.length == 4 && target[1] != null) {
                restoreTarget = new DeviceTarget(target[0], target[1], target[2], target[3]);
                reconnectDestination = state.getInt("activePage", PAGE_DEVICE);
            }
            if (state.getInt("activePage", PAGE_DEVICE) == PAGE_PRINT) showPage(PAGE_PRINT);
        }
    }

    private void makeUi() {
        workspace = new LinearLayout(this);
        workspace.setOrientation(LinearLayout.HORIZONTAL);
        workspace.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        workspace.setBackgroundColor(palette.bg);
        workspace.setFocusableInTouchMode(true);
        workspace.setOnApplyWindowInsetsListener((view, insets) -> {
            int left;
            int top;
            int right;
            int bottom;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets system = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                int ime = insets.getInsets(WindowInsets.Type.ime()).bottom;
                left = system.left;
                top = system.top;
                right = system.right;
                bottom = Math.max(system.bottom, ime);
                navigation.setVisibility(ime > system.bottom ? View.GONE : View.VISIBLE);
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
            }
            view.setPadding(left, top, right, bottom);
            layoutWorkspace();
            return insets;
        });
        workspace.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (right - left != oldRight - oldLeft) view.post(this::layoutWorkspace);
        });

        mainPane = column();
        mainPane.setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        LinearLayout shell = mainPane;
        workspace.addView(shell, new LinearLayout.LayoutParams(0, MATCH, 1));
        splitDivider = new View(this);
        splitDivider.setBackgroundColor(palette.edge);
        splitDivider.setVisibility(View.GONE);
        workspace.addView(splitDivider, new LinearLayout.LayoutParams(dp(1), MATCH));
        buildTabletPreview();

        LinearLayout header = row();
        header.setPadding(dp(2), dp(6), 0, dp(5));
        LinearLayout.LayoutParams mark = new LinearLayout.LayoutParams(dp(38), dp(38));
        mark.rightMargin = dp(10);
        header.addView(iconTile(R.drawable.ic_nav_device, palette.accent, palette.tint, 20), mark);
        TextView brand = label("印扫工作台", 20, palette.ink, true);
        brand.setSingleLine(true);
        brand.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(brand, new LinearLayout.LayoutParams(0, WRAP, 1));
        header.addView(button("外观", false, v -> chooseAppearance()),
                new LinearLayout.LayoutParams(WRAP, dp(48)));
        header.addView(iconButton(R.drawable.ic_action_help, "连接帮助", v -> help()),
                new LinearLayout.LayoutParams(dp(48), dp(48)));
        shell.addView(header, new LinearLayout.LayoutParams(MATCH, WRAP));

        connectedStrip = label("", 13, palette.muted, false);
        connectedStrip.setSingleLine(true);
        connectedStrip.setEllipsize(TextUtils.TruncateAt.END);
        connectedStrip.setPadding(dp(12), dp(7), dp(12), dp(7));
        connectedStrip.setBackground(background(palette.tint, 10, 0));
        connectedStrip.setOnClickListener(v -> showPage(PAGE_DEVICE));
        add(shell, connectedStrip, 3);

        deviceScroll = new ScrollView(this);
        printScroll = new ScrollView(this);
        scanScroll = new ScrollView(this);
        devicePanel = column();
        printPanel = column();
        scanPanel = column();
        configureScroll(shell, deviceScroll, devicePanel);
        configureScroll(shell, printScroll, printPanel);
        configureScroll(shell, scanScroll, scanPanel);
        buildDeviceUi();
        buildPrintUi();
        buildScanUi();

        printFooter = column();
        printFooter.setPadding(dp(2), dp(5), dp(2), dp(6));
        printButton = button("直接打印", true, v -> startPrint());
        putIcon(printButton, R.drawable.ic_nav_device, palette.primaryText);
        add(printFooter, printButton, 0);
        printFooter.setVisibility(View.GONE);
        add(shell, printFooter, 0);

        navigation = row();
        navigation.setPadding(dp(4), dp(4), dp(4), dp(4));
        navigation.setBackground(background(palette.surface, 16, palette.edge));
        deviceTab = navButton("设备", R.drawable.ic_nav_device, PAGE_DEVICE);
        printTab = navButton("打印", R.drawable.ic_nav_print, PAGE_PRINT);
        scanTab = navButton("扫描", R.drawable.ic_nav_scan, PAGE_SCAN);
        equal(navigation, deviceTab, printTab, scanTab);
        LinearLayout.LayoutParams nav = new LinearLayout.LayoutParams(MATCH, WRAP);
        nav.topMargin = dp(5);
        nav.bottomMargin = dp(5);
        shell.addView(navigation, nav);

        setContentView(workspace);
        refreshDeviceControls();
        refreshPrintControls();
        showPage(PAGE_DEVICE);
    }

    private void buildTabletPreview() {
        tabletPreviewPane = column();
        tabletPreviewPane.setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        tabletPreviewPane.setBackgroundColor(palette.surface);
        tabletPreviewPane.setPadding(dp(16), dp(8), dp(16), dp(10));
        tabletPreviewPane.setVisibility(View.GONE);

        LinearLayout header = row();
        LinearLayout info = column();
        info.setPadding(dp(2), 0, dp(8), 0);
        info.addView(sectionTitle("文件预览"));
        tabletFileName = label("", 13, palette.muted, false);
        tabletFileName.setSingleLine(true);
        tabletFileName.setEllipsize(TextUtils.TruncateAt.END);
        add(info, tabletFileName, 3);
        header.addView(info, new LinearLayout.LayoutParams(0, WRAP, 1));
        closePreviewButton = button("关闭", false, v -> closePrintFile());
        closePreviewButton.setContentDescription("关闭当前文件预览");
        header.addView(closePreviewButton, new LinearLayout.LayoutParams(WRAP, dp(48)));
        add(tabletPreviewPane, header, 0);

        tabletPreviewSlot = column();
        LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(MATCH, 0, 1);
        slot.topMargin = dp(10);
        tabletPreviewPane.addView(tabletPreviewSlot, slot);
        workspace.addView(tabletPreviewPane, new LinearLayout.LayoutParams(0, MATCH, 1));
    }

    private int availableWidth() {
        return workspace.getWidth() == 0 ? dp(getResources().getConfiguration().screenWidthDp)
                : workspace.getWidth() - workspace.getPaddingLeft() - workspace.getPaddingRight();
    }

    private void layoutWorkspace() {
        int width = availableWidth();
        boolean showSplit = currentPage == PAGE_PRINT && printUri != null && width >= dp(SPLIT_MIN_WIDTH_DP);
        int side = showSplit ? dp(16) : Math.max(dp(16), (width - dp(640)) / 2);
        if (mainPane.getPaddingLeft() != side) mainPane.setPadding(side, 0, side, 0);
        if (splitPreview == showSplit) return;

        splitPreview = showSplit;
        LinearLayout from = showSplit ? inlinePreviewSlot : tabletPreviewSlot;
        LinearLayout to = showSplit ? tabletPreviewSlot : inlinePreviewSlot;
        from.removeView(previewContent);
        to.addView(previewContent, new LinearLayout.LayoutParams(MATCH, showSplit ? MATCH : WRAP));
        previewStage.setLayoutParams(previewStageLayout(showSplit));
        tabletPreviewPane.setVisibility(showSplit ? View.VISIBLE : View.GONE);
        splitDivider.setVisibility(showSplit ? View.VISIBLE : View.GONE);
        inlinePreviewSlot.setVisibility(!showSplit && source != null ? View.VISIBLE : View.GONE);
    }

    private LinearLayout.LayoutParams previewStageLayout(boolean split) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(MATCH, split ? 0 : previewHeight(), split ? 1 : 0);
        layout.topMargin = dp(7);
        return layout;
    }

    private int previewHeight() {
        int screenHeight = getResources().getDisplayMetrics().heightPixels;
        return Math.max(dp(280), Math.min(dp(520), screenHeight / 2));
    }

    private void configureScroll(LinearLayout shell, ScrollView scroll, LinearLayout panel) {
        panel.setPadding(dp(1), dp(5), dp(1), dp(15));
        scroll.addView(panel, new ScrollView.LayoutParams(MATCH, WRAP));
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        addWeightedScroll(shell, scroll);
    }

    private void buildDeviceUi() {
        LinearLayout heading = row();
        heading.addView(pageHeading("设备", "连接打印机或一体机"), new LinearLayout.LayoutParams(0, WRAP, 1));
        heading.addView(printerSettingsButton(true), new LinearLayout.LayoutParams(WRAP, WRAP));
        add(devicePanel, heading, 4);
        LinearLayout current = column();
        current.setPadding(dp(18), dp(17), dp(18), dp(16));
        GradientDrawable hero = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{palette.heroStart, palette.heroEnd});
        hero.setCornerRadius(dp(24));
        current.setBackground(hero);
        LinearLayout top = row();
        top.addView(iconTile(R.drawable.ic_nav_device, palette.heroText, palette.heroTint, 25),
                new LinearLayout.LayoutParams(dp(46), dp(46)));
        View space = new View(this);
        top.addView(space, new LinearLayout.LayoutParams(0, 1, 1));
        deviceState = label("", 12, palette.heroText, true);
        deviceState.setPadding(dp(11), dp(5), dp(11), dp(5));
        deviceState.setBackground(background(palette.heroTint, 18, 0));
        top.addView(deviceState, new LinearLayout.LayoutParams(WRAP, WRAP));
        add(current, top, 0);
        deviceSummary = label("尚未连接", 24, palette.heroText, true);
        deviceSummary.setMaxLines(2);
        deviceSummary.setEllipsize(TextUtils.TruncateAt.END);
        deviceSummary.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(current, deviceSummary, 12);
        deviceDetails = label("", 13, palette.heroMuted, false);
        add(current, deviceDetails, 4);
        connectionStatus = label("", 13, palette.heroMuted, false);
        connectionStatus.setVisibility(View.GONE);
        connectionStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(current, connectionStatus, 7);
        connectionProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        connectionProgress.setIndeterminate(true);
        connectionProgress.setIndeterminateTintList(ColorStateList.valueOf(palette.heroText));
        connectionProgress.setVisibility(View.GONE);
        add(current, connectionProgress, 7);
        disconnectButton = button("断开", false, v -> disconnect());
        add(current, disconnectButton, 8);
        add(devicePanel, current, 12);

        connectionRecovery = card("连接诊断");
        recoveryDetails = label("", 13, palette.muted, false);
        add(connectionRecovery, recoveryDetails, 8);
        Button openDevice = button("查看打印机管理页", false, v -> openAttemptedDevice());
        add(connectionRecovery, openDevice, 10);
        Button copyReport = button("复制连接诊断", false, v -> copyConnectionReport());
        add(connectionRecovery, copyReport, 6);
        certificateButton = button("核对打印机证书", false, v -> selectCertificateAddress());
        certificateButton.setVisibility(View.GONE);
        add(connectionRecovery, certificateButton, 6);
        connectionRecovery.setVisibility(View.GONE);
        add(devicePanel, connectionRecovery, 12);

        LinearLayout actions = row();
        discoverButton = button("搜索设备", true, v -> discover());
        putIcon(discoverButton, R.drawable.ic_action_search, palette.primaryText);
        connectButton = button("手动添加", false, v -> connectManual());
        putIcon(connectButton, R.drawable.ic_action_ip, palette.accent);
        equal(actions, discoverButton, connectButton);
        add(devicePanel, actions, 12);

        LinearLayout shortcuts = row();
        printShortcut = button("打印文件", false, v -> showPage(PAGE_PRINT));
        putIcon(printShortcut, R.drawable.ic_nav_print, palette.accent);
        scanShortcut = button("平板扫描", false, v -> showPage(PAGE_SCAN));
        putIcon(scanShortcut, R.drawable.ic_nav_scan, palette.accent);
        equal(shortcuts, printShortcut, scanShortcut);
        add(devicePanel, shortcuts, 7);

        savedSection = column();
        add(savedSection, sectionTitle("已保存设备"), 0);
        savedDeviceList = card(null);
        savedDeviceList.setPadding(0, 0, 0, 0);
        add(savedSection, savedDeviceList, 8);
        add(devicePanel, savedSection, 22);

        discoveredSection = column();
        add(discoveredSection, sectionTitle("局域网设备"), 0);
        discoveryStatus = label("", 13, palette.muted, false);
        discoveryStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(discoveredSection, discoveryStatus, 6);
        deviceList = card(null);
        deviceList.setPadding(0, 0, 0, 0);
        add(discoveredSection, deviceList, 8);
        add(devicePanel, discoveredSection, 22);
        renderSavedDevices();
        renderDevices();
    }

    private void buildPrintUi() {
        add(printPanel, pageHeading("打印文件", "直接将文件发送到已连接打印机"), 4);
        LinearLayout service = card("直连设备");
        printDeviceStatus = label("请在设备页连接打印机。", 13, palette.muted, false);
        add(service, printDeviceStatus, 6);
        LinearLayout deviceActions = row();
        equal(deviceActions, button("选择打印机", false, v -> showPage(PAGE_DEVICE)), printerSettingsButton(false));
        add(service, deviceActions, 9);
        add(printPanel, service, 10);
        LinearLayout fileCard = card(null);
        printEmpty = column();
        printEmpty.setGravity(Gravity.CENTER_HORIZONTAL);
        printEmpty.setPadding(dp(10), dp(24), dp(10), dp(19));
        printEmpty.addView(iconTile(R.drawable.ic_action_file, palette.accent, palette.tint, 29),
                new LinearLayout.LayoutParams(dp(62), dp(62)));
        TextView emptyTitle = label("选择要打印的文件", 18, palette.ink, true);
        emptyTitle.setGravity(Gravity.CENTER);
        add(printEmpty, emptyTitle, 12);
        TextView types = label("PDF、图片、Word、Excel、PowerPoint 和文本", 13, palette.muted, false);
        types.setGravity(Gravity.CENTER);
        add(printEmpty, types, 6);
        add(fileCard, printEmpty, 0);

        fileLabel = label("", 15, palette.ink, true);
        fileLabel.setMaxLines(2);
        fileLabel.setEllipsize(TextUtils.TruncateAt.END);
        add(fileCard, fileLabel, 1);
        openPrintButton = button("选择文件", true, v -> choosePrintFile());
        putIcon(openPrintButton, R.drawable.ic_action_file, palette.primaryText);
        externalButton = button("其他应用打开", false, v -> openExternal());
        externalButton.setVisibility(View.GONE);
        LinearLayout printFileActions = row();
        equal(printFileActions, openPrintButton, externalButton);
        add(fileCard, printFileActions, 4);
        printProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        printProgress.setIndeterminate(true);
        printProgress.setVisibility(View.GONE);
        add(fileCard, printProgress, 7);
        printStatus = label("", 13, palette.muted, false);
        printStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        printStatus.setVisibility(View.GONE);
        add(fileCard, printStatus, 8);
        inlinePreviewSlot = column();
        inlinePreviewSlot.setVisibility(View.GONE);
        add(fileCard, inlinePreviewSlot, 12);
        previewContent = column();
        inlinePreviewSlot.addView(previewContent, new LinearLayout.LayoutParams(MATCH, WRAP));
        rotateLeftButton = button("向左旋转", false, v -> rotatePreview(-1));
        rotateLeftButton.setContentDescription("向左旋转 90 度");
        rotateRightButton = button("向右旋转", false, v -> rotatePreview(1));
        rotateRightButton.setContentDescription("向右旋转 90 度");
        rotateActions = row();
        equal(rotateActions, rotateLeftButton, rotateRightButton);
        add(previewContent, rotateActions, 0);
        previewStage = new FrameLayout(this);
        previewStage.setBackground(background(palette.bg, 12, palette.edge));
        previewContent.addView(previewStage, previewStageLayout(false));
        preview = new PagePreview(this, palette, printWorker, this::updateCrop);
        previewStage.addView(preview, new FrameLayout.LayoutParams(MATCH, MATCH));
        previewPlaceholder = label("", 14, palette.muted, false);
        previewPlaceholder.setGravity(Gravity.CENTER);
        previewPlaceholder.setPadding(dp(16), dp(10), dp(16), dp(10));
        previewPlaceholder.setVisibility(View.GONE);
        previewStage.addView(previewPlaceholder, new FrameLayout.LayoutParams(MATCH, MATCH));

        pageLabel = label("", 13, palette.ink, true);
        pageLabel.setGravity(Gravity.CENTER);
        add(previewContent, pageLabel, 6);
        add(printPanel, fileCard, 12);

        printOptions = card("纸张与输出");
        paper = spinner(new String[]{"A4", "Letter", "A5", "4 × 6 英寸相纸", "A4 相纸", "7 寸相纸（5 × 7 英寸）"});
        dpi = spinner(new String[]{"150 DPI", "300 DPI", "600 DPI"});
        dpi.setSelection(1);
        mode = spinner(new String[]{"彩色", "灰度"});
        LinearLayout printSelectors = row();
        equal(printSelectors, field("纸张（纵向）", paper), field("渲染分辨率", dpi));
        add(printOptions, printSelectors, 12);
        paper.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int index, long id) {
                if (source != null && !printBusy) {
                    resetCrop();
                    refreshPreview();
                }
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });
        mode.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int index, long id) {
                refreshPreview();
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });
        pages = input("全部，或 1,3-5", InputType.TYPE_CLASS_TEXT);
        pages.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(200)});
        LinearLayout second = row();
        equal(second, field("页码范围", pages), field("颜色", mode));
        add(printOptions, second, 12);
        printCopies = input("输入 1–" + MAX_COPIES, InputType.TYPE_CLASS_NUMBER);
        printCopies.setText("1");
        add(printOptions, field("份数", printCopies), 10);
        add(printOptions, divider(), 15);
        add(printOptions, label("打印区域", 15, palette.ink, true), 13);
        cropLabel = label("整页打印。框选区域会应用到所选的每一页。", 13, palette.muted, false);
        add(printOptions, cropLabel, 12);
        cropButton = button("启用区域框选", false, v -> {
            choosingCrop = !choosingCrop;
            preview.setSelecting(choosingCrop);
            cropButton.setText(choosingCrop ? "结束区域框选" : "启用区域框选");
            if (choosingCrop && !splitPreview) revealPreview();
        });
        resetCropButton = button("恢复整页", false, v -> resetCrop());
        LinearLayout cropActions = row();
        equal(cropActions, cropButton, resetCropButton);
        add(printOptions, cropActions, 7);
        add(printOptions, label("当前版本使用单面打印。", 13, palette.muted, false), 10);
        add(printPanel, printOptions, 12);
    }

    private void buildScanUi() {
        add(scanPanel, pageHeading("平板扫描", "预览原稿并保存原始扫描图像"), 4);
        LinearLayout device = card(null);
        LinearLayout sourceRow = row();
        LinearLayout.LayoutParams iconSize = new LinearLayout.LayoutParams(dp(46), dp(46));
        iconSize.rightMargin = dp(12);
        sourceRow.addView(iconTile(R.drawable.ic_nav_scan, palette.accent, palette.tint, 25), iconSize);
        LinearLayout sourceText = column();
        sourceText.addView(label("扫描设置", 17, palette.ink, true));
        scanDeviceLabel = label("", 13, palette.muted, false);
        add(sourceText, scanDeviceLabel, 4);
        sourceRow.addView(sourceText, new LinearLayout.LayoutParams(0, WRAP, 1));
        add(device, sourceRow, 0);
        scanResolution = spinner(new String[]{"连接设备后显示"});
        add(device, field("扫描分辨率", scanResolution), 12);
        scanButton = button("开始扫描", true, v -> startScan());
        putIcon(scanButton, R.drawable.ic_nav_scan, palette.primaryText);
        LinearLayout scanControls = row();
        equal(scanControls, scanButton, printerSettingsButton(false));
        add(device, scanControls, 12);
        scanProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        scanProgress.setIndeterminate(true);
        scanProgress.setVisibility(View.GONE);
        add(device, scanProgress, 7);
        scanStatus = label("", 13, palette.muted, false);
        scanStatus.setVisibility(View.GONE);
        scanStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(device, scanStatus, 7);
        add(scanPanel, device, 12);

        scanResultPanel = card("扫描结果");
        scanPreview = new ImageView(this);
        scanPreview.setContentDescription("扫描结果预览");
        scanPreview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        scanPreview.setBackground(background(palette.bg, 12, palette.edge));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, dp(265));
        lp.topMargin = dp(10);
        scanResultPanel.addView(scanPreview, lp);
        imageSaveButton = button("保存原图", true, v -> saveImage());
        add(scanResultPanel, imageSaveButton, 12);
        scanResultPanel.setVisibility(View.GONE);
        add(scanPanel, scanResultPanel, 12);
        refreshScanControls();
    }

    private void choosePrintFile() {
        Intent action = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(action, OPEN_PRINT);
        } catch (ActivityNotFoundException e) {
            toast("此设备没有可用的文件选择器。");
        }
    }

    private void loadPrintFile(Uri uri, int restoredPage, RectF restoredCrop, int restoredTurns) {
        printUri = uri;
        previewQuarterTurns = Math.floorMod(restoredTurns, 4);
        PrintEngine.Source old = source;
        source = null;
        close(old);
        preview.setDocument(null, 0);
        resetCrop();
        if (restoredCrop != null && !PrintEngine.whole(restoredCrop)) updateCrop(restoredCrop);
        setPrintFilename("正在读取文件…");
        setStatus(printStatus, "", false);
        setPrintBusy(true);
        int token = ++previewToken;
        PrintEngine.Options options = printOptions(false);
        printWorker.execute(() -> {
            String name = fileName(uri);
            PrintEngine.Source opened = null;
            try {
                opened = engine.open(uri, name);
                PrintEngine.PreviewSession document = engine.openPreview(opened, options);
                PrintEngine.Source ready = opened;
                runOnUiThread(() -> {
                    if (isDestroyed() || token != previewToken) {
                        PagePreview.close(document);
                        close(ready);
                        return;
                    }
                    source = ready;
                    setPrintFilename(name);
                    showPreview(document, restoredPage);
                });
            } catch (Exception | OutOfMemoryError error) {
                close(opened);
                runOnUiThread(() -> {
                    if (isDestroyed() || token != previewToken) return;
                    setPrintFilename(name);
                    setPrintBusy(false);
                    setStatus(printStatus, failure(error) + "\n也可用原应用导出 PDF，再回到这里选择 PDF。", true);
                });
            }
        });
    }

    private void setPrintFilename(String name) {
        fileLabel.setText(name);
        tabletFileName.setText(name);
    }

    private void closePrintFile() {
        if (printBusy) return;
        ++previewToken;
        PrintEngine.Source old = source;
        source = null;
        printUri = null;
        previewQuarterTurns = 0;
        if (old != null) printWorker.execute(() -> close(old));
        preview.setDocument(null, 0);
        resetCrop();
        setPrintFilename("");
        setStatus(printStatus, "", false);
        printScroll.scrollTo(0, 0);
        refreshPrintControls();
    }

    private void rotatePreview(int direction) {
        if (printBusy || !preview.hasDocument()) return;
        previewQuarterTurns = Math.floorMod(previewQuarterTurns + direction, 4);
        resetCrop();
        refreshPreview();
    }

    private void refreshPreview() {
        if (source == null || printBusy) return;
        PrintEngine.Source item = source;
        PrintEngine.Options options = printOptions(false);
        int target = preview.currentPage();
        int token = ++previewToken;
        preview.setDocument(null, 0);
        setPrintBusy(true);
        printWorker.execute(() -> {
            try {
                PrintEngine.PreviewSession document = engine.openPreview(item, options);
                runOnUiThread(() -> {
                    if (isDestroyed() || token != previewToken) {
                        PagePreview.close(document);
                        return;
                    }
                    showPreview(document, target);
                });
            } catch (Exception | OutOfMemoryError error) {
                runOnUiThread(() -> {
                    if (isDestroyed() || token != previewToken) return;
                    setPrintBusy(false);
                    setStatus(printStatus, failure(error), true);
                });
            }
        });
    }

    private void showPreview(PrintEngine.PreviewSession document, int index) {
        preview.setDocument(document, index);
        preview.setCrop(crop);
        pageLabel.setText(String.format(Locale.getDefault(), document.pageCount > 1 ? "共 %d 页 · 上下滑动预览" : "共 %d 页",
                document.pageCount));
        setPrintBusy(false);
        setStatus(printStatus, "", false);
    }

    private void revealPreview() {
        android.graphics.Rect visible = new android.graphics.Rect();
        previewStage.getDrawingRect(visible);
        printScroll.offsetDescendantRectToMyCoords(previewStage, visible);
        printScroll.smoothScrollTo(0, visible.top);
    }

    private void updateCrop(RectF selected) {
        crop.set(selected);
        choosingCrop = false;
        preview.setSelecting(false);
        preview.setCrop(crop);
        cropButton.setText("重新框选区域");
        cropLabel.setText("已框选区域。该区域会应用到所选的每一页。" );
    }

    private void resetCrop() {
        crop.set(0, 0, 1, 1);
        choosingCrop = false;
        preview.setSelecting(false);
        preview.setCrop(crop);
        cropButton.setText("启用区域框选");
        cropLabel.setText("整页打印。框选区域会应用到所选的每一页。");
    }

    private PrintEngine.Options printOptions(boolean includeSelection) {
        PrintEngine.Options options = new PrintEngine.Options();
        options.mediaSize = MEDIA[Math.max(0, paper.getSelectedItemPosition())];
        options.dpi = PRINT_DPI[Math.max(0, dpi.getSelectedItemPosition())];
        options.color = mode.getSelectedItemPosition() != 1;
        options.quarterTurns = previewQuarterTurns;
        if (includeSelection) {
            options.crop = new RectF(crop);
            options.pageSelection = pages.getText().toString().trim();
        }
        return options;
    }

    private boolean canDirectPrint() {
        return connectedTarget != null && (activeEpsonPrint || activeIppCapabilities != null
                && activeIppCapabilities.canPrint());
    }

    private boolean canDirectScan() {
        return activeScanner != null || activeEpsonScanner != null;
    }

    private void startPrint() {
        if (source == null || printBusy) return;
        if (!canDirectPrint()) {
            toast("请连接支持应用内打印的设备。");
            showPage(PAGE_DEVICE);
            return;
        }
        PrintEngine.Options options = printOptions(true);
        int paperIndex = Math.max(0, paper.getSelectedItemPosition());
        PrintMedia media = PRINT_MEDIA[paperIndex];
        int copies;
        try { copies = Integer.parseInt(printCopies.getText().toString().trim()); }
        catch (NumberFormatException invalid) { copies = 0; }
        if (copies < 1 || copies > MAX_COPIES) {
            printCopies.setError("请输入 1–" + MAX_COPIES + " 之间的整数");
            printCopies.requestFocus();
            printCopies.requestRectangleOnScreen(new android.graphics.Rect(0, 0,
                    printCopies.getWidth(), printCopies.getHeight()));
            return;
        }
        printCopies.setError(null);
        int confirmedCopies = copies;
        boolean epson = activeEpsonPrint;
        IppDirectPrint.Plan plan = null;
        if (epson) {
            if (!EpsonDirectPrint.supports(media)) {
                toast("此打印机的直连模式不支持所选纸张，请修改纸张。");
                return;
            }
        } else {
            try {
                plan = activeIppCapabilities.plan(media, options.dpi, options.color, copies);
            } catch (IOException unsupported) {
                setStatus(printStatus, failure(unsupported), true);
                toast(failure(unsupported));
                return;
            }
        }
        int outputDpi = epson ? EpsonDirectPrint.DPI : plan.dpi;
        String format = epson ? "ESC/P-R" : plan.format.label;
        String note = connectedName + "\n" + paper.getItemAtPosition(paperIndex) + " · " + copies + " 份\n"
                + format + " · " + outputDpi + " DPI";
        if (options.color && !epson && !plan.color) note += "\n设备将以灰度输出。";
        IppDirectPrint.Plan confirmedPlan = plan;
        DeviceTarget target = connectedTarget;
        new AlertDialog.Builder(this).setTitle("确认打印").setMessage(note)
                .setNegativeButton("取消", null)
                .setPositiveButton("开始打印", (dialog, which) -> {
                    if (target == connectedTarget) sendPrintJob(options, media, confirmedCopies, confirmedPlan);
                }).show();
    }

    private void sendPrintJob(PrintEngine.Options options, PrintMedia media, int copies, IppDirectPrint.Plan confirmedPlan) {
        if (source == null || printBusy || !canDirectPrint()) return;
        PrintEngine.Source item = source;
        String host = connectedTarget.host;
        String endpoint = activePrinter == null ? null : activePrinter.endpoint;
        Network network = activePrinterNetwork;
        CancellationSignal signal = new CancellationSignal();
        directPrintCancellation = signal;
        setStatus(printStatus, "正在准备打印页面…", false);
        setPrintBusy(true);
        printWorker.execute(() -> {
            File document = null;
            try {
                IppDirectPrint driver = confirmedPlan == null ? null
                        : new IppDirectPrint(endpoint, url -> printerTls.open(url, network));
                IppDirectPrint.Plan plan = null;
                if (driver != null) {
                    IppDirectPrint.Capabilities available = driver.getCapabilities(signal::isCanceled);
                    runOnUiThread(() -> {
                        if (!isDestroyed() && directPrintCancellation == signal) activeIppCapabilities = available;
                    });
                    plan = available.plan(media, options.dpi, options.color, copies);
                    if (!plan.sameOutput(confirmedPlan)) throw new IOException("打印机能力已变化，请重新确认打印设置。");
                    options.color = plan.color;
                    options.dpi = plan.dpi;
                } else {
                    options.dpi = EpsonDirectPrint.DPI;
                }
                document = File.createTempFile("direct-print-", ".job", getCacheDir());
                int pageTotal;
                try (OutputStream out = new PrintSpoolOutput(new java.io.BufferedOutputStream(Files.newOutputStream(document.toPath())))) {
                    pageTotal = encodePrintJob(item, options, media, copies, plan, out, signal);
                }
                signal.throwIfCanceled();
                runOnUiThread(() -> {
                    if (!isDestroyed() && directPrintCancellation == signal) {
                        setStatus(printStatus, "正在把页面发给打印机…", false);
                    }
                });
                String outcome;
                if (driver == null) {
                    EpsonDirectPrint.send(document, () -> PrinterNetworkRoutes.connectSocket(network, host, 9100, 4_000), signal);
                    outcome = "已发送 " + pageTotal + " 页，" + copies + " 份。请查看打印机出纸情况。";
                } else {
                    IppDirectPrint.Job job = driver.submit(document, item.displayName, plan, signal::isCanceled);
                    outcome = job.id > 0 ? "打印机已接受任务，编号 " + job.id + "。" : "打印机已接受任务。";
                    if (job.status == 1 || job.status == 2) outcome += " 设备调整了部分任务设置。";
                }
                String message = outcome;
                runOnUiThread(() -> finishDirectPrint(signal, message, false));
            } catch (IppDirectPrint.SubmissionUncertainException uncertain) {
                runOnUiThread(() -> finishDirectPrint(signal, failure(uncertain), true));
            } catch (Exception | OutOfMemoryError error) {
                runOnUiThread(() -> finishDirectPrint(signal, "打印未完成。" + failure(error), true));
            } finally {
                delete(document);
            }
        });
    }

    private int encodePrintJob(PrintEngine.Source item, PrintEngine.Options options, PrintMedia media, int copies,
                               IppDirectPrint.Plan plan, OutputStream out, CancellationSignal signal) throws IOException {
        if (plan == null) {
            return engine.writeRaster(item, options, media, 64, copies, signal,
                    count -> new EpsonDirectPrint(out, media, options.color, count));
        }
        switch (plan.format) {
            case PDF:
                return engine.writePreparedPdf(item, options, out, plan.repetitions, signal);
            case PCLM:
                return engine.writeRaster(item, options, media, plan.stripRows, plan.repetitions, signal,
                        count -> new PclmOutput(out, media, plan.dpi, plan.stripRows, plan.color, count));
            default:
                return engine.writeRaster(item, options, media, 64, plan.repetitions, signal,
                        count -> new RasterOutput(out, media, plan.dpi, plan.pixels,
                                plan.format == IppDirectPrint.Format.URF, count));
        }
    }

    private static final class PrintSpoolOutput extends FilterOutputStream {
        private long written;

        PrintSpoolOutput(OutputStream out) { super(out); }

        @Override public void write(int value) throws IOException {
            reserve(1);
            out.write(value);
        }

        @Override public void write(byte[] bytes, int offset, int count) throws IOException {
            reserve(count);
            out.write(bytes, offset, count);
        }

        private void reserve(int count) throws IOException {
            if (written + count > IppDirectPrint.MAX_DOCUMENT_BYTES) {
                throw new IOException("生成的打印文件超过 256 MB，请减少页数或降低分辨率。");
            }
            written += count;
        }
    }

    private void finishDirectPrint(CancellationSignal signal, String message, boolean failed) {
        if (directPrintCancellation != signal) return;
        directPrintCancellation = null;
        if (isDestroyed() || isFinishing()) return;
        setPrintBusy(false);
        setStatus(printStatus, message, failed);
        toast(message);
    }

    private void openExternal() {
        if (printUri == null) return;
        String mime = getContentResolver().getType(printUri);
        Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(printUri, mime == null ? "*/*" : mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(view, "选择可打开此文件的应用"));
        } catch (ActivityNotFoundException error) {
            toast("找不到能打开此格式的应用。");
        }
    }

    private void setPrintBusy(boolean busy) {
        printBusy = busy;
        refreshPrintControls();
        refreshDeviceControls();
    }

    private void refreshPrintControls() {
        boolean loaded = source != null;
        boolean chosen = printUri != null;
        printEmpty.setVisibility(chosen ? View.GONE : View.VISIBLE);
        fileLabel.setVisibility(chosen ? View.VISIBLE : View.GONE);
        openPrintButton.setText(chosen ? "更换文件" : "选择文件");
        openPrintButton.setEnabled(!printBusy);
        printFooter.setVisibility(loaded && currentPage == PAGE_PRINT ? View.VISIBLE : View.GONE);
        externalButton.setVisibility(printUri == null ? View.GONE : View.VISIBLE);
        externalButton.setEnabled(!printBusy);
        printProgress.setVisibility(printBusy ? View.VISIBLE : View.GONE);
        boolean canPreview = preview.hasDocument();
        preview.setVisibility(canPreview ? View.VISIBLE : View.INVISIBLE);
        previewPlaceholder.setVisibility(chosen && !canPreview ? View.VISIBLE : View.GONE);
        if (chosen && !canPreview) previewPlaceholder.setText(printBusy ? "正在生成预览…" : "无法预览此文件");
        closePreviewButton.setEnabled(!printBusy);
        printOptions.setVisibility(loaded ? View.VISIBLE : View.GONE);
        layoutWorkspace();
        inlinePreviewSlot.setVisibility(loaded && !splitPreview ? View.VISIBLE : View.GONE);
        pageLabel.setVisibility(canPreview ? View.VISIBLE : View.GONE);
        rotateActions.setVisibility(loaded ? View.VISIBLE : View.GONE);
        rotateLeftButton.setEnabled(canPreview && !printBusy);
        rotateRightButton.setEnabled(canPreview && !printBusy);
        paper.setEnabled(!printBusy);
        dpi.setEnabled(!printBusy);
        mode.setEnabled(!printBusy);
        pages.setEnabled(!printBusy);
        printButton.setEnabled(loaded && !printBusy && !connecting);
        printCopies.setEnabled(!printBusy);
        if (printDeviceStatus != null) {
            String device = canDirectPrint() ? connectedName + " · " + (activeEpsonPrint ? "ESC/P-R"
                    : activeIppCapabilities.formatLabels())
                    : connectedTarget == null ? "请在设备页连接打印机。" : connectedName + " · 尚未确认直连打印能力";
            printDeviceStatus.setText(device);
        }
        cropButton.setEnabled(canPreview && !printBusy);
        resetCropButton.setEnabled(!printBusy);
    }

    private void discover() {
        if (discovering) {
            stopDiscovery();
            refreshDeviceControls();
            renderDevices();
            return;
        }
        if (scanBusy || printBusy || (connecting && !reconnecting)) return;
        if (reconnecting) {
            cancelConnectionChecks();
            setConnectionStatus("");
        }
        startDiscovery(false);
    }

    private void startDiscovery(boolean automatic) {
        if (discovering || isFinishing() || isDestroyed()) return;
        discovered.clear();
        discoveredNetworks.clear();
        searched = true;
        discovering = true;
        automaticDiscovery = automatic;
        int generation = ++discoveryGeneration;
        refreshDeviceControls();
        renderDevices();
        scanDiscovery.start(scanner -> {
            if (!discovering || generation != discoveryGeneration || isDestroyed()) return;
            if (scanner.host != null) addDevice(scanner.name, scanner.host, null, scanner.endpoint, scanner.network);
        });
        printerDiscovery.start(printer -> {
            if (!discovering || generation != discoveryGeneration || isDestroyed()) return;
            addDevice(printer.name, printer.host, printer.endpoint, null, printer.network);
        });
        discoverButton.postDelayed(() -> {
            if (!discovering || generation != discoveryGeneration || isDestroyed()) return;
            stopDiscovery();
            refreshDeviceControls();
            renderDevices();
        }, 8_000);
    }

    private void addDevice(String name, String host, String ipp, String scan, Network network) {
        if (host == null || host.isEmpty()) return;
        String key = host.toLowerCase(Locale.ROOT);
        DeviceTarget old = discovered.get(key);
        if (old == null && discovered.size() >= 40) return;
        if (network != null) discoveredNetworks.put(key, network);
        if (old != null) {
            name = ipp != null ? name : old.name;
            ipp = preferEndpoint(old.ippEndpoint, ipp, "ipp://");
            scan = preferEndpoint(old.scanEndpoint, scan, "http://");
        }
        discovered.put(key, new DeviceTarget(name, host, ipp, scan));
        renderDevices();
    }

    private static String preferEndpoint(String current, String incoming, String cleartextScheme) {
        if (current == null) return incoming;
        if (incoming == null || current.startsWith(cleartextScheme)) return current;
        return incoming.startsWith(cleartextScheme) ? incoming : current;
    }

    private void renderDevices() {
        discoveredSection.setVisibility(searched ? View.VISIBLE : View.GONE);
        String message = discovering ? "正在搜索同一网络上的设备…"
                : discovered.isEmpty() ? "未发现设备。请确认打印机已开机。使用不同路由器时，可手动添加打印机 IP。" : "";
        setStatus(discoveryStatus, message, false);
        deviceList.removeAllViews();
        deviceList.setVisibility(discovered.isEmpty() ? View.GONE : View.VISIBLE);
        for (DeviceTarget target : discovered.values()) addDeviceRow(deviceList, target, false);
    }

    private void renderSavedDevices() {
        savedSection.setVisibility(savedDevices.isEmpty() ? View.GONE : View.VISIBLE);
        savedDeviceList.removeAllViews();
        for (DeviceTarget target : savedDevices) addDeviceRow(savedDeviceList, target, true);
    }

    private void addDeviceRow(LinearLayout list, DeviceTarget target, boolean saved) {
        if (list.getChildCount() != 0) add(list, divider(), 0);
        LinearLayout line = row();
        line.setPadding(dp(12), 0, dp(4), 0);
        LinearLayout select = row();
        select.setMinimumHeight(dp(64));
        select.setPadding(dp(1), dp(7), 0, dp(7));
        select.setFocusable(true);
        select.setBackground(new RippleDrawable(ColorStateList.valueOf(palette.ripple), null,
                background(palette.surface, 10, 0)));
        boolean selected = sameHost(connectedTarget, target);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(dp(38), dp(38));
        size.rightMargin = dp(10);
        select.addView(iconTile(selected ? R.drawable.ic_status_check : R.drawable.ic_nav_device,
                selected ? palette.success : palette.accent, selected ? palette.successTint : palette.tint, 20), size);
        LinearLayout identity = column();
        TextView name = label(firstName(target.name, target.host), 15, palette.ink, true);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        add(identity, name, 0);
        String detail = target.host;
        if (selected) {
            detail += !canDirectPrint() && !canDirectScan() ? " · 已识别" : " · 已连接";
        }
        if (!saved && !selected) {
            if (target.ippEndpoint != null && target.scanEndpoint != null) detail += " · 打印 / 扫描";
            else if (target.ippEndpoint != null) detail += " · 打印";
            else if (target.scanEndpoint != null) detail += " · 扫描";
            else detail += " · Jetdirect 广播";
        }
        TextView description = label(detail, 12, palette.muted, false);
        description.setSingleLine(true);
        description.setEllipsize(TextUtils.TruncateAt.END);
        add(identity, description, 3);
        select.addView(identity, new LinearLayout.LayoutParams(0, WRAP, 1));
        ImageView chevron = iconView(R.drawable.ic_action_chevron, palette.muted, dp(17));
        select.addView(chevron, new LinearLayout.LayoutParams(dp(32), dp(32)));
        select.setOnClickListener(v -> {
            if (!sameHost(connectedTarget, target) || !saved && needsAdvertisedServiceCheck(target)) {
                connectDevice(target, PAGE_DEVICE);
            } else {
                deviceScroll.smoothScrollTo(0, 0);
            }
        });
        line.addView(select, new LinearLayout.LayoutParams(0, WRAP, 1));
        if (saved) {
            View more = iconButton(R.drawable.ic_action_more, "管理 " + firstName(target.name, target.host),
                    view -> showDeviceMenu(view, target));
            line.addView(more, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }
        add(list, line, 0);
    }

    private boolean needsAdvertisedServiceCheck(DeviceTarget target) {
        return !canDirectPrint() && !canDirectScan()
                || target.ippEndpoint != null && (activePrinter == null ||
                        !target.ippEndpoint.equals(connectedTarget.ippEndpoint))
                || target.scanEndpoint != null && (activeScanner == null ||
                        !target.scanEndpoint.equals(connectedTarget.scanEndpoint));
    }

    private void showDeviceMenu(View anchor, DeviceTarget target) {
        if (!canChooseDevice()) return;
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add("重新检测").setOnMenuItemClickListener(item -> {
            connectDevice(target, PAGE_DEVICE);
            return true;
        });
        menu.getMenu().add("移除记录").setOnMenuItemClickListener(item -> {
            if (reconnecting) {
                cancelConnectionChecks();
                setConnectionStatus("");
            }
            if (sameHost(connectedTarget, target)) disconnect();
            history.forget(target);
            savedDevices = history.load();
            renderSavedDevices();
            refreshDeviceControls();
            return true;
        });
        menu.show();
    }

    private static boolean sameHost(DeviceTarget left, DeviceTarget right) {
        if (left == null || right == null) return false;
        String a = left.host;
        String b = right.host;
        if (a.endsWith(".")) a = a.substring(0, a.length() - 1);
        if (b.endsWith(".")) b = b.substring(0, b.length() - 1);
        return a.equalsIgnoreCase(b);
    }

    private void stopDiscovery() {
        if (!discovering) return;
        discovering = false;
        automaticDiscovery = false;
        discoveryGeneration++;
        scanDiscovery.stop();
        printerDiscovery.stop();
        discoverButton.setText("搜索设备");
    }

    private void connectManual() {
        if (!canChooseDevice()) return;
        EditText address = input("例如 192.168.1.50", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(512)});
        LinearLayout content = column();
        content.setPadding(dp(24), dp(4), dp(24), 0);
        add(content, field("IP 地址或主机名", address), 4);
        add(content, label("跨主路由和子路由时，请填写打印机当前的 IP 地址。", 13, palette.muted, false), 8);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("手动添加设备")
                .setView(content).setNegativeButton("取消", null).setPositiveButton("连接", null).create();
        dialog.setOnShowListener(event -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                DeviceTarget target = DeviceTarget.manual(address.getText().toString());
                InputMethodManager keyboard = getSystemService(InputMethodManager.class);
                if (keyboard != null) keyboard.hideSoftInputFromWindow(address.getWindowToken(), 0);
                dialog.dismiss();
                connectDevice(target, PAGE_DEVICE);
            } catch (IllegalArgumentException error) {
                address.setError(failure(error));
                address.requestFocus();
            }
        }));
        dialog.show();
    }

    private boolean canChooseDevice() {
        return !scanBusy && !printBusy && (!connecting || reconnecting);
    }

    private void beginStartupReconnect() {
        if (savedDevices.isEmpty() && restoreTarget == null) {
            startDiscovery(true);
            return;
        }
        reconnecting = true;
        connecting = true;
        reconnectCursor = 0;
        connectionGeneration++;
        setConnectionStatus("正在检查已保存的设备…");
        refreshDeviceControls();
        startReconnectBatch();
    }

    private void startReconnectBatch() {
        List<DeviceAttempt> batch = new ArrayList<>();
        if (restoreTarget != null) {
            batch.add(new DeviceAttempt(restoreTarget, reconnectDestination, connectionGeneration));
            restoreTarget = null;
        }
        while (batch.size() < RECONNECT_PARALLELISM && reconnectCursor < savedDevices.size()) {
            DeviceTarget target = savedDevices.get(reconnectCursor++);
            boolean duplicate = false;
            for (DeviceAttempt prior : batch) duplicate |= sameHost(prior.target, target);
            if (!duplicate) batch.add(new DeviceAttempt(target, reconnectDestination, connectionGeneration));
        }
        if (batch.isEmpty()) {
            cancelConnectionChecks();
            setConnectionStatus("已保存的设备暂未响应。");
            startDiscovery(true);
            return;
        }
        reconnectBatch = batch;
        for (DeviceAttempt attempt : batch) launchProbe(attempt);
    }

    private void cancelConnectionChecks() {
        connectionGeneration++;
        for (Future<?> task : probeTasks) task.cancel(true);
        probeTasks.clear();
        reconnectBatch = Collections.emptyList();
        reconnecting = false;
        connecting = false;
    }

    private void connectDevice(DeviceTarget target, int destination) {
        if (!canChooseDevice()) return;
        cancelConnectionChecks();
        stopDiscovery();
        connecting = true;
        clearConnection();
        setConnectionStatus("正在连接 " + firstName(target.name, target.host) + "…");
        refreshDeviceControls();
        renderDevices();
        showPage(PAGE_DEVICE);
        deviceScroll.smoothScrollTo(0, 0);
        launchProbe(new DeviceAttempt(target, destination, connectionGeneration));
    }

    private void launchProbe(DeviceAttempt attempt) {
        DeviceTarget target = attempt.target;
        Network advertised = discoveredNetworks.get(target.host.toLowerCase(Locale.ROOT));
        PrinterNetworkRoutes route = PrinterNetworkRoutes.forHost(this, target.host, advertised);
        Network network = route.network;
        attempt.route = route;
        probeTasks.add(connectionWorkers.submit(() -> {
            IppPrinterProbe.Result printer = null;
            IppDirectPrint.Capabilities direct = null;
            String error = null;
            try {
                printer = new IppPrinterProbe(target.printAddress(), url -> printerTls.open(url, network), true).probe();
                direct = new IppDirectPrint(printer.endpoint, url -> printerTls.open(url, network)).getCapabilities();
            } catch (Exception exception) {
                error = failure(exception);
                attempt.printTlsError = isTlsError(exception);
            }
            IppPrinterProbe.Result result = printer;
            IppDirectPrint.Capabilities directResult = direct;
            String message = error;
            runOnUiThread(() -> {
                attempt.printer = result;
                attempt.ippDirect = directResult;
                attempt.printError = message;
                probeFinished(attempt);
            });
        }));
        probeTasks.add(connectionWorkers.submit(() -> {
            EsclClient client = null;
            EsclClient.Capabilities capabilities = null;
            String error = null;
            try {
                client = new EsclClient(target.scanAddress(), url -> printerTls.open(url, network));
                capabilities = client.getCapabilities();
                if (!capabilities.canScanImages) {
                    capabilities = null;
                    error = "该设备未提供 JPEG 或 PNG 平板扫描。";
                }
            } catch (Exception exception) {
                error = failure(exception);
                attempt.scanTlsError = isTlsError(exception);
            }
            EsclClient scanner = client;
            EsclClient.Capabilities result = capabilities;
            String message = error;
            runOnUiThread(() -> {
                attempt.scanner = result == null ? null : scanner;
                attempt.capabilities = result;
                attempt.scanError = message;
                probeFinished(attempt);
            });
        }));
        probeTasks.add(connectionWorkers.submit(() -> {
            LedmDeviceProbe.Result ledm = null;
            HpDeviceProbe.Result hp = null;
            String epson = null;
            boolean epsonPrint = false;
            EpsonDirectScan.Capabilities epsonScanCaps = null;
            EpsonDirectScan epsonScanner = null;
            String epsonScanError = null;
            try {
                epson = EpsonWebIdentity.probe(target.host, url -> printerTls.open(url, network));
            } catch (IOException | RuntimeException unavailable) {
                // Continue with the HP identification protocols if Web Config is unavailable.
            }
            if (epson != null && epson.toLowerCase(Locale.ROOT).matches(".*\\bl3150\\b.*")
                    && !Thread.currentThread().isInterrupted()) {
                // Check the raw service without sending a print command.
                try (Socket socket = PrinterNetworkRoutes.connectSocket(network, target.host, 9100, 1500)) {
                    epsonPrint = socket.isConnected();
                } catch (IOException unavailable) {
                    // A device can expose Web Config with its print service unavailable.
                }
                try {
                    epsonScanner = new EpsonDirectScan(target.host,
                            (host, port, timeout) -> PrinterNetworkRoutes.connectSocket(network, host, port, timeout));
                    epsonScanCaps = epsonScanner.probe();
                } catch (IOException | RuntimeException unavailable) {
                    epsonScanError = failure(unavailable);
                    epsonScanner = null;
                }
            }
            if (epson == null && !Thread.currentThread().isInterrupted()) {
                try {
                    ledm = new LedmDeviceProbe(target.host, url -> printerTls.open(url, network)).probe();
                } catch (IOException | RuntimeException unavailable) {
                    if (!Thread.currentThread().isInterrupted()) hp = probeHpDevice(target.host, network);
                }
            }
            LedmDeviceProbe.Result ledmResult = ledm;
            HpDeviceProbe.Result hpResult = hp;
            String epsonResult = epson;
            boolean epsonPrintResult = epsonPrint;
            EpsonDirectScan scannerResult = epsonScanner;
            EpsonDirectScan.Capabilities scannerCaps = epsonScanCaps;
            String scannerError = epsonScanError;
            runOnUiThread(() -> {
                attempt.ledmDevice = ledmResult;
                attempt.hpDevice = hpResult;
                attempt.epsonModel = epsonResult;
                attempt.epsonPrint = epsonPrintResult;
                attempt.epsonScanner = scannerResult;
                attempt.epsonScanCaps = scannerCaps;
                attempt.epsonScanError = scannerError;
                probeFinished(attempt);
            });
        }));
    }

    private HpDeviceProbe.Result probeHpDevice(String host, Network network) {
        try (DatagramSocket socket = new DatagramSocket()) {
            if (network != null) network.bindSocket(socket);
            InetAddress address = network == null ? InetAddress.getByName(host) : network.getByName(host);
            return HpDeviceProbe.probe(address, socket);
        } catch (IOException | RuntimeException unavailable) {
            // Some devices disable SNMP or do not expose the HP device ID on this network.
            return null;
        }
    }

    private void probeFinished(DeviceAttempt attempt) {
        if (isDestroyed() || isFinishing() || attempt.generation != connectionGeneration || ++attempt.finished != PROBES_PER_DEVICE) return;
        if (reconnecting) {
            for (DeviceAttempt saved : reconnectBatch) {
                if (saved.finished != PROBES_PER_DEVICE) return;
                if (saved.hasDevice()) {
                    finishConnection(saved);
                    if (!canDirectPrint() && !canDirectScan()) startDiscovery(true);
                    return;
                }
            }
            startReconnectBatch();
        } else {
            finishConnection(attempt);
        }
    }

    private void finishConnection(DeviceAttempt attempt) {
        cancelConnectionChecks();
        activePrinter = attempt.printer;
        activeScanner = attempt.scanner;
        activeHpDevice = attempt.hpDevice;
        activeLedmDevice = attempt.ledmDevice;
        activeEpsonModel = attempt.epsonModel;
        activeEpsonPrint = attempt.epsonPrint && (attempt.ippDirect == null || !attempt.ippDirect.canPrint());
        activeIppCapabilities = attempt.ippDirect;
        activeEpsonScanner = attempt.epsonScanner;
        activePrinterNetwork = attempt.route.network;
        if (!attempt.hasDevice()) {
            setConnectionStatus("未能验证 " + attempt.target.host + " 的设备服务。");
        } else {
            connectedName = firstName(activeEpsonModel, activePrinter == null ? null : activePrinter.name,
                    activeLedmDevice == null ? null : activeLedmDevice.name,
                    activeHpDevice == null ? null : activeHpDevice.model,
                    attempt.capabilities == null ? null : attempt.capabilities.name,
                    attempt.target.name, attempt.target.host);
            connectedTarget = new DeviceTarget(connectedName, attempt.target.host,
                    activePrinter == null ? attempt.target.ippEndpoint : activePrinter.endpoint,
                    activeScanner == null ? attempt.target.scanEndpoint : activeScanner.endpoint());
            history.remember(connectedTarget);
            savedDevices = history.load();
            renderSavedDevices();
            if (attempt.capabilities != null) {
                activeEpsonScanner = null; // Use the standard scan service whenever the device exposes it.
                scanDpis = attempt.capabilities.resolutions.isEmpty()
                        ? Collections.singletonList(300) : attempt.capabilities.resolutions;
            } else if (attempt.epsonScanCaps != null) {
                scanDpis = attempt.epsonScanCaps.resolutions;
            }
            if (canDirectScan()) {
                scanDeviceLabel.setText(connectedName + " · 请将原稿放在扫描玻璃上并盖好。");
                fillScanResolutions();
            }
            String message;
            if (canDirectPrint() && canDirectScan()) message = "应用内打印和平板扫描可用。";
            else if (canDirectPrint()) message = "应用内打印可用。";
            else if (canDirectScan()) message = "应用内平板扫描可用。";
            else message = "已识别设备。请查看各项服务的连接诊断。";
            if (activePrinter != null && !activePrinter.acceptingJobs) message += " 打印机当前暂停接收任务。";
            setConnectionStatus(message);
        }
        refreshDeviceControls();
        if (!discovered.isEmpty()) renderDevices();
        refreshPrintControls();
        refreshScanControls();
        offerConnectionRecovery(attempt);
        if (attempt.destination == PAGE_SCAN && canDirectScan()) {
            showPage(attempt.destination);
        }
    }

    private void offerConnectionRecovery(DeviceAttempt attempt) {
        lastAttemptedTarget = attempt.target;
        diagnosticAttempt = attempt;
        String identity = attempt.epsonModel != null ? "Epson Web Config · " + attempt.epsonModel
                : attempt.ledmDevice != null ? "LEDM · " + attempt.ledmDevice.name
                : attempt.hpDevice != null ? "SNMP · " + attempt.hpDevice.model
                : attempt.hasDevice() ? "由打印或扫描服务确认" : "未读取到设备身份";
        String print;
        if (attempt.ippDirect != null) {
            print = attempt.ippDirect.canPrint()
                    ? attempt.ippDirect.formatLabels() + " · " + attempt.printer.endpoint
                    : "设备未公布本应用支持的 IPP 打印格式";
            if (!attempt.ippDirect.acceptingJobs) print += " · 暂停接收任务";
        } else {
            print = firstName(attempt.printError, "未验证");
        }
        String scan = attempt.scanner != null ? "可用 · " + attempt.scanner.endpoint()
                : firstName(attempt.scanError, "未验证");
        String summary = "设备识别 · " + identity + "\nIPP 打印 · " + print + "\neSCL 扫描 · " + scan;
        if (attempt.epsonModel != null) {
            summary += "\nESC/P-R · " + (attempt.epsonPrint ? "打印端口可用" : "直连打印未确认");
            summary += "\n爱普生平板扫描 · " + (attempt.epsonScanner != null ? "可用"
                    : firstName(attempt.epsonScanError, "直连扫描未确认"));
        }
        String route = attempt.route.details();
        connectionReport = "印扫工作台 / Android " + android.os.Build.VERSION.RELEASE
                + "\n设备地址 · " + attempt.target.host + "\n" + summary + "\n" + route;
        recoveryDetails.setText(summary + "\n" + route);
        certificateButton.setVisibility(View.VISIBLE);
        connectionRecovery.setVisibility(View.VISIBLE);
    }

    private void selectCertificateAddress() {
        DeviceAttempt attempt = diagnosticAttempt;
        if (attempt == null || readingCertificate || !canChooseDevice()) return;
        String host = attempt.target.host;
        java.util.LinkedHashMap<String, URL> addresses = new java.util.LinkedHashMap<>();
        try {
            addCertificateAddress(addresses, new java.net.URI("https", null, host, 443, "/", null, null).toURL());
            if (attempt.printTlsError) {
                addCertificateAddress(addresses, new java.net.URI("https", null, host, 631, "/", null, null).toURL());
                addSecureEndpoint(addresses, attempt.target.ippEndpoint);
            }
            if (attempt.scanTlsError) addSecureEndpoint(addresses, attempt.target.scanEndpoint);
        } catch (IOException | java.net.URISyntaxException invalid) {
            toast("无法解析打印机的证书地址。");
            return;
        }
        URL[] choices = addresses.values().toArray(new URL[0]);
        if (choices.length == 1) {
            readCertificate(attempt, choices[0]);
            return;
        }
        new AlertDialog.Builder(this).setTitle("选择要核对的地址")
                .setItems(addresses.keySet().toArray(new String[0]), (dialog, which) -> readCertificate(attempt, choices[which]))
                .setNegativeButton("取消", null).show();
    }

    private static void addCertificateAddress(java.util.Map<String, URL> addresses, URL address) {
        int port = address.getPort() > 0 ? address.getPort() : 443;
        addresses.put(address.getHost() + ":" + port, address);
    }

    private static void addSecureEndpoint(java.util.Map<String, URL> addresses, String endpoint) {
        if (endpoint == null) return;
        try {
            java.net.URI uri = new java.net.URI(endpoint);
            String scheme = uri.getScheme();
            if ("ipps".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                int port = uri.getPort();
                if (port < 0 && "ipps".equalsIgnoreCase(scheme)) port = 631;
                addCertificateAddress(addresses, new java.net.URI("https", null, uri.getHost(), port, "/", null, null).toURL());
            }
        } catch (IOException | java.net.URISyntaxException ignored) {
            // The device address remains available if a service does not publish a valid hostname.
        }
    }

    private void readCertificate(DeviceAttempt attempt, URL address) {
        if (readingCertificate) return;
        readingCertificate = true;
        certificateButton.setEnabled(false);
        connectionWorkers.execute(() -> {
            try {
                PrinterTls.CertificateCandidate candidate = printerTls.capture(address, attempt.route.network);
                runOnUiThread(() -> {
                    if (!finishCertificateRead(attempt)) return;
                    showCertificate(attempt, address, candidate);
                });
            } catch (IOException | RuntimeException error) {
                runOnUiThread(() -> {
                    if (finishCertificateRead(attempt)) toast(failure(error));
                });
            }
        });
    }

    private boolean finishCertificateRead(DeviceAttempt attempt) {
        readingCertificate = false;
        if (isDestroyed() || isFinishing()) return false;
        certificateButton.setEnabled(true);
        return diagnosticAttempt == attempt;
    }

    private void showCertificate(DeviceAttempt attempt, URL address, PrinterTls.CertificateCandidate candidate) {
        String expires = java.text.DateFormat.getDateInstance().format(new Date(candidate.notAfterMillis));
        new AlertDialog.Builder(this).setTitle(candidate.replacing ? "核对已更换的打印机证书" : "核对打印机证书")
                .setMessage("地址 " + candidate.authority + "\n主体 " + candidate.subject
                        + "\n签发者 " + candidate.issuer + "\n有效期至 " + expires + "\n\nSHA-256\n"
                        + candidate.sha256 + "\n\n请和打印机管理页或已确认的证书指纹比对。此授权仅用于当前地址和端口。")
                .setNegativeButton("取消", null)
                .setNeutralButton("移除本地信任", (dialog, which) -> {
                    printerTls.forget(address);
                    connectDevice(attempt.target, PAGE_DEVICE);
                })
                .setPositiveButton("指纹一致，信任", (dialog, which) -> {
                    if (diagnosticAttempt != attempt) return;
                    try {
                        printerTls.approve(candidate);
                        connectDevice(attempt.target, PAGE_DEVICE);
                    } catch (IOException error) {
                        toast(failure(error));
                    }
                }).show();
    }

    private static boolean isTlsError(Throwable failure) {
        for (Throwable cause = failure; cause != null && cause.getCause() != cause; cause = cause.getCause()) {
            if (cause instanceof javax.net.ssl.SSLException || cause instanceof java.security.cert.CertificateException) return true;
        }
        return false;
    }

    private void copyConnectionReport() {
        if (connectionReport == null) return;
        android.content.ClipboardManager manager = getSystemService(android.content.ClipboardManager.class);
        if (manager == null) return;
        manager.setPrimaryClip(android.content.ClipData.newPlainText("打印机连接诊断", connectionReport));
        if (android.os.Build.VERSION.SDK_INT < 33) toast("已复制连接诊断。");
    }

    private void openAttemptedDevice() {
        if (lastAttemptedTarget == null) return;
        java.net.URI home = PrinterWebAddress.printerHome(lastAttemptedTarget.host, null);
        if (home != null) PrinterWebActivity.open(this, home,
                getPreferences(MODE_PRIVATE).getString("appearance", "light"));
    }

    private void setConnectionStatus(String message) {
        connectionStatus.setText(message);
        connectionStatus.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private boolean deviceOperationsBusy() {
        return connecting || scanBusy || printBusy;
    }

    private void refreshDeviceControls() {
        boolean connected = connectedTarget != null;
        connectButton.setEnabled(canChooseDevice());
        discoverButton.setEnabled(discovering || canChooseDevice());
        discoverButton.setText(discovering ? "停止搜索" : "搜索设备");
        connectionProgress.setVisibility(connecting ? View.VISIBLE : View.GONE);
        boolean busy = deviceOperationsBusy();
        for (Button shortcut : printerSettingsButtons) shortcut.setEnabled(!busy);
        disconnectButton.setVisibility(connected ? View.VISIBLE : View.GONE);
        disconnectButton.setEnabled(!busy);
        if (connected) {
            deviceState.setText(canDirectPrint() || canDirectScan() ? "已连接" : "已识别");
        } else {
            deviceState.setText(connecting ? "检测中" : discovering ? "搜索中" : "待连接");
        }
        deviceSummary.setText(connected ? connectedName : connecting ? "正在连接设备" : "尚未连接设备");
        String caps;
        if (canDirectPrint() && canDirectScan()) caps = "直连打印 / 扫描";
        else if (canDirectPrint()) caps = activeEpsonPrint ? "ESC/P-R 打印" : "IPP 打印";
        else if (canDirectScan()) caps = "平板扫描";
        else if (activeEpsonModel != null) caps = "Epson Web Config";
        else if (activeLedmDevice != null) caps = "HP LEDM";
        else if (activeHpDevice != null) caps = "HP Jetdirect";
        else caps = "设备状态可用";
        deviceDetails.setText(connected ? connectedTarget.host + "  ·  " + caps
                : "连接同一局域网，或输入打印机 IP 跨网段连接。");
        scanTab.setEnabled(canDirectScan() || scanFile != null);
        scanShortcut.setVisibility(canDirectScan() ? View.VISIBLE : View.GONE);
        String caption = currentPage == PAGE_SCAN && connected ? connectedName : "";
        setStatus(connectedStrip, caption, false);
    }

    private Button printerSettingsButton(boolean primary) {
        Button shortcut = button("打印机设置", primary, view -> openPrinterSettings());
        putIcon(shortcut, R.drawable.ic_action_settings, primary ? palette.primaryText : palette.accent);
        printerSettingsButtons.add(shortcut);
        return shortcut;
    }

    private void openPrinterSettings() {
        if (deviceOperationsBusy()) return;
        if (connectedTarget == null) {
            showPage(PAGE_DEVICE);
            deviceScroll.smoothScrollTo(0, 0);
            toast("请先连接打印机，再打开打印机设置。");
            return;
        }
        Intent intent = new Intent(this, PrinterSettingsActivity.class)
                .putExtra(PrinterSettingsActivity.EXTRA_HOST, connectedTarget.host)
                .putExtra(PrinterSettingsActivity.EXTRA_NAME, connectedName)
                .putExtra(PrinterSettingsActivity.EXTRA_EPSON_MODEL, activeEpsonModel)
                .putExtra(PrinterSettingsActivity.EXTRA_EPSON_DEVICE, EpsonMaintenance.isSupportedModel(activeEpsonModel))
                .putExtra(PrinterSettingsActivity.EXTRA_HP_DEVICE, activeHpDevice != null || activeLedmDevice != null)
                .putExtra(PrinterSettingsActivity.EXTRA_APPEARANCE,
                        getPreferences(MODE_PRIVATE).getString("appearance", "light"));
        if (activePrinter != null) intent.putExtra(PrinterSettingsActivity.EXTRA_ENDPOINT, activePrinter.endpoint);
        startActivity(intent);
    }

    private void disconnect() {
        if (deviceOperationsBusy()) return;
        clearConnection();
        setConnectionStatus("已断开连接。");
        refreshDeviceControls();
        renderSavedDevices();
        renderDevices();
        showPage(PAGE_DEVICE);
    }

    private static String firstName(String... names) {
        for (String name : names) {
            if (name != null && !name.trim().isEmpty()) return name.trim();
        }
        return "打印机";
    }

    private static final class DeviceAttempt {
        final DeviceTarget target;
        final int destination;
        final int generation;
        PrinterNetworkRoutes route;
        int finished;
        IppPrinterProbe.Result printer;
        HpDeviceProbe.Result hpDevice;
        LedmDeviceProbe.Result ledmDevice;
        String epsonModel;
        boolean printTlsError;
        boolean scanTlsError;
        boolean epsonPrint;
        IppDirectPrint.Capabilities ippDirect;
        EpsonDirectScan epsonScanner;
        EpsonDirectScan.Capabilities epsonScanCaps;
        String epsonScanError;
        EsclClient scanner;
        EsclClient.Capabilities capabilities;
        String printError;
        String scanError;

        DeviceAttempt(DeviceTarget target, int destination, int generation) {
            this.target = target;
            this.destination = destination;
            this.generation = generation;
        }

        boolean hasDevice() {
            return printer != null || scanner != null || hpDevice != null || ledmDevice != null || epsonModel != null;
        }
    }

    private void fillScanResolutions() {
        if (scanDpis.isEmpty()) {
            scanResolution.setAdapter(spinnerAdapter(new String[]{"连接设备后显示"}));
            return;
        }
        String[] labels = new String[scanDpis.size()];
        int selected = 0;
        for (int i = 0; i < labels.length; i++) {
            labels[i] = scanDpis.get(i) + " DPI";
            if (Math.abs(scanDpis.get(i) - 300) < Math.abs(scanDpis.get(selected) - 300)) selected = i;
        }
        scanResolution.setAdapter(spinnerAdapter(labels));
        scanResolution.setSelection(selected);
    }

    private void clearConnection() {
        lastAttemptedTarget = null;
        connectionReport = null;
        diagnosticAttempt = null;
        activeEpsonModel = null;
        activeEpsonPrint = false;
        activePrinterNetwork = null;
        activeIppCapabilities = null;
        activeEpsonScanner = null;
        connectionRecovery.setVisibility(View.GONE);
        connectedTarget = null;
        connectedName = null;
        activePrinter = null;
        activeHpDevice = null;
        activeLedmDevice = null;
        activeScanner = null;
        scanDpis = Collections.emptyList();
        fillScanResolutions();
        refreshPrintControls();
        refreshScanControls();
    }

    private void startScan() {
        if (scanBusy || !canDirectScan() || scanDpis.isEmpty()) return;
        EsclClient client = activeScanner;
        EpsonDirectScan epson = activeEpsonScanner;
        int resolution = scanDpis.get(Math.max(0, scanResolution.getSelectedItemPosition()));
        setScanBusy(true);
        setStatus(scanStatus, "正在扫描平板原稿…", false);
        scanWorker.execute(() -> {
            File incoming = null;
            try {
                byte[] data = epson != null ? epson.scanFlatbed(resolution) : client.scanFlatbed(resolution);
                String mime = imageType(data);
                Bitmap thumbnail = thumbnail(data);
                incoming = File.createTempFile("flatbed-", ".scan", getCacheDir());
                Files.write(incoming.toPath(), data);
                File saved = incoming;
                runOnUiThread(() -> applyScan(saved, mime, thumbnail));
            } catch (Exception error) {
                delete(incoming);
                scanFailure(error, "");
            }
        });
    }

    private void restoreScan(File cached, String mime) {
        setScanBusy(true);
        scanWorker.execute(() -> {
            try {
                Bitmap decoded = decodeImage(cached, 1_600_000);
                runOnUiThread(() -> applyScan(cached, mime, decoded));
            } catch (Exception error) {
                scanFailure(error, "");
            }
        });
    }

    private void applyScan(File file, String mime, Bitmap thumbnail) {
        if (isDestroyed()) {
            thumbnail.recycle();
            if (isFinishing()) delete(file);
            return;
        }
        File previous = scanFile;
        scanFile = file;
        imageMime = mime;
        if (previous != null && !previous.equals(file)) delete(previous);
        scanPreview.setImageBitmap(thumbnail);
        scanResultPanel.setVisibility(View.VISIBLE);
        setScanBusy(false);
        setStatus(scanStatus, "扫描图像已就绪。", false);
        scanScroll.post(() -> scanScroll.smoothScrollTo(0, scanResultPanel.getTop()));
    }

    private void saveImage() {
        if (scanBusy || scanFile == null) return;
        String extension = "image/png".equals(imageMime) ? "png" : "jpg";
        pickOutput(scanFile, imageMime, extension);
    }

    private void pickOutput(File output, String mime, String extension) {
        pendingOutput = output;
        String date = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mime).putExtra(Intent.EXTRA_TITLE, "扫描-" + date + "." + extension);
        try {
            startActivityForResult(intent, SAVE_SCAN);
        } catch (ActivityNotFoundException error) {
            pendingOutput = null;
            toast("此设备没有可用的文件保存器。");
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        Uri uri = data == null ? null : data.getData();
        if (requestCode == OPEN_PRINT && resultCode == RESULT_OK && uri != null) {
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) { }
            loadPrintFile(uri, 0, null, 0);
        } else if (requestCode == SAVE_SCAN) {
            File output = pendingOutput;
            pendingOutput = null;
            if (resultCode != RESULT_OK || uri == null) return;
            if (output == null || !output.isFile()) {
                toast("临时文件已清除，请重新导出。");
                return;
            }
            writeOutput(uri, output);
        }
    }

    private void writeOutput(Uri uri, File output) {
        setScanBusy(true);
        scanWorker.execute(() -> {
            try (OutputStream stream = getContentResolver().openOutputStream(uri, "wt")) {
                if (stream == null) throw new IOException("无法写入选择的位置。");
                Files.copy(output.toPath(), stream);
            } catch (Exception error) {
                scanFailure(error, "");
                return;
            }
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                setScanBusy(false);
                setStatus(scanStatus, "文件已保存。", false);
                toast("已保存到所选位置。");
            });
        });
    }

    private void scanFailure(Exception error, String suffix) {
        runOnUiThread(() -> {
            if (isDestroyed()) return;
            setScanBusy(false);
            setStatus(scanStatus, failure(error) + suffix, true);
        });
    }

    private void setScanBusy(boolean busy) {
        scanBusy = busy;
        refreshScanControls();
        refreshDeviceControls();
    }

    private void refreshScanControls() {
        scanResolution.setEnabled(!scanBusy && !scanDpis.isEmpty());
        scanButton.setEnabled(!scanBusy && canDirectScan() && !scanDpis.isEmpty());
        imageSaveButton.setEnabled(!scanBusy && scanFile != null);
        scanProgress.setVisibility(scanBusy ? View.VISIBLE : View.GONE);
    }

    private void showPage(int page) {
        if (page == PAGE_SCAN && !canDirectScan() && scanFile == null) {
            page = PAGE_DEVICE;
        }
        if (page != PAGE_DEVICE && discovering) {
            stopDiscovery();
            renderDevices();
        }
        currentPage = page;
        deviceScroll.setVisibility(page == PAGE_DEVICE ? View.VISIBLE : View.GONE);
        printScroll.setVisibility(page == PAGE_PRINT ? View.VISIBLE : View.GONE);
        scanScroll.setVisibility(page == PAGE_SCAN ? View.VISIBLE : View.GONE);
        styleNav(deviceTab, page == PAGE_DEVICE);
        styleNav(printTab, page == PAGE_PRINT);
        styleNav(scanTab, page == PAGE_SCAN);
        deviceTab.setSelected(page == PAGE_DEVICE);
        printTab.setSelected(page == PAGE_PRINT);
        scanTab.setSelected(page == PAGE_SCAN);
        refreshDeviceControls();
        refreshPrintControls();
    }

    @Override public void onBackPressed() {
        if (currentPage != PAGE_DEVICE) showPage(PAGE_DEVICE);
        else super.onBackPressed();
    }

    private void chooseAppearance() {
        if (deviceOperationsBusy()) {
            toast("请等待当前操作完成后切换外观。");
            return;
        }
        String[] modes = {"light", "dark", "system"};
        String current = getPreferences(MODE_PRIVATE).getString("appearance", "light");
        int selected = "dark".equals(current) ? 1 : "system".equals(current) ? 2 : 0;
        new AlertDialog.Builder(this)
                .setTitle("外观")
                .setSingleChoiceItems(new String[]{"浅色", "深色", "跟随系统"}, selected, (dialog, index) -> {
                    dialog.dismiss();
                    if (index == selected) return;
                    getPreferences(MODE_PRIVATE).edit().putString("appearance", modes[index]).apply();
                    recreate();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void help() {
        new AlertDialog.Builder(this).setTitle("连接和兼容性")
                .setMessage("在设备页搜索或按 IP 添加打印机。应用确认打印和扫描服务后，可在对应页面直接操作。"
                        + "\n\n支持 IPP/IPPS（PDF、PWG Raster、Apple Raster、PCLm）及 eSCL 平板扫描。Epson L3150 还支持 ESC/P-R 打印和直连扫描。"
                        + "\n\n扫描结果可在本机预览并保存原图。连接后，点击「打印机设置」可查看维护与高级设置。")
                .setPositiveButton("知道了", null).show();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("activePage", currentPage);
        DeviceTarget target = connectedTarget;
        if (target != null) {
            out.putStringArray("connectedTarget", new String[]{target.name, target.host,
                    target.ippEndpoint, target.scanEndpoint});
        }
        out.putInt("portraitPaper", paper.getSelectedItemPosition());
        out.putInt("dpi", dpi.getSelectedItemPosition());
        out.putInt("color", mode.getSelectedItemPosition());
        out.putString("copyCountText", printCopies.getText().toString());
        out.putString("pages", pages.getText().toString());
        if (printUri != null) {
            out.putString("printUri", printUri.toString());
            out.putInt("previewPage", preview.currentPage());
            out.putInt("previewQuarterTurns", previewQuarterTurns);
            out.putParcelable("previewCrop", new RectF(crop));
        }
        if (scanFile != null) {
            out.putString("scanFile", scanFile.getName());
            out.putString("imageMime", imageMime);
        }
        if (pendingOutput != null) out.putString("pendingOutput", pendingOutput.getName());
    }

    @Override protected void onStart() {
        super.onStart();
        if (reconnectOnStart) {
            reconnectOnStart = false;
            beginStartupReconnect();
        } else if (resumeAutomaticDiscovery && connectedTarget == null) {
            resumeAutomaticDiscovery = false;
            startDiscovery(true);
        }
    }

    @Override protected void onStop() {
        super.onStop();
        if (reconnecting) {
            cancelConnectionChecks();
            reconnectOnStart = true;
        }
        if (discovering) {
            resumeAutomaticDiscovery = automaticDiscovery;
            stopDiscovery();
            renderDevices();
        }
        refreshDeviceControls();
    }

    @Override protected void onDestroy() {
        ++previewToken;
        if (directPrintCancellation != null) directPrintCancellation.cancel();
        stopDiscovery();
        cancelConnectionChecks();
        connectionWorkers.shutdownNow();
        preview.setDocument(null, 0);
        PrintEngine.Source previous = source;
        source = null;
        if (previous != null) printWorker.execute(() -> close(previous));
        printWorker.shutdown();
        File cached = scanFile;
        if (isFinishing() && cached != null) scanWorker.execute(() -> delete(cached));
        scanWorker.shutdown();
        super.onDestroy();
    }

    private String fileName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String value = cursor.getString(0);
                if (value != null && !value.isEmpty()) return value;
            }
        } catch (RuntimeException ignored) { }
        String name = uri.getLastPathSegment();
        return name == null ? "待打印文件" : name;
    }

    private static String imageType(byte[] bytes) throws IOException {
        if (bytes.length >= 8 && (bytes[0] & 255) == 137 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') return "image/png";
        if (bytes.length >= 3 && (bytes[0] & 255) == 255 && (bytes[1] & 255) == 216
                && (bytes[2] & 255) == 255) return "image/jpeg";
        throw new IOException("设备没有返回可读取的 PNG 或 JPEG 图像。");
    }

    private static Bitmap thumbnail(byte[] bytes) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        limitImage(options, 1_600_000);
        Bitmap result = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (result == null) throw new IOException("扫描图像无法解码。");
        return result;
    }

    private static Bitmap decodeImage(File file, long maxPixels) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        limitImage(options, maxPixels);
        Bitmap result = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        if (result == null) throw new IOException("扫描图像无法解码。");
        return result;
    }

    private static void limitImage(BitmapFactory.Options options, long maxPixels) throws IOException {
        if (options.outWidth <= 0 || options.outHeight <= 0) throw new IOException("扫描图像尺寸无效。");
        int sample = 1;
        while ((long) (options.outWidth / sample + 1) * (options.outHeight / sample + 1) > maxPixels) sample *= 2;
        options.inSampleSize = sample;
        options.inJustDecodeBounds = false;
    }

    private static void close(PrintEngine.Source item) {
        if (item == null) return;
        try { item.close(); } catch (Exception ignored) { }
    }

    private static void delete(File file) {
        if (file == null) return;
        try { Files.deleteIfExists(file.toPath()); } catch (IOException ignored) { }
    }

    private static String failure(Throwable error) {
        if (error instanceof java.net.SocketTimeoutException) return "设备响应超时";
        if (error instanceof java.net.UnknownHostException) return "无法找到该设备地址";
        if (error instanceof java.net.NoRouteToHostException) return "当前网络无法到达该设备";
        if (error instanceof java.net.ConnectException) return "设备端口无响应或拒绝连接";
        if (error instanceof javax.net.ssl.SSLException) return "设备的 HTTPS 证书或连接校验失败";
        String message = error == null ? null : error.getLocalizedMessage();
        return message == null || message.trim().isEmpty() ? "操作失败，请重试。" : message;
    }

    private void setStatus(TextView text, String message, boolean error) {
        if (text == null) return;
        text.setText(message);
        text.setTextColor(error ? palette.error : palette.muted);
        text.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    private LinearLayout card(String title) {
        LinearLayout card = column();
        card.setBackground(background(palette.surface, 16, palette.edge));
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        if (title != null) card.addView(sectionTitle(title));
        return card;
    }

    private LinearLayout pageHeading(String title, String subtitle) {
        LinearLayout heading = column();
        heading.setPadding(dp(3), dp(8), dp(3), dp(3));
        TextView text = label(title, 30, palette.ink, true);
        if (android.os.Build.VERSION.SDK_INT >= 28) text.setAccessibilityHeading(true);
        add(heading, text, 0);
        add(heading, label(subtitle, 14, palette.muted, false), 3);
        return heading;
    }

    private TextView sectionTitle(String title) {
        TextView text = label(title, 17, palette.ink, true);
        if (android.os.Build.VERSION.SDK_INT >= 28) text.setAccessibilityHeading(true);
        return text;
    }

    private View divider() {
        View rule = new View(this);
        rule.setMinimumHeight(dp(1));
        rule.setBackgroundColor(palette.edge);
        return rule;
    }

    private ImageView iconView(int resource, int color, int size) {
        ImageView icon = new ImageView(this);
        icon.setImageResource(resource);
        icon.setImageTintList(ColorStateList.valueOf(color));
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setMaxWidth(size);
        icon.setMaxHeight(size);
        icon.setAdjustViewBounds(true);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return icon;
    }

    private View iconTile(int resource, int color, int fill, int size) {
        android.widget.FrameLayout tile = new android.widget.FrameLayout(this);
        tile.setBackground(background(fill, 12, 0));
        tile.addView(iconView(resource, color, dp(size)),
                new android.widget.FrameLayout.LayoutParams(dp(size), dp(size), Gravity.CENTER));
        return tile;
    }

    private View iconButton(int resource, String caption, View.OnClickListener action) {
        android.widget.ImageButton button = new android.widget.ImageButton(this);
        button.setImageResource(resource);
        button.setImageTintList(ColorStateList.valueOf(palette.muted));
        button.setScaleType(ImageView.ScaleType.CENTER);
        button.setContentDescription(caption);
        button.setTooltipText(caption);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(palette.ripple), null,
                background(palette.surface, 14, 0)));
        button.setOnClickListener(action);
        return button;
    }

    private void putIcon(Button button, int resource, int color) {
        Drawable icon = getDrawable(resource).mutate();
        icon.setTint(color);
        icon.setBounds(0, 0, dp(19), dp(19));
        button.setCompoundDrawablePadding(dp(7));
        button.setCompoundDrawablesRelative(icon, null, null, null);
    }

    private Button navButton(String title, int resource, int page) {
        Button tab = button(title, false, v -> showPage(page));
        tab.setTag(resource);
        tab.setTextSize(12);
        tab.setMinHeight(dp(54));
        tab.setPadding(dp(5), dp(5), dp(5), dp(5));
        tab.setCompoundDrawablePadding(dp(2));
        return tab;
    }

    private void styleNav(Button tab, boolean selected) {
        Drawable icon = getDrawable((int) tab.getTag()).mutate();
        int color = selected ? palette.accent : palette.muted;
        icon.setBounds(0, 0, dp(22), dp(22));
        ColorStateList tint = new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{palette.disabledSecondaryText, color});
        icon.setTintList(tint);
        tab.setCompoundDrawablesRelative(null, icon, null, null);
        tab.setTextColor(tint);
        tab.setBackground(new RippleDrawable(ColorStateList.valueOf(palette.ripple),
                background(selected ? palette.tint : palette.surface, 12, 0), null));
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private void add(LinearLayout parent, View child, int top) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.topMargin = dp(top);
        parent.addView(child, lp);
    }

    private void addWeightedScroll(LinearLayout parent, ScrollView child) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, 0, 1);
        lp.topMargin = dp(4);
        parent.addView(child, lp);
    }

    private void equal(LinearLayout parent, View... children) {
        for (int i = 0; i < children.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WRAP, 1);
            if (i > 0) lp.leftMargin = dp(7);
            parent.addView(children[i], lp);
        }
    }

    private TextView label(String text, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setLineSpacing(dp(2), 1f);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private Button button(String title, boolean primary, View.OnClickListener action) {
        Button view = new Button(this);
        view.setText(title);
        view.setTextSize(14);
        view.setAllCaps(false);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setMinHeight(dp(48));
        view.setMinWidth(0);
        view.setPadding(dp(9), dp(8), dp(9), dp(8));
        view.setStateListAnimator(null);
        view.setOnClickListener(action);
        decorateButton(view, primary);
        return view;
    }

    private void decorateButton(Button button, boolean primary) {
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(palette.ripple),
                background(primary ? palette.green : palette.tint, 10, 0), null));
        button.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{primary ? palette.disabledPrimaryText : palette.disabledSecondaryText,
                        primary ? palette.primaryText : palette.green}));
    }

    private EditText input(String hint, int type) {
        EditText field = new EditText(this);
        field.setTextSize(15);
        field.setTextColor(palette.ink);
        field.setHintTextColor(palette.muted);
        field.setHint(hint);
        field.setInputType(type);
        field.setSingleLine(true);
        field.setMinHeight(dp(48));
        field.setPadding(dp(11), 0, dp(10), 0);
        field.setBackground(background(palette.bg, 9, palette.edge));
        return field;
    }

    private Spinner spinner(String[] values) {
        Spinner spinner = new Spinner(this, Spinner.MODE_DROPDOWN);
        spinner.setMinimumHeight(dp(48));
        spinner.setAdapter(spinnerAdapter(values));
        return spinner;
    }

    private ArrayAdapter<String> spinnerAdapter(String[] values) {
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, values);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        return adapter;
    }

    private LinearLayout field(String title, View view) {
        LinearLayout wrapper = column();
        TextView caption = label(title, 13, palette.ink, true);
        if (view.getId() == View.NO_ID) view.setId(View.generateViewId());
        caption.setLabelFor(view.getId());
        add(wrapper, caption, 0);
        add(wrapper, view, 4);
        return wrapper;
    }

    private GradientDrawable background(int color, int radius, int stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        if (stroke != 0) drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
