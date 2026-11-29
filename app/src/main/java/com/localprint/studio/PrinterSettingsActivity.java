package com.localprint.studio;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Shows printer status and opens device-hosted tools in the application. */
public final class PrinterSettingsActivity extends Activity {
    static final String EXTRA_HOST = "printerHost";
    static final String EXTRA_NAME = "printerName";
    static final String EXTRA_ENDPOINT = "printerEndpoint";
    static final String EXTRA_APPEARANCE = "appearance";
    static final String EXTRA_HP_DEVICE = "hpDevice";
    static final String EXTRA_EPSON_DEVICE = "epsonDevice";
    static final String EXTRA_EPSON_MODEL = "epsonModel";
    private static final int MATCH = LinearLayout.LayoutParams.MATCH_PARENT;
    private static final int WRAP = LinearLayout.LayoutParams.WRAP_CONTENT;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService maintenanceWorker = Executors.newSingleThreadExecutor();
    private StudioPalette palette;
    private String host;
    private String printerName;
    private String appearance;
    private String endpoint;
    private String epsonModel;
    private IppPrinterProbe.Result latest;
    private TextView status;
    private TextView model;
    private Button refresh;
    private LinearLayout supplies;
    private LinearLayout maintenanceActions;
    private TextView maintenanceStatus;
    private LinearLayout wasteReadings;
    private TextView wasteStatus;
    private Button wasteRefresh;
    private LedmMaintenance maintenance;
    private boolean hpDevice, epsonDevice, laser;
    private boolean refreshing, checkingMaintenance, runningMaintenance;

