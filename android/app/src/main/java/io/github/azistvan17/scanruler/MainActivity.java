// SPDX-License-Identifier: AGPL-3.0-only
package io.github.azistvan17.scanruler;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import android.util.Log;
import android.view.ViewGroup;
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
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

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
                    + "connect-src 'self' https: data: blob: http://127.0.0.1:* "
                    + "ws://127.0.0.1:* http://localhost:* ws://localhost:*; "
                    + "media-src 'self' blob:; object-src 'none'; base-uri 'self'; "
                    + "form-action 'self'; frame-ancestors 'none'";
    private static final String CSP_WORKER =
            "default-src 'self'; script-src 'self' 'wasm-unsafe-eval' 'unsafe-eval'; "
                    + "connect-src 'self' data: blob:; object-src 'none'; base-uri 'self'";
    private static final String[] EVAL_WORKERS = {
            "meshWorker-", "solidRetryWorker-", "reWorker-", "reHelperWorker-"
    };

    private WebView webView;
    private ValueCallback<Uri[]> fileChooserCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Measuring takes a while and both hands are on the part.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        webView = new WebView(this);
        webView.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(webView);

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
        webView.loadUrl(START_URL);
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
