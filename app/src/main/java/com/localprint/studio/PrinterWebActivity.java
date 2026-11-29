package com.localprint.studio;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.net.Uri;
import android.net.http.SslCertificate;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.SslErrorHandler;
import android.webkit.WebBackForwardList;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Locale;

/** Opens the selected printer's own Web Config or EWS within the application. */
public final class PrinterWebActivity extends Activity {
    private static final String EXTRA_ADDRESS = "printerWebAddress";
    private static final String EXTRA_APPEARANCE = "printerWebAppearance";
    private static final int MATCH = LinearLayout.LayoutParams.MATCH_PARENT;
    private static final int WRAP = LinearLayout.LayoutParams.WRAP_CONTENT;

    private StudioPalette palette;
    private PrinterOrigin origin;
    private PrinterTls printerTls;
    private WebView webView;
    private TextView addressLabel;
    private TextView status;
    private ProgressBar progress;
    private String currentAddress;
    private volatile boolean secureNavigation;

    static void open(Activity activity, URI address) {
        open(activity, address, activity.getPreferences(MODE_PRIVATE).getString("appearance", "light"));
    }

    static void open(Activity activity, URI address, String appearance) {
        if (PrinterOrigin.of(address) == null) return;
        activity.startActivity(new Intent(activity, PrinterWebActivity.class)
                .putExtra(EXTRA_ADDRESS, address.toASCIIString())
                .putExtra(EXTRA_APPEARANCE, appearance));
    }