    @Override protected void onCreate(Bundle state) {
        appearance = getIntent().getStringExtra(EXTRA_APPEARANCE);
        boolean dark = "dark".equals(appearance) || ("system".equals(appearance)
                && (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES);
        palette = StudioPalette.of(dark);
        setTheme(dark ? R.style.StudioThemeDark : R.style.StudioTheme);
        super.onCreate(state);
        host = getIntent().getStringExtra(EXTRA_HOST);
        printerName = getIntent().getStringExtra(EXTRA_NAME);
        endpoint = getIntent().getStringExtra(EXTRA_ENDPOINT);
        hpDevice = getIntent().getBooleanExtra(EXTRA_HP_DEVICE, false) || isHpModel(printerName);
        epsonDevice = getIntent().getBooleanExtra(EXTRA_EPSON_DEVICE, false);
        epsonModel = getIntent().getStringExtra(EXTRA_EPSON_MODEL);
        if (PrinterWebAddress.printerHome(host, null) == null) {
            finish();
            return;
        }
        setTitle("打印机设置");
        buildUi();
    }

    private void buildUi() {
        LinearLayout shell = column();
        shell.setBackgroundColor(palette.bg);
        shell.setOnApplyWindowInsetsListener((view, insets) -> {
            int side = dp(Math.max(16, (getResources().getConfiguration().screenWidthDp - 660) / 2));
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                view.setPadding(side + bars.left, bars.top, side + bars.right, bars.bottom);
            } else {
                view.setPadding(side + insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        side + insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });

        LinearLayout header = row();
        ImageButton back = new ImageButton(this);
        back.setImageResource(R.drawable.ic_action_chevron);
        back.setImageTintList(ColorStateList.valueOf(palette.ink));
        back.setScaleX(-1f);
        back.setContentDescription("返回设备页");
        back.setBackground(ripple(palette.bg));
        back.setOnClickListener(view -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        header.addView(text("打印机设置", 22, palette.ink, true), new LinearLayout.LayoutParams(0, WRAP, 1));
        shell.addView(header, new LinearLayout.LayoutParams(MATCH, WRAP));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = column();
        content.setPadding(0, dp(8), 0, dp(18));
        scroll.addView(content, new ScrollView.LayoutParams(MATCH, WRAP));
        shell.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1));

        LinearLayout tools = card("维护与诊断");
        maintenanceActions = column();
        maintenanceStatus = text("", 13, palette.muted, false);
        maintenanceStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        maintenanceStatus.setVisibility(View.GONE);
        add(tools, maintenanceStatus, 8);
        add(tools, maintenanceActions, 0);
        showPrinterType(printerName);
        add(content, tools, 0);

        if (EpsonWasteInk.isSupportedModel(epsonModel)) {
            LinearLayout waste = card("废墨垫寿命");
            wasteStatus = text("", 13, palette.muted, false);
            wasteStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            add(waste, wasteStatus, 8);
            wasteReadings = column();
            add(waste, wasteReadings, 0);
            wasteRefresh = button("刷新废墨垫数据", false, this::refreshWasteInk);
            add(waste, wasteRefresh, 10);
            add(content, waste, 12);
        }

        LinearLayout settings = card("设备设置");
        action(settings, "设备网页", "在应用内打开打印机固件提供的设置", this::openPrinterHome);
        action(settings, "高级设置", "在打印机管理页查看网络、安全与固件选项", this::openAdvancedSettings);
        add(content, settings, 12);

        LinearLayout device = card(null);
        TextView name = text(firstText(printerName, host), 23, palette.ink, true);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        add(device, name, 0);
        model = text(host, 14, palette.muted, false);
        add(device, model, 5);
        status = text("", 14, palette.ink, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(device, status, 12);
        add(device, divider(), 12);
        supplies = column();
        add(device, supplies, 10);
        refresh = button("刷新状态", false, () -> {
            refreshPrinter();
            refreshMaintenance();
        });
        add(device, refresh, 10);
        add(content, device, 12);

        setContentView(shell);
    }

    @Override protected void onResume() {
        super.onResume();
        if (status != null) {
            refreshPrinter();
            refreshMaintenance();
            refreshWasteInk();
        }
    }

    private void refreshWasteInk() {
        if (wasteRefresh == null || !wasteRefresh.isEnabled()) return;
        wasteRefresh.setEnabled(false);
        wasteReadings.removeAllViews();
        wasteStatus.setText("正在读取废墨计数…");
        maintenanceWorker.execute(() -> {
            EpsonWasteInk.Snapshot snapshot = null;
            try (DatagramSocket socket = new DatagramSocket()) {
                android.net.Network network = PrinterNetworkRoutes.forHost(this, host).network;
                if (network != null) network.bindSocket(socket);
                InetAddress address = network == null ? InetAddress.getByName(host) : network.getByName(host);
                snapshot = EpsonWasteInk.read(epsonModel, address, socket);
            } catch (IOException | RuntimeException unavailable) {
                // A printer may be offline or its network may block SNMP responses.
            }
            EpsonWasteInk.Snapshot result = snapshot;
            runOnUiThread(() -> applyWasteInk(result));
        });
    }

    private void applyWasteInk(EpsonWasteInk.Snapshot result) {
        if (isDestroyed() || isFinishing()) return;
        wasteRefresh.setEnabled(true);
        if (result == null) {
            wasteStatus.setText("暂时无法读取废墨计数。请确认打印机开机且仍在同一网络后刷新。");
            return;
        }
        wasteStatus.setText("剩余百分比按打印机的废墨计数上限换算。");
        addWastePad("主废墨垫", result.main);
        addWastePad("无边距打印废墨垫", result.borderless);
    }

    private void addWastePad(String name, EpsonWasteInk.Pad pad) {
        add(wasteReadings, text(name, 14, palette.ink, true), 10);
        double remaining = pad.remainingPercent();
        String amounts = getString(R.string.printer_waste_percent, pad.usedPercent(), remaining);
        add(wasteReadings, text(amounts, 13, remaining <= 15 ? palette.warning : palette.muted, false), 3);
    }

    private void refreshPrinter() {
        if (refreshing) return;
        if (endpoint == null) {
            status.setText("请打开设备管理页查看打印状态与耗材。");
            refresh.setVisibility(View.GONE);
            supplies.setVisibility(View.GONE);
            return;
        }
        refreshing = true;
        refresh.setEnabled(false);
        status.setText("正在读取设备状态…");
        worker.execute(() -> {
            try {
                android.net.Network network = PrinterNetworkRoutes.forHost(this, host).network;
                PrinterTls printerTls = new PrinterTls(this);
                IppPrinterProbe.Result result = new IppPrinterProbe(endpoint,
                        url -> printerTls.open(url, network)).probe();
                runOnUiThread(() -> applyStatus(result));
            } catch (Exception error) {
                runOnUiThread(() -> applyStatus(null));
            }
        });
    }

    private void applyStatus(IppPrinterProbe.Result result) {
        if (isDestroyed() || isFinishing()) return;
        refreshing = false;
        refresh.setEnabled(true);
        latest = result;
        supplies.removeAllViews();
        supplies.setVisibility(View.VISIBLE);
        if (result == null) {
            status.setText("未能读取设备状态。确认打印机开机且仍在同一网络后重试。");
            supplies.setVisibility(View.GONE);
            return;
        }

        String make = result.makeAndModel;
        if (make != null && !make.trim().isEmpty()) {
            model.setText(getString(R.string.printer_model_and_host, make, host));
        }
        showPrinterType(firstText(make, printerName) + " " + result.name);
        if (!hpDevice && isHpModel(make)) {
            hpDevice = true;
            refreshMaintenance();
        }
        status.setText(statusText(result));
        if (result.supplies.isEmpty()) {
            add(supplies, text("耗材余量可在打印机管理页查看。", 13, palette.muted, false), 0);
        } else {
            add(supplies, text("耗材余量", 14, palette.ink, true), 0);
            for (IppPrinterProbe.Supply supply : result.supplies) addSupply(supply);
        }
        URI supplyPage = sameDevicePage(result.suppliesInfoUrl);
        if (supplyPage != null) add(supplies, button("打开耗材页面", false, () -> openWeb(supplyPage)), 8);
    }

    private void showPrinterType(String modelName) {
        laser = modelName != null && modelName.toLowerCase(Locale.ROOT).contains("laserjet");
        showMaintenanceActions();
    }

    private static boolean isHpModel(String name) {
        return name != null && name.trim().toLowerCase(Locale.ROOT).matches("(hp|hewlett[- ]packard)\\s+.+");
    }

    private void refreshMaintenance() {
        if (!hpDevice || checkingMaintenance || runningMaintenance) return;
        checkingMaintenance = true;
        showMaintenanceActions();
        maintenanceWorker.execute(() -> {
            LedmMaintenance available = null;
            try {
                android.net.Network network = PrinterNetworkRoutes.forHost(this, host).network;
                PrinterTls tls = new PrinterTls(this);
                URI secure = PrinterWebAddress.secureHome(host);
                boolean preferSecure = (endpoint != null && endpoint.startsWith("ipps:"))
                        || tls.hasConfirmedCertificate(secure.toURL());
                URI home = preferSecure ? secure : PrinterWebAddress.printerHome(host, null);
                available = LedmMaintenance.probe(home, url -> tls.open(url, network));
                if (available == null && !preferSecure && !Thread.currentThread().isInterrupted()) {
                    available = LedmMaintenance.probe(secure, url -> tls.open(url, network));
                }
            } catch (IOException | RuntimeException unavailable) {
                // Device-hosted maintenance remains available from the management page.
            }
            LedmMaintenance result = available;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                maintenance = result;
                checkingMaintenance = false;
                showMaintenanceActions();
            });
        });
    }

