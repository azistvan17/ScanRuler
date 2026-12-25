// SPDX-License-Identifier: AGPL-3.0-only
package io.github.azistvan17.scanruler;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocketFactory;
import javax.security.auth.x500.X500Principal;

/**
 * The Android shell: one WebView running the bundled web app, offline.
 *
 * The app is served from the APK's assets under a made-up HTTPS origin
 * (https://scanruler.local), intercepted here, so module workers, WASM and
 * IndexedDB all behave as they do on the real site — a file:// page would
 * break every one of them. The response headers mirror public/_headers,
 * including the looser policy for the workers whose Emscripten bindings are
 * generated with new Function.
 *
 * Two bridges to the device: the document picker for opening scans (the
 * page's own file inputs, through onShowFileChooser) and
 * window.ScanRulerAndroid for saving exports, which a WebView cannot
 * download by itself. External links open in the browser.
 */
public class MainActivity extends Activity {

    private static final String TAG = "ScanRuler";
    private static final String ORIGIN_HOST = "scanruler.local";
    private static final String START_URL = "https://" + ORIGIN_HOST + "/";
    private static final String ASSET_ROOT = "www";
    private static final int REQUEST_OPEN_FILES = 1;

    // The policies from public/_headers, kept in step by hand: the page
    // stays strict, the named workers get 'unsafe-eval'.
    private static final String CSP_PAGE =
            "default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; "
                    + "worker-src 'self' blob:; style-src 'self' 'unsafe-inline'; "
                    + "img-src 'self' data: blob:; font-src 'self' data:; "
                    // http:/ws: beyond loopback are the agent connection to
                    // a host the person entered in Settings (bridge.ts);
                    // the page itself is bundled, and navigation away from
                    // it goes to the browser, never into this WebView.
                    + "connect-src 'self' https: wss: data: blob: http: ws:; "
                    + "media-src 'self' blob:; object-src 'none'; base-uri 'self'; "
                    + "form-action 'self'; frame-ancestors 'none'";
    private static final String CSP_WORKER =
            "default-src 'self'; script-src 'self' 'wasm-unsafe-eval' 'unsafe-eval'; "
                    + "connect-src 'self' data: blob:; object-src 'none'; base-uri 'self'";
    private static final String[] EVAL_WORKERS = {
            "meshWorker-", "solidRetryWorker-", "reWorker-", "reHelperWorker-"
    };

    // The chassis grey the page paints first (index.html, themes.xml): the
    // strips behind the status and navigation bars, and the WebView's own
    // surface while it resizes, are this colour and never black.
    private static final int CHASSIS = Color.rgb(0xe7, 0xe6, 0xe1);
    // The same chassis with the lights off (--chassis in styles.css,
    // dark): the page tells the shell which one it is wearing.
    private static final int CHASSIS_DARK = Color.rgb(0x1b, 0x1d, 0x20);

    private FrameLayout root;
    private WebView webView;
    private ValueCallback<Uri[]> fileChooserCallback;
    private LocalMcpServer localMcp;
    private String localMcpToken;
    private String localMcpFingerprint;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Measuring takes a while and both hands are on the part.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        drawEdgeToEdge();

        webView = new WebView(this);
        webView.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        webView.setBackgroundColor(CHASSIS);