    @Override protected void onCreate(Bundle state) {
        String appearance = getIntent().getStringExtra(EXTRA_APPEARANCE);
        boolean dark = "dark".equals(appearance) || ("system".equals(appearance)
                && (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES);
        palette = StudioPalette.of(dark);
        setTheme(dark ? R.style.StudioThemeDark : R.style.StudioTheme);
        super.onCreate(state);

        currentAddress = getIntent().getStringExtra(EXTRA_ADDRESS);
        origin = PrinterOrigin.of(parse(currentAddress));
        if (origin == null) {
            finish();
            return;
        }
        printerTls = new PrinterTls(this);
        secureNavigation = origin.secure;
        if (state != null) {
            String restored = state.getString(EXTRA_ADDRESS);
            if (origin.allows(parse(restored), state.getBoolean("secureNavigation"))) {
                currentAddress = restored;
                secureNavigation = state.getBoolean("secureNavigation");
            }
        }
        setTitle("设备网页");
        buildUi();
        load(currentAddress);
    }

    private void buildUi() {
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(palette.bg);
        shell.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(8), 0, dp(8), 0);
        Button close = button("关闭", this::finish);
        header.addView(close, new LinearLayout.LayoutParams(WRAP, dp(48)));
        addressLabel = new TextView(this);
        addressLabel.setTextColor(palette.ink);
        addressLabel.setTextSize(16);
        addressLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        addressLabel.setSingleLine(true);
        addressLabel.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        addressLabel.setGravity(Gravity.CENTER);
        addressLabel.setPadding(dp(8), 0, dp(8), 0);
        header.addView(addressLabel, new LinearLayout.LayoutParams(0, WRAP, 1));
        Button reload = button("刷新", () -> load(currentAddress));
        header.addView(reload, new LinearLayout.LayoutParams(WRAP, dp(48)));
        shell.addView(header, new LinearLayout.LayoutParams(MATCH, WRAP));

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setIndeterminateTintList(ColorStateList.valueOf(palette.accent));
        progress.setVisibility(View.GONE);
        shell.addView(progress, new LinearLayout.LayoutParams(MATCH, dp(3)));

        status = new TextView(this);
        status.setTextColor(palette.ink);
        status.setTextSize(14);
        status.setPadding(dp(16), dp(10), dp(16), dp(10));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setVisibility(View.GONE);
        shell.addView(status, new LinearLayout.LayoutParams(MATCH, WRAP));

        webView = new WebView(this);
        configureWebView();
        shell.addView(webView, new LinearLayout.LayoutParams(MATCH, 0, 1));
        setContentView(shell);
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        // Printer firmware uses scripts for its menus and settings forms.
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false);
        webView.setWebViewClient(new DeviceWebClient());
    }

    private final class DeviceWebClient extends WebViewClient {
        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if (allowed(request.getUrl())) return false;
            if (request.isForMainFrame()) report("仅可打开当前打印机的设备网页。");
            return true;
        }

        @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            if (allowed(request.getUrl())) return null;
            return new WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                    Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
        }

        @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) {
            URI address = parse(url);
            if (!origin.allows(address, secureNavigation)) {
                view.stopLoading();
                report("仅可打开当前打印机的设备网页。");
                return;
            }
            currentAddress = url;
            if ("https".equalsIgnoreCase(address.getScheme())) secureNavigation = true;
            updateAddress(address);
            status.setVisibility(View.GONE);
            setLoading(true);
        }

        @Override public void onPageFinished(WebView view, String url) {
            if (url.equals(currentAddress)) setLoading(false);
        }

        @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (request.isForMainFrame()) {
                report("无法打开打印机网页。请确认打印机已开机且当前网络可访问设备。");
            }
        }

        @SuppressWarnings("WebViewClientOnReceivedSslError")
        @Override public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
            URI address = parse(error.getUrl());
            if (origin.allows(address, secureNavigation) && acceptConfirmedCertificate(address, error)) {
                handler.proceed();
                return;
            }
            handler.cancel();
            if (error.getUrl().equals(currentAddress)) {
                report("设备网页的 HTTPS 证书未通过校验。请在设备页的连接诊断中核对打印机证书。");
            }
        }
    }

    private boolean acceptConfirmedCertificate(URI address, SslError error) {
        if (error.hasError(SslError.SSL_INVALID) || error.hasError(SslError.SSL_DATE_INVALID)
                || error.hasError(SslError.SSL_EXPIRED) || error.hasError(SslError.SSL_NOTYETVALID)) return false;
        try {
            SslCertificate ssl = error.getCertificate();
            if (ssl == null) return false;
            X509Certificate leaf;
            if (Build.VERSION.SDK_INT >= 29) {
                leaf = ssl.getX509Certificate();
            } else {
                Bundle saved = SslCertificate.saveState(ssl);
                byte[] encoded = saved == null ? null : saved.getByteArray("x509-certificate");
                if (encoded == null) return false;
                leaf = (X509Certificate) CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(encoded));
            }
            return printerTls.isConfirmedCertificate(address.toURL(), leaf);
        } catch (java.io.IOException | java.security.cert.CertificateException invalid) {
            return false;
        }
    }

    private boolean allowed(Uri address) {
        return origin.allows(parse(address.toString()), secureNavigation);
    }

    private void load(String target) {
        URI address = parse(target);
        if (!origin.allows(address, secureNavigation)) return;
        updateAddress(address);
        status.setVisibility(View.GONE);
        setLoading(true);
        webView.loadUrl(address.toASCIIString());
    }

    private void updateAddress(URI address) {
        int port = address.getPort();
        addressLabel.setText(address.getScheme() + "://" + address.getHost()
                + (port < 0 ? "" : ":" + port));
    }

    private void setLoading(boolean loading) {
        progress.setVisibility(loading ? View.VISIBLE : View.GONE);
    }

    private void report(String message) {
        status.setText(message);
        status.setVisibility(View.VISIBLE);
        setLoading(false);
    }

    private Button button(String title, Runnable action) {
        Button button = new Button(this);
        button.setText(title);
        button.setTextColor(palette.accent);
        button.setAllCaps(false);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    @Override public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            WebBackForwardList history = webView.copyBackForwardList();
            int previous = history.getCurrentIndex() - 1;
            if (previous >= 0 && origin.allows(parse(history.getItemAtIndex(previous).getUrl()), secureNavigation)) {
                status.setVisibility(View.GONE);
                webView.goBack();
                return;
            }
        }
        finish();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString(EXTRA_ADDRESS, currentAddress);
        out.putBoolean("secureNavigation", secureNavigation);
    }

    @Override protected void onDestroy() {
        if (webView != null) {
            webView.stopLoading();
            webView.clearSslPreferences();
            android.view.ViewParent parent = webView.getParent();
            if (parent instanceof android.view.ViewGroup) ((android.view.ViewGroup) parent).removeView(webView);
            webView.destroy();
        }
        super.onDestroy();
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static URI parse(String address) {
        if (address == null) return null;
        try {
            return new URI(address);
        } catch (URISyntaxException invalid) {
            return null;
        }
    }

    private static final class PrinterOrigin {
        final String host;
        final int port;
        final boolean secure;

        private PrinterOrigin(String host, int port, boolean secure) {
            this.host = host;
            this.port = port;
            this.secure = secure;
        }

        static PrinterOrigin of(URI address) {
            if (address == null || address.getHost() == null || address.getRawUserInfo() != null) return null;
            boolean secure = "https".equalsIgnoreCase(address.getScheme());
            if (!secure && !"http".equalsIgnoreCase(address.getScheme())) return null;
            int port = address.getPort();
            if (port == 0 || port > 65535) return null;
            if (port < 0) port = secure ? 443 : 80;
            return new PrinterOrigin(address.getHost().toLowerCase(Locale.ROOT), port, secure);
        }

        boolean allows(URI address, boolean upgraded) {
            PrinterOrigin request = of(address);
            if (request == null || !host.equals(request.host)) return false;
            if (!request.secure) return !secure && !upgraded && request.port == port;
            if (secure || port != 80) return request.port == port;
            return request.port == 443;
        }
    }
}