    private void showMaintenanceActions() {
        maintenanceActions.removeAllViews();
        if (checkingMaintenance || runningMaintenance) {
            add(maintenanceActions, text(checkingMaintenance ? "正在读取设备维护能力…" : "正在发送维护操作…",
                    13, palette.muted, false), 10);
            return;
        }
        if (epsonDevice) {
            action(maintenanceActions, "清洁喷头", "处理断线或缺色", () ->
                    confirmEpson(EpsonMaintenance.Action.CLEAN_HEAD, "清洁喷头", "打印机将执行一次喷头清洁。"));
            action(maintenanceActions, "打印喷嘴检查页", "检查是否有断线或缺色", () ->
                    confirmEpson(EpsonMaintenance.Action.NOZZLE_CHECK, "打印喷嘴检查页", "请在打印机中装入普通白纸。"));
        } else {
            maintenanceAction(LedmMaintenance.Action.CLEAN, laser ? "清洁组件" : "清洁喷头",
                    laser ? "清洁定影器或打印清洁页" : "处理条纹、缺色或断线",
                    laser ? "在设备网页的「工具」或「维护」中查找清洁页或清洁定影器。"
                            : "在设备网页的「工具」或「维护」中查找清洁打印头。");
            maintenanceAction(LedmMaintenance.Action.DIAGNOSTIC, "打印质量诊断页", "检查条纹、缺色与对齐情况",
                    "在设备网页的「工具」或「报告」中查找喷嘴检查或打印质量报告。");
        }
        maintenanceAction(LedmMaintenance.Action.ALIGN, "校准与对齐", "对齐打印头或校准输出",
                "在设备网页的「工具」或「维护」中查找校准或对齐打印头。");
    }