        // The insets land as padding on the root, not on the WebView: a
        // WebView does not offset its page for its own padding, so the top
        // bar would slide under the status bar. The root's chassis
        // background is what shows through the transparent system bars.
        root = new FrameLayout(this);
        root.setBackgroundColor(CHASSIS);
        root.addView(webView);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            applyInsets(view, insets);
            return insets;
        });
        setContentView(root);
        root.requestApplyInsets();

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        // Settings live in localStorage, the recovery copy in IndexedDB.
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        // The page never zooms (see index.html): a pinch belongs to the
        // 3D viewport, which handles it itself.
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        // The agent connection to a host entered in Settings is plain
        // ws:// unless that host is written wss:// — from this https page
        // that is mixed content, which the WebView would otherwise turn
        // away. The page is the bundled app and nothing else ever loads
        // in here (links out go to the browser), and the connection is
        // switched on by hand and presents the pairing token; a wss://
        // host needs none of this and is the way over any network the
        // person does not own.
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        // The shell is the app, not a browser, and says so. With the
        // WebView's browser user agent, a free tunnel in front of the
        // agent's server (Pinggy) answers the agent connection with its
        // "caution" page instead of passing it through — the hello fetch
        // and the socket alike — so the link waits forever. Nothing in
        // the bundled page reads the user agent beyond telling a Mac
        // keyboard from the rest, which this leaves alone.
        settings.setUserAgentString("ScanRuler-Android");
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        // The info clips play when their card opens.
        settings.setMediaPlaybackRequiresUserGesture(false);
        // A desktop-width layout is the app's own business (it folds its
        // top bar by measured width); the viewport meta decides.
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(false);

        webView.addJavascriptInterface(new AndroidBridge(), "ScanRulerAndroid");
        webView.setWebViewClient(new ShellClient());
        webView.setWebChromeClient(new ShellChromeClient());
        startLocalMcp();
        webView.loadUrl(START_URL);
    }

    /**
     * The on-phone MCP server (LocalMcpServer): a model running on this
     * phone reaches ScanRuler over loopback HTTPS, and the page connects
     * to the same server over loopback WebSocket once the person switches
     * the agent connection on with the pairing Settings shows. The token
     * is made once and kept in the app's preferences; the certificate is
     * made once in the Android keystore, self-signed, and pinned by the
     * client by its fingerprint — an Android MCP client may refuse
     * cleartext even to 127.0.0.1, and no CA signs for loopback. Fail-soft
     * like the window dressing: a server that cannot start (the port held
     * by a scanruler-mcp relayed in, say) never keeps the instrument from
     * opening, and Settings then shows no on-phone pairing.
     */
    private void startLocalMcp() {
        try {
            SharedPreferences prefs = getSharedPreferences("local-mcp", MODE_PRIVATE);
            localMcpToken = prefs.getString("token", null);
            if (localMcpToken == null) {
                byte[] raw = new byte[24];
                new SecureRandom().nextBytes(raw);
                localMcpToken = Base64.encodeToString(raw,
                        Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
                prefs.edit().putString("token", localMcpToken).apply();
            }
            SSLServerSocketFactory tls = localMcpTls();
            localMcp = new LocalMcpServer(localMcpToken,
                    ExportProvider.exportsDir(getCacheDir()),
                    line -> Log.i(TAG, line), tls);
            localMcp.start();
        } catch (Exception e) {
            Log.w(TAG, "on-phone MCP did not start; opening anyway", e);
            localMcp = null;
            localMcpFingerprint = null;
        }
    }

    /** The keystore certificate's TLS factory, making the key on first
     *  use, and its SHA-256 fingerprint for the client to pin. */
    private SSLServerSocketFactory localMcpTls() throws Exception {
        // EC, not RSA: TLS 1.3 signs the handshake with RSA-PSS only, and
        // Conscrypt signs precomputed digests (NONEwithECDSA), so an RSA
        // keystore key restricted to PKCS#1/SHA-256 cannot complete the
        // handshake at all — the client saw SSLHandshakeException before
        // the pin was ever compared. DIGEST_NONE lets Conscrypt hand the
        // keystore the digest it already made; DIGEST_SHA256 covers the
        // certificate's own signature. The android6 RSA key is deleted so
        // the key manager cannot pick it, and the fingerprint changes.
        String alias = "scanruler-local-mcp-ec";
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (keyStore.containsAlias("scanruler-local-mcp")) {
            keyStore.deleteEntry("scanruler-local-mcp");
        }
        if (!keyStore.containsAlias(alias)) {
            Calendar until = Calendar.getInstance();
            until.add(Calendar.YEAR, 10);
            KeyPairGenerator generator = KeyPairGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
            generator.initialize(new KeyGenParameterSpec.Builder(
                    alias, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                    .setCertificateSubject(new X500Principal("CN=127.0.0.1"))
                    .setCertificateSerialNumber(BigInteger.ONE)
                    .setCertificateNotBefore(new Date(System.currentTimeMillis() - 300_000))
                    .setCertificateNotAfter(until.getTime())
                    .build());
            generator.generateKeyPair();
        }
        Certificate certificate = keyStore.getCertificate(alias);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
        StringBuilder fingerprint = new StringBuilder();
        for (byte b : digest) {
            fingerprint.append(String.format("%02x", b));
        }
        localMcpFingerprint = fingerprint.toString();
        KeyManagerFactory keys = KeyManagerFactory.getInstance(
                KeyManagerFactory.getDefaultAlgorithm());
        keys.init(keyStore, null);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        return context.getServerSocketFactory();
    }

    /**
     * The window fills the display and the system bars are transparent
     * over the chassis, instead of the black strip a foldable otherwise
     * paints above an app that never claims the area. The page itself
     * stays clear of the bars through the root's inset padding, so the
     * top bar sits right below the status bar in either orientation.
     * Dark bar icons: the chassis is light in the theme the shell paints.
     */
    private void drawEdgeToEdge() {
        // Cosmetic only: the instrument must open even if a vendor's
        // window dressing throws (the android2 build reportedly did not
        // open at all on the foldable it was made for). A failure here
        // leaves the theme's bars, never a dead app.
        try {
            Window window = getWindow();
            window.setStatusBarColor(Color.TRANSPARENT);
            window.setNavigationBarColor(Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= 28) {
                // The camera cutout is part of the chassis, not a black notch
                // cut out of it, on the short edges either way the phone lies.
                window.getAttributes().layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            if (Build.VERSION.SDK_INT >= 29) {
                // No scrim of the system's own behind the bars: the chassis is
                // already the colour the page would paint there.
                window.setStatusBarContrastEnforced(false);
                window.setNavigationBarContrastEnforced(false);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(false);
            }
            setLightBarIcons(true);
        } catch (RuntimeException e) {
            Log.w(TAG, "edge-to-edge dressing failed; opening anyway", e);
        }
    }

    /** Dark icons on the light chassis, light icons on the dark one. */
    private void setLightBarIcons(boolean light) {
        try {
            setLightBarIconsOrThrow(light);
        } catch (RuntimeException e) {
            Log.w(TAG, "bar icon dressing failed; carrying on", e);
        }
    }

    private void setLightBarIconsOrThrow(boolean light) {
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            // Fully qualified: the class is API 30, the shell runs from 26.
            if (window.getInsetsController() != null) {
                int lightBars = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                window.getInsetsController().setSystemBarsAppearance(
                        light ? lightBars : 0, lightBars);
            }
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (light) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                        | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            window.getDecorView().setSystemUiVisibility(flags);
        }
    }

    /**
     * Pad the root by the system bars and the cutout, and by the keyboard
     * while it is up, so the instrument always ends at the display's
     * edges and never under a bar. This runs again on every rotation and
     * fold, where the insets move to different edges.
     */
    private void applyInsets(View view, WindowInsets insets) {
        try {
            applyInsetsOrThrow(view, insets);
        } catch (RuntimeException e) {
            // Padding is cosmetic; a failure leaves the previous padding.
            Log.w(TAG, "inset padding failed; carrying on", e);
        }
    }

    private void applyInsetsOrThrow(View view, WindowInsets insets) {
        int left;
        int top;
        int right;
        int bottom;
        if (Build.VERSION.SDK_INT >= 30) {
            int barTypes = WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout();
            left = insets.getInsets(barTypes).left;
            top = insets.getInsets(barTypes).top;
            right = insets.getInsets(barTypes).right;
            bottom = Math.max(insets.getInsets(barTypes).bottom,
                    insets.getInsets(WindowInsets.Type.ime()).bottom);
        } else {
            left = insets.getSystemWindowInsetLeft();
            top = insets.getSystemWindowInsetTop();
            right = insets.getSystemWindowInsetRight();
            bottom = insets.getSystemWindowInsetBottom();
        }
        if (view.getPaddingLeft() != left || view.getPaddingTop() != top
                || view.getPaddingRight() != right || view.getPaddingBottom() != bottom) {
            view.setPadding(left, top, right, bottom);
        }
    }

    /**
     * Rotation and folding are handled here (configChanges in the
     * manifest) so the loaded scan survives them. Handling the change
     * means owing the layout a push: on a foldable the inset listener
     * does not always re-fire for the new edges, and the WebView can
     * keep measuring itself for the old ones, leaving the instrument
     * short of the display's edge. Re-apply the insets, force the
     * remeasure, and tell the page, whose canvas follows resize.
     */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        try {
            if (root != null) {
                root.requestApplyInsets();
                root.requestLayout();
            }
            if (webView != null) {
                webView.requestLayout();
                webView.post(() -> {
                    webView.requestLayout();
                    webView.evaluateJavascript(
                            "window.dispatchEvent(new Event('resize'))", null);
                });
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "resize push failed; carrying on", e);
        }
    }

    @Override
    protected void onPause() {
        webView.onPause();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        webView.onResume();
    }

    @Override
    protected void onDestroy() {
        if (localMcp != null) {
            localMcp.stop();
        }
        webView.destroy();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_OPEN_FILES || fileChooserCallback == null) {
            return;
        }
        Uri[] result = null;
        if (resultCode == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int count = data.getClipData().getItemCount();
                result = new Uri[count];
                for (int i = 0; i < count; i++) {
                    result[i] = data.getClipData().getItemAt(i).getUri();
                }
            } else if (data.getData() != null) {
                result = new Uri[]{data.getData()};
            }
        }
        fileChooserCallback.onReceiveValue(result);
        fileChooserCallback = null;
    }

    /** Serves the bundled app and sends everything else to the browser. */
    private class ShellClient extends WebViewClient {

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri url = request.getUrl();
            if (ORIGIN_HOST.equals(url.getHost())) {
                return false;
            }
            // The GitHub mark, the store, PayPal: not pages for this shell.
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, url));
            } catch (ActivityNotFoundException e) {
                Log.w(TAG, "no browser for " + url, e);
            }
            return true;
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri url = request.getUrl();
            if (!ORIGIN_HOST.equals(url.getHost())) {
                return null;
            }
            String path = url.getPath();
            if (path == null || path.equals("/")) {
                path = "/index.html";
            }
            // A path with no extension is a page route, not a file.
            String last = path.substring(path.lastIndexOf('/') + 1);
            if (!last.contains(".")) {
                path = "/index.html";
            }
            if (path.contains("..")) {
                return notFound();
            }
            try {
                InputStream body = getAssets().open(ASSET_ROOT + path);
                return new WebResourceResponse(mimeType(path), null, 200, "OK",
                        headers(path), body);
            } catch (IOException e) {
                Log.w(TAG, "asset missing: " + path);
                return notFound();
            }
        }

        private WebResourceResponse notFound() {
            return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                    headers("/index.html"),
                    new ByteArrayInputStream("Not found".getBytes(StandardCharsets.UTF_8)));
        }

        private Map<String, String> headers(String path) {
            Map<String, String> headers = new HashMap<>();
            headers.put("Content-Security-Policy", isEvalWorker(path) ? CSP_WORKER : CSP_PAGE);
            headers.put("X-Content-Type-Options", "nosniff");
            headers.put("Referrer-Policy", "strict-origin-when-cross-origin");
            // Local assets: always the bundled copy, never a stale cache
            // from before an app update.
            headers.put("Cache-Control", "no-store");
            return headers;
        }

        private boolean isEvalWorker(String path) {
            String name = path.substring(path.lastIndexOf('/') + 1);
            for (String prefix : EVAL_WORKERS) {
                if (name.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }

        private String mimeType(String path) {
            int dot = path.lastIndexOf('.');
            String ext = dot < 0 ? "" : path.substring(dot + 1).toLowerCase();
            switch (ext) {
                case "html":
                    return "text/html";
                case "js":
                case "mjs":
                    return "text/javascript";
                case "css":
                    return "text/css";
                case "json":
                case "map":
                    return "application/json";
                case "wasm":
                    return "application/wasm";
                case "svg":
                    return "image/svg+xml";
                case "png":
                    return "image/png";
                case "jpg":
                case "jpeg":
                    return "image/jpeg";
                case "ico":
                    return "image/x-icon";
                case "woff2":
                    return "font/woff2";
                case "woff":
                    return "font/woff";
                case "mp4":
                    return "video/mp4";
                case "webm":
                    return "video/webm";
                case "3mf":
                    return "model/3mf";
                case "txt":
                    return "text/plain";
                default:
                    return "application/octet-stream";
            }
        }
    }

    private class ShellChromeClient extends WebChromeClient {

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                         FileChooserParams params) {
            if (fileChooserCallback != null) {
                fileChooserCallback.onReceiveValue(null);
            }
            fileChooserCallback = callback;
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            // No type filter: Android's types for STL/PLY/OBJ/3MF/STEP are
            // unreliable, and the app itself says what it cannot read.
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            try {
                startActivityForResult(intent, REQUEST_OPEN_FILES);
            } catch (ActivityNotFoundException e) {
                fileChooserCallback = null;
                return false;
            }
            return true;
        }

        @Override
        public void onPermissionRequest(PermissionRequest request) {
            // Nothing in the app needs the camera or the microphone.
            request.deny();
        }

        @Override
        public boolean onConsoleMessage(ConsoleMessage message) {
            Log.d(TAG, message.message() + " (" + message.sourceId()
                    + ":" + message.lineNumber() + ")");
            return true;
        }
    }

    /**
     * window.ScanRulerAndroid: how an export leaves the app. The page sends
     * the file in base64 chunks (a mesh can be tens of megabytes, too much
     * for one bridge call); the last chunk hands it to the share sheet,
     * where saving to Files or Drive is one of the choices.
     */
    private class AndroidBridge {

        private final Map<String, PendingExport> pending = new ConcurrentHashMap<>();

        /**
         * The on-phone MCP pairing, as JSON for Settings to show and fill
         * in: the model's HTTPS address, the token both ends present, the
         * page's WebSocket port, and the certificate fingerprint the
         * client pins. Null when the server did not start. The token is
         * base64url and the fingerprint hex, so neither needs escaping.
         */
        @JavascriptInterface
        public String localMcpInfo() {
            if (localMcp == null || localMcpToken == null || localMcpFingerprint == null) {
                return null;
            }
            return "{\"url\":\"https://127.0.0.1:" + LocalMcpServer.MCP_PORT + "/mcp\""
                    + ",\"token\":\"" + localMcpToken + "\""
                    + ",\"pagePort\":" + LocalMcpServer.PAGE_PORT
                    + ",\"fingerprint\":\"" + localMcpFingerprint + "\"}";
        }

        /** The page's chassis, light or dark: paint the bar strips to match. */
        @JavascriptInterface
        public void setDarkChassis(boolean dark) {
            runOnUiThread(() -> {
                try {
                    int chassis = dark ? CHASSIS_DARK : CHASSIS;
                    if (root != null) {
                        root.setBackgroundColor(chassis);
                    }
                    if (webView != null) {
                        webView.setBackgroundColor(chassis);
                    }
                    setLightBarIcons(!dark);
                } catch (RuntimeException e) {
                    Log.w(TAG, "chassis repaint failed; carrying on", e);
                }
            });
        }

        private class PendingExport {
            final String name;
            final String mimeType;
            final File file;
            final FileOutputStream out;

            PendingExport(String name, String mimeType, File file) throws IOException {
                this.name = name;
                this.mimeType = mimeType;
                this.file = file;
                this.out = new FileOutputStream(file);
            }
        }

        @JavascriptInterface
        public String saveFileBegin(String name, String mimeType) throws IOException {
            String safe = name.replaceAll("[^A-Za-z0-9._-]", "_");
            if (safe.isEmpty() || safe.startsWith(".")) {
                safe = "scanruler-export" + safe;
            }
            File dir = ExportProvider.exportsDir(getCacheDir());
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("cannot make " + dir);
            }
            String token = UUID.randomUUID().toString();
            pending.put(token, new PendingExport(safe, mimeType, new File(dir, safe)));
            return token;
        }

        @JavascriptInterface
        public void saveFileChunk(String token, String base64) throws IOException {
            PendingExport export = pending.get(token);
            if (export == null) {
                throw new IOException("unknown export " + token);
            }
            export.out.write(Base64.decode(base64, Base64.DEFAULT));
        }

        @JavascriptInterface
        public void saveFileEnd(String token) throws IOException {
            PendingExport export = pending.remove(token);
            if (export == null) {
                throw new IOException("unknown export " + token);
            }
            export.out.close();
            Uri uri = ExportProvider.uriFor(export.name);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType(export.mimeType != null && !export.mimeType.isEmpty()
                    ? export.mimeType : "application/octet-stream");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_TITLE, export.name);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(send, export.name);
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            runOnUiThread(() -> startActivity(chooser));
        }

        @JavascriptInterface
        public void saveFileAbort(String token) {
            PendingExport export = pending.remove(token);
            if (export != null) {
                try {
                    export.out.close();
                } catch (IOException ignored) {
                    // Aborting anyway.
                }
                export.file.delete();
            }
        }
    }
}