    private void maintenanceAction(LedmMaintenance.Action kind, String title, String details, String webSteps) {
        LedmMaintenance driver = maintenance;
        if (driver != null && driver.supports(kind)) {
            action(maintenanceActions, title, details, () -> confirmMaintenance(driver, kind, title));
        } else {
            action(maintenanceActions, title, "打开设备网页 · " + details, () -> guide(title, webSteps));
        }
    }

    private void confirmMaintenance(LedmMaintenance driver, LedmMaintenance.Action kind, String title) {
        if (driver != maintenance) return;
        confirmMaintenance(title, "请在 " + firstText(printerName, host) + " 中装入普通白纸。", () -> {
            driver.run(kind);
            String outcome = "打印机已接收「" + title + "」请求。";
            if (kind == LedmMaintenance.Action.ALIGN && driver.manualScanAfterAlignment) {
                outcome += "请按设备提示将校准页放到扫描玻璃上完成校准。";
            }
            return outcome;
        });
    }

    private void confirmEpson(EpsonMaintenance.Action kind, String title, String prompt) {
        confirmMaintenance(title, prompt, () -> {
            android.net.Network network = PrinterNetworkRoutes.forHost(this, host).network;
            PrinterTls tls = new PrinterTls(this);
            String model = EpsonWebIdentity.probe(host, url -> tls.open(url, network));
            if (!EpsonMaintenance.isSupportedModel(model)) throw new IOException("无法确认设备型号，请返回设备页重新连接。");
            EpsonMaintenance.send(kind, () -> PrinterNetworkRoutes.connectSocket(network, host, 9100, 4_000));
            return "已发送「" + title + "」命令。请查看打印机状态。";
        });
    }

    private interface MaintenanceOperation { String run() throws IOException; }

    private void confirmMaintenance(String title, String prompt, MaintenanceOperation operation) {
        if (runningMaintenance || checkingMaintenance) return;
        new AlertDialog.Builder(this).setTitle(title).setMessage(prompt)
                .setNegativeButton("取消", null)
                .setPositiveButton("开始", (dialog, which) -> runMaintenance(operation)).show();
    }

    private void runMaintenance(MaintenanceOperation operation) {
        if (runningMaintenance || checkingMaintenance) return;
        runningMaintenance = true;
        maintenanceStatus.setVisibility(View.GONE);
        showMaintenanceActions();
        maintenanceWorker.execute(() -> {
            String message;
            boolean failed;
            try {
                message = operation.run();
                failed = false;
            } catch (IOException | RuntimeException problem) {
                message = firstText(problem.getLocalizedMessage(), "无法执行维护操作。");
                failed = true;
            }
            String result = message;
            boolean error = failed;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                runningMaintenance = false;
                maintenanceStatus.setText(result);
                maintenanceStatus.setTextColor(error ? palette.warning : palette.ink);
                maintenanceStatus.setVisibility(View.VISIBLE);
                showMaintenanceActions();
                if (!error) refreshPrinter();
            });
        });
    }

    private void addSupply(IppPrinterProbe.Supply supply) {
        LinearLayout line = row();
        TextView name = text(firstText(supply.name, "耗材"), 13, palette.muted, false);
        line.addView(name, new LinearLayout.LayoutParams(0, WRAP, 1));
        String value = supply.percent < 0 ? "未知" : getString(R.string.printer_supply_percent, supply.percent);
        line.addView(text(value, 13, palette.ink, true));
        add(supplies, line, 8);
        if (supply.percent >= 0) {
            ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(100);
            bar.setProgress(supply.percent);
            bar.setProgressTintList(ColorStateList.valueOf(supply.percent <= 15 ? palette.warning : palette.accent));
            bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            add(supplies, bar, 2);
        }
    }

    private static String statusText(IppPrinterProbe.Result result) {
        Set<String> labels = new LinkedHashSet<>();
        switch (result.state) {
            case 3: labels.add("空闲"); break;
            case 4: labels.add("正在处理"); break;
            case 5: labels.add("已停止"); break;
            default: labels.add("设备在线"); break;
        }
        if (!result.acceptingJobs) labels.add("暂停接收任务");
        for (String reported : result.stateReasons) {
            String reason = reported.replaceFirst("-(report|warning|error)$", "");
            switch (reason) {
                case "media-empty": case "media-needed": labels.add("缺纸"); break;
                case "media-jam": labels.add("卡纸"); break;
                case "door-open": case "cover-open": labels.add("盖板打开"); break;
                case "marker-supply-low": case "toner-low": labels.add("耗材不足"); break;
                case "marker-supply-empty": case "toner-empty": labels.add("耗材用尽"); break;
                case "output-area-full": labels.add("出纸区已满"); break;
                case "moving-to-paused": case "paused": labels.add("已暂停"); break;
                default: break;
            }
        }
        return TextUtils.join(" · ", labels);
    }

    private void guide(String title, String steps) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(steps)
                .setPositiveButton("打开设备网页", (dialog, which) -> openPrinterHome())
                .setNegativeButton("取消", null).show();
    }

    private URI sameDevicePage(String address) {
        return PrinterWebAddress.sameDeviceWebUrl(address, host, latest == null ? null : latest.endpoint);
    }

    private void openAdvancedSettings() {
        new AlertDialog.Builder(this).setTitle("高级设置")
                .setMessage("在应用内打开当前打印机的管理页。仅启用 HTTPS 的机型可以选择「使用 HTTPS」。")
                .setPositiveButton("打开管理页", (dialog, which) -> openPrinterHome())
                .setNeutralButton("使用 HTTPS", (dialog, which) -> openWeb(PrinterWebAddress.secureHome(host)))
                .setNegativeButton("取消", null).show();
    }

    private void openPrinterHome() {
        URI devicePage = latest == null ? null : sameDevicePage(latest.moreInfoUrl);
        if (devicePage != null) {
            openWeb(devicePage);
            return;
        }
        URI secure = PrinterWebAddress.secureHome(host);
        try {
            if (new PrinterTls(this).hasConfirmedCertificate(secure.toURL())) {
                openWeb(secure);
                return;
            }
        } catch (IOException ignored) { }
        openWeb(PrinterWebAddress.printerHome(host, null));
    }

    private void openWeb(URI address) {
        PrinterWebActivity.open(this, address, appearance);
    }

    @Override protected void onDestroy() {
        worker.shutdownNow();
        maintenanceWorker.shutdownNow();
        super.onDestroy();
    }

    private LinearLayout card(String title) {
        LinearLayout card = column();
        card.setPadding(dp(15), dp(14), dp(15), dp(14));
        card.setBackground(shape(palette.surface, 17, palette.edge));
        if (title != null) add(card, text(title, 18, palette.ink, true), 0);
        return card;
    }

    private void action(LinearLayout card, String title, String detail, Runnable action) {
        LinearLayout item = row();
        item.setMinimumHeight(dp(56));
        item.setPadding(dp(9), dp(8), dp(7), dp(8));
        item.setBackground(ripple(palette.bg));
        item.setFocusable(true);
        item.setOnClickListener(view -> action.run());
        LinearLayout labels = column();
        add(labels, text(title, 15, palette.ink, true), 0);
        add(labels, text(detail, 13, palette.muted, false), 3);
        item.addView(labels, new LinearLayout.LayoutParams(0, WRAP, 1));
        android.widget.ImageView chevron = new android.widget.ImageView(this);
        chevron.setImageResource(R.drawable.ic_action_chevron);
        chevron.setImageTintList(ColorStateList.valueOf(palette.accent));
        chevron.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        item.addView(chevron, new LinearLayout.LayoutParams(dp(23), dp(23)));
        add(card, item, 6);
    }

    private Button button(String title, boolean primary, Runnable action) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        button.setTextColor(primary ? palette.primaryText : palette.accent);
        button.setBackground(ripple(primary ? palette.accent : palette.tint));
        button.setStateListAnimator(null);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private View divider() {
        View divider = new View(this);
        divider.setMinimumHeight(dp(1));
        divider.setBackgroundColor(palette.edge);
        return divider;
    }

    private TextView text(String label, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private RippleDrawable ripple(int fill) {
        return new RippleDrawable(ColorStateList.valueOf(palette.ripple), shape(fill, 10, 0), null);
    }

    private GradientDrawable shape(int fill, int radius, int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        if (stroke != 0) shape.setStroke(dp(1), stroke);
        return shape;
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private LinearLayout row() {
        LinearLayout view = new LinearLayout(this);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private void add(LinearLayout parent, View child, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.topMargin = dp(top);
        parent.addView(child, params);
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static String firstText(String preferred, String fallback) {
        return preferred == null || preferred.trim().isEmpty() ? fallback : preferred;
    }
}
