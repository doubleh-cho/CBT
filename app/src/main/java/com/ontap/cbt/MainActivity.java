package com.ontap.cbt;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.net.Uri;
import android.graphics.Color;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.webkit.WebViewAssetLoader;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends AppCompatActivity {

    private static final String LOCAL_HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + LOCAL_HOST + "/assets/index.html";
    private static final String AUTH_PREFS = "pdf_cbt_pending_auth";

    private FrameLayout rootLayout;
    private WebView webView;
    private ValueCallback<Uri[]> pendingFileCallback;
    private String pendingExportContent = null;
    private String pendingExportFileName = null;
    private long lastBackPressMs = 0L;
    private volatile ServerSocket authServerSocket = null;

    // Foreground-safe OAuth token delivery state
    private volatile boolean isActivityResumed = false;
    private volatile boolean isWebViewReady = false;
    private final Object authLock = new Object();
    private boolean hasPendingAuth = false;
    private String pendingIdToken = "";
    private String pendingAccessToken = "";
    private String pendingErrorMsg = "";
    private boolean flushScheduled = false;

    private final ActivityResultLauncher<Intent> filePickerLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (pendingFileCallback == null) {
                    return;
                }
                Uri[] uris = null;
                if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                    Intent data = result.getData();
                    ClipData clip = data.getClipData();
                    if (clip != null && clip.getItemCount() > 0) {
                        List<Uri> picked = new ArrayList<>();
                        for (int i = 0; i < clip.getItemCount(); i++) {
                            Uri u = clip.getItemAt(i).getUri();
                            if (u != null) picked.add(u);
                        }
                        if (!picked.isEmpty()) {
                            uris = picked.toArray(new Uri[0]);
                        }
                    } else if (data.getData() != null) {
                        uris = new Uri[]{ data.getData() };
                    }
                }
                pendingFileCallback.onReceiveValue(uris);
                pendingFileCallback = null;
            });

    private final ActivityResultLauncher<Intent> fileSaverLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                final String content = pendingExportContent;
                final String fname = pendingExportFileName;
                pendingExportContent = null;
                pendingExportFileName = null;
                if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null || content == null) {
                    return;
                }
                final Uri targetUri = result.getData().getData();
                new Thread(() -> {
                    try (OutputStream os = getContentResolver().openOutputStream(targetUri)) {
                        if (os == null) throw new IOException("출력 스트림을 열 수 없습니다.");
                        os.write(content.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        runOnUiThread(() -> Toast.makeText(
                                MainActivity.this,
                                "파일 저장 완료: " + (fname != null ? fname : ""),
                                Toast.LENGTH_SHORT
                        ).show());
                    } catch (Exception e) {
                        runOnUiThread(() -> Toast.makeText(
                                MainActivity.this,
                                "파일 저장 실패: " + e.getMessage(),
                                Toast.LENGTH_LONG
                        ).show());
                    }
                }).start();
            });

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);

        rootLayout = new FrameLayout(this);
        rootLayout.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        rootLayout.setBackgroundColor(Color.parseColor("#FFFFFF"));

        webView = new WebView(this);
        webView.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        rootLayout.addView(webView);
        setContentView(rootLayout);

        // Android 15 (targetSdk 35) Edge-to-Edge WindowInsets: prevent status bar / cutout / nav bar / IME overlap
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout, (v, windowInsets) -> {
            Insets bars = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars()
                            | WindowInsetsCompat.Type.displayCutout()
                            | WindowInsetsCompat.Type.ime()
            );
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
        ViewCompat.requestApplyInsets(rootLayout);
        applyNativeSystemBarsTheme("light");

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setSupportZoom(true);
        settings.setTextZoom(100);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(webView, true);

        webView.addJavascriptInterface(new AndroidAuthBridge(), "AndroidAuthBridge");

        final WebViewAssetLoader assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        webView.setWebViewClient(new WebViewClient() {
            @Nullable
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri != null && LOCAL_HOST.equalsIgnoreCase(uri.getHost())) {
                    return false;
                }
                try {
                    Intent intent = new Intent(Intent.ACTION_VIEW, uri);
                    startActivity(intent);
                } catch (Exception ignored) {
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                isWebViewReady = true;
                view.evaluateJavascript(
                        "window.__IS_ANDROID_APK__=true;if(typeof setReadingTheme==='function'&&typeof state!=='undefined'){setReadingTheme(state.readingTheme||(state.dark?'dark':'light'));}if(typeof updateAdaptiveLayout==='function'){updateAdaptiveLayout();}",
                        null
                );
                scheduleFlushPendingAuth(650);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(
                    WebView webView,
                    ValueCallback<Uri[]> filePathCallback,
                    FileChooserParams fileChooserParams
            ) {
                if (pendingFileCallback != null) {
                    pendingFileCallback.onReceiveValue(null);
                    pendingFileCallback = null;
                }
                pendingFileCallback = filePathCallback;

                boolean isJsonRequest = false;
                boolean allowMultiple = true;
                if (fileChooserParams != null) {
                    String[] accepts = fileChooserParams.getAcceptTypes();
                    if (accepts != null) {
                        for (String a : accepts) {
                            if (a != null && a.toLowerCase().contains("json")) {
                                isJsonRequest = true;
                                break;
                            }
                        }
                    }
                    allowMultiple = !isJsonRequest && (fileChooserParams.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
                }

                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                if (isJsonRequest) {
                    intent.setType("*/*");
                    intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/json", "text/plain", "*/*"});
                } else {
                    intent.setType("application/pdf");
                    intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/pdf", "*/*"});
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple);
                }

                String chooserTitle = isJsonRequest
                        ? "PDF CBT 백업 JSON 파일 선택"
                        : "시험 덤프 PDF 파일 선택 (길게 눌러 여러 개 선택 가능)";
                try {
                    filePickerLauncher.launch(Intent.createChooser(intent, chooserTitle));
                    return true;
                } catch (Exception e) {
                    pendingFileCallback = null;
                    Toast.makeText(MainActivity.this, "파일 선택기를 열 수 없습니다.", Toast.LENGTH_SHORT).show();
                    return false;
                }
            }
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView == null) {
                    finish();
                    return;
                }
                webView.evaluateJavascript(
                        "(typeof window.handleAndroidBack === 'function') ? window.handleAndroidBack() : 'EXIT'",
                        value -> {
                            if (value != null && value.contains("HANDLED")) {
                                return;
                            }
                            long now = System.currentTimeMillis();
                            if (now - lastBackPressMs < 2000) {
                                finish();
                            } else {
                                lastBackPressMs = now;
                                Toast.makeText(
                                        MainActivity.this,
                                        "한 번 더 뒤로가기를 누르면 앱이 종료됩니다.",
                                        Toast.LENGTH_SHORT
                                ).show();
                            }
                        }
                );
            }
        });

        restorePendingAuthFromPrefs();

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            webView.loadUrl(START_URL);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        isActivityResumed = true;
        if (webView != null) {
            webView.onResume();
            webView.resumeTimers();
        }
        // Delay slightly so Android 12-15 / One UI fully unfreezes app network sockets before Firebase signInWithCredential
        scheduleFlushPendingAuth(650);
    }

    @Override
    protected void onPause() {
        isActivityResumed = false;
        super.onPause();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        scheduleFlushPendingAuth(650);
    }

    private void savePendingAuthToPrefs(String idToken, String accessToken, String errorMsg) {
        try {
            SharedPreferences sp = getSharedPreferences(AUTH_PREFS, MODE_PRIVATE);
            sp.edit()
                    .putBoolean("hasPending", true)
                    .putString("idToken", idToken != null ? idToken : "")
                    .putString("accessToken", accessToken != null ? accessToken : "")
                    .putString("errorMsg", errorMsg != null ? errorMsg : "")
                    .putLong("ts", System.currentTimeMillis())
                    .apply();
        } catch (Exception ignored) {
        }
    }

    private void clearPendingAuthPrefs() {
        try {
            getSharedPreferences(AUTH_PREFS, MODE_PRIVATE).edit().clear().apply();
        } catch (Exception ignored) {
        }
    }

    private void restorePendingAuthFromPrefs() {
        try {
            SharedPreferences sp = getSharedPreferences(AUTH_PREFS, MODE_PRIVATE);
            if (!sp.getBoolean("hasPending", false)) return;
            long ts = sp.getLong("ts", 0L);
            if (System.currentTimeMillis() - ts > 180000L) {
                clearPendingAuthPrefs();
                return;
            }
            synchronized (authLock) {
                if (!hasPendingAuth) {
                    hasPendingAuth = true;
                    pendingIdToken = sp.getString("idToken", "");
                    pendingAccessToken = sp.getString("accessToken", "");
                    pendingErrorMsg = sp.getString("errorMsg", "");
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void closeAuthServerQuietly() {
        ServerSocket ss = authServerSocket;
        authServerSocket = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void enqueueGoogleAuthResult(final String idToken, final String accessToken, final String errorMsg) {
        synchronized (authLock) {
            hasPendingAuth = true;
            pendingIdToken = idToken != null ? idToken : "";
            pendingAccessToken = accessToken != null ? accessToken : "";
            pendingErrorMsg = errorMsg != null ? errorMsg : "";
        }
        savePendingAuthToPrefs(idToken, accessToken, errorMsg);
        if (isActivityResumed && isWebViewReady) {
            scheduleFlushPendingAuth(450);
        }
    }

    private void scheduleFlushPendingAuth(long delayMs) {
        synchronized (authLock) {
            if (!hasPendingAuth || flushScheduled) return;
            if (!isActivityResumed || !isWebViewReady) return;
            flushScheduled = true;
        }
        runOnUiThread(() -> {
            if (webView == null) {
                synchronized (authLock) { flushScheduled = false; }
                return;
            }
            webView.postDelayed(() -> {
                final String idTok;
                final String accTok;
                final String errM;
                synchronized (authLock) {
                    flushScheduled = false;
                    if (!hasPendingAuth || !isActivityResumed || !isWebViewReady) {
                        return;
                    }
                    hasPendingAuth = false;
                    idTok = pendingIdToken;
                    accTok = pendingAccessToken;
                    errM = pendingErrorMsg;
                    pendingIdToken = "";
                    pendingAccessToken = "";
                    pendingErrorMsg = "";
                }
                clearPendingAuthPrefs();
                if (webView == null) return;
                String js = "if(typeof window.__onAndroidGoogleAuth__==='function'){window.__onAndroidGoogleAuth__("
                        + JSONObject.quote(idTok) + ","
                        + JSONObject.quote(accTok) + ","
                        + JSONObject.quote(errM) + ");}";
                webView.evaluateJavascript(js, null);
            }, delayMs);
        });
    }

    private String buildLoopbackAuthHtml(String safeConfigJson) {
        return "<!DOCTYPE html><html lang=\"ko\"><head><meta charset=\"UTF-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>PDF CBT - Google 로그인</title>"
                + "<script src=\"https://www.gstatic.com/firebasejs/10.14.1/firebase-app-compat.js\"></script>"
                + "<script src=\"https://www.gstatic.com/firebasejs/10.14.1/firebase-auth-compat.js\"></script>"
                + "<style>"
                + "body{font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;background:#f1f5f9;color:#0f172a;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:20px;box-sizing:border-box;}"
                + ".card{background:#fff;border-radius:16px;padding:28px 24px;max-width:400px;width:100%;text-align:center;box-shadow:0 12px 32px rgba(15,23,42,.12);}"
                + ".logo{width:56px;height:56px;border-radius:14px;background:linear-gradient(135deg,#2563eb,#6366f1);color:#fff;font-weight:900;font-size:22px;display:inline-flex;align-items:center;justify-content:center;margin-bottom:14px;}"
                + "h2{margin:0 0 8px;font-size:19px;}p{margin:0 0 20px;font-size:13.5px;color:#64748b;line-height:1.55;}"
                + "button,.retBtn{display:flex;align-items:center;justify-content:center;width:100%;height:48px;border-radius:10px;border:none;background:#2563eb;color:#fff;font-size:15px;font-weight:800;cursor:pointer;text-decoration:none;box-sizing:border-box;}"
                + "button:disabled{opacity:.55;}"
                + ".retBtn{background:#16a34a;margin-top:14px;display:none;}"
                + "#msg{margin-top:14px;font-size:13px;font-weight:700;color:#475569;word-break:break-word;}"
                + ".err{color:#dc2626 !important;}.ok{color:#16a34a !important;}"
                + "</style></head><body><div class=\"card\">"
                + "<div class=\"logo\">CBT</div>"
                + "<h2>PDF CBT Google 로그인</h2>"
                + "<p>아래 버튼을 눌러 동기화할 Google 계정을 선택하면 PDF CBT 앱으로 자동 복귀합니다.</p>"
                + "<button id=\"goBtn\" type=\"button\">🔑 Google 계정 선택하기</button>"
                + "<a id=\"retBtn\" class=\"retBtn\" href=\"pdfcbt://auth-complete\">📱 PDF CBT 앱으로 돌아가기</a>"
                + "<div id=\"msg\"></div>"
                + "</div><script>"
                + "const cfg=" + safeConfigJson + ";"
                + "firebase.initializeApp(cfg);"
                + "const btn=document.getElementById('goBtn');"
                + "const retBtn=document.getElementById('retBtn');"
                + "const msg=document.getElementById('msg');"
                + "async function runLogin(){"
                + "  btn.disabled=true; msg.className=''; msg.textContent='Google 계정 선택 창을 여는 중...';"
                + "  try{"
                + "    const provider=new firebase.auth.GoogleAuthProvider();"
                + "    provider.setCustomParameters({prompt:'select_account'});"
                + "    const res=await firebase.auth().signInWithPopup(provider);"
                + "    const cred=res.credential||{};"
                + "    msg.className='ok'; msg.textContent='✅ 인증 완료! PDF CBT 앱으로 돌아갑니다...';"
                + "    await fetch('/done',{method:'POST',keepalive:true,headers:{'Content-Type':'application/json'},body:JSON.stringify({idToken:cred.idToken||'',accessToken:cred.accessToken||''})});"
                + "    retBtn.style.display='flex';"
                + "    setTimeout(()=>{window.location.href='pdfcbt://auth-complete';},80);"
                + "  }catch(e){"
                + "    btn.disabled=false; msg.className='err'; msg.textContent='오류: '+(e.message||e.code||e);"
                + "    if(e.code!=='auth/popup-closed-by-user'){"
                + "      fetch('/done',{method:'POST',keepalive:true,headers:{'Content-Type':'application/json'},body:JSON.stringify({error:e.message||e.code||String(e)})}).catch(()=>{});"
                + "    }"
                + "  }"
                + "}"
                + "btn.addEventListener('click',runLogin);"
                + "</script></body></html>";
    }

    private void handleLoopbackClient(Socket client, String authHtml) {
        try (Socket s = client) {
            s.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
            int prev = -1, cur;
            int crlfCount = 0;
            while ((cur = in.read()) != -1) {
                headerBuf.write(cur);
                if (headerBuf.size() > 32768) break;
                if (prev == '\r' && cur == '\n') {
                    crlfCount++;
                    if (crlfCount == 2) break;
                } else if (cur != '\r') {
                    crlfCount = 0;
                }
                prev = cur;
            }
            String headerText = headerBuf.toString("UTF-8");
            String[] lines = headerText.split("\r\n");
            if (lines.length == 0) return;
            String reqLine = lines[0];
            int contentLen = 0;
            for (String line : lines) {
                if (line.toLowerCase().startsWith("content-length:")) {
                    try {
                        contentLen = Integer.parseInt(line.substring(15).trim());
                    } catch (Exception ignored) {
                    }
                }
            }

            OutputStream out = s.getOutputStream();
            if (reqLine.startsWith("POST /done")) {
                byte[] bodyBytes = new byte[Math.min(contentLen, 65536)];
                int readTotal = 0;
                while (readTotal < bodyBytes.length) {
                    int r = in.read(bodyBytes, readTotal, bodyBytes.length - readTotal);
                    if (r <= 0) break;
                    readTotal += r;
                }
                String bodyStr = new String(bodyBytes, 0, readTotal, StandardCharsets.UTF_8);
                try {
                    JSONObject obj = new JSONObject(bodyStr);
                    String idToken = obj.optString("idToken", "");
                    String accessToken = obj.optString("accessToken", "");
                    String error = obj.optString("error", "");
                    // Buffer token safely; deliver ONLY after MainActivity returns to foreground (onResume)
                    enqueueGoogleAuthResult(idToken, accessToken, error);
                } catch (Exception e) {
                    enqueueGoogleAuthResult("", "", "인증 응답 파싱 실패");
                }
                byte[] okResp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                String respHead = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + okResp.length + "\r\nConnection: close\r\n\r\n";
                out.write(respHead.getBytes(StandardCharsets.UTF_8));
                out.write(okResp);
                out.flush();
                closeAuthServerQuietly();
            } else {
                byte[] htmlBytes = authHtml.getBytes(StandardCharsets.UTF_8);
                String respHead = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=UTF-8\r\nCache-Control: no-store\r\nContent-Length: " + htmlBytes.length + "\r\nConnection: close\r\n\r\n";
                out.write(respHead.getBytes(StandardCharsets.UTF_8));
                out.write(htmlBytes);
                out.flush();
            }
        } catch (Exception ignored) {
        }
    }

    private class AndroidAuthBridge {
        @JavascriptInterface
        public void startGoogleLogin(final String configJson) {
            try {
                final JSONObject validated = new JSONObject(configJson);
                final String safeConfig = validated.toString();
                final String authHtml = buildLoopbackAuthHtml(safeConfig);

                synchronized (authLock) {
                    hasPendingAuth = false;
                    pendingIdToken = "";
                    pendingAccessToken = "";
                    pendingErrorMsg = "";
                    flushScheduled = false;
                }
                clearPendingAuthPrefs();

                closeAuthServerQuietly();
                final ServerSocket server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
                server.setSoTimeout(180000);
                authServerSocket = server;
                final int port = server.getLocalPort();

                Thread serverThread = new Thread(() -> {
                    try {
                        while (!server.isClosed()) {
                            Socket client = server.accept();
                            new Thread(() -> handleLoopbackClient(client, authHtml)).start();
                        }
                    } catch (IOException ignored) {
                    } finally {
                        closeAuthServerQuietly();
                    }
                });
                serverThread.setDaemon(true);
                serverThread.start();

                runOnUiThread(() -> {
                    try {
                        Uri authUri = Uri.parse("http://localhost:" + port + "/auth");
                        Intent chromeIntent = new Intent(Intent.ACTION_VIEW, authUri);
                        chromeIntent.setPackage("com.android.chrome");
                        try {
                            startActivity(chromeIntent);
                        } catch (Exception noChrome) {
                            Intent fallback = new Intent(Intent.ACTION_VIEW, authUri);
                            startActivity(fallback);
                        }
                    } catch (Exception e) {
                        closeAuthServerQuietly();
                        enqueueGoogleAuthResult("", "", "외부 브라우저를 열 수 없습니다.");
                    }
                });
            } catch (Exception e) {
                enqueueGoogleAuthResult("", "", "Firebase 설정 형식이 올바르지 않습니다.");
            }
        }

        @JavascriptInterface
        public void saveTextFile(final String fileName, final String content, final String mimeType) {
            runOnUiThread(() -> {
                try {
                    String safeName = (fileName == null || fileName.trim().isEmpty()) ? "export.txt" : fileName.trim();
                    String safeMime = (mimeType == null || mimeType.trim().isEmpty()) ? "application/octet-stream" : mimeType.trim();
                    pendingExportContent = (content != null) ? content : "";
                    pendingExportFileName = safeName;

                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType(safeMime);
                    intent.putExtra(Intent.EXTRA_TITLE, safeName);
                    fileSaverLauncher.launch(intent);
                } catch (Exception e) {
                    pendingExportContent = null;
                    pendingExportFileName = null;
                    Toast.makeText(MainActivity.this, "파일 저장 창을 열 수 없습니다: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void printPage(final String jobName) {
            runOnUiThread(() -> {
                if (webView == null) return;
                try {
                    PrintManager printManager = (PrintManager) getSystemService(Context.PRINT_SERVICE);
                    if (printManager == null) {
                        Toast.makeText(MainActivity.this, "이 기기에서 인쇄 서비스를 사용할 수 없습니다.", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    String safeJob = (jobName == null || jobName.trim().isEmpty()) ? "PDF_CBT_Notes" : jobName.trim();
                    PrintDocumentAdapter adapter = webView.createPrintDocumentAdapter(safeJob);
                    printManager.print(safeJob, adapter, new PrintAttributes.Builder().build());
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "인쇄/PDF 저장 실행 실패: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void setSystemBarsTheme(final String themeName) {
            runOnUiThread(() -> applyNativeSystemBarsTheme(themeName));
        }
    }

    private void applyNativeSystemBarsTheme(final String themeName) {
        try {
            final boolean isDark = "dark".equalsIgnoreCase(themeName);
            final boolean isSepia = "sepia".equalsIgnoreCase(themeName);
            final int barColor = isDark
                    ? Color.parseColor("#131C2E")
                    : (isSepia ? Color.parseColor("#FBF7EF") : Color.parseColor("#FFFFFF"));
            if (rootLayout != null) {
                rootLayout.setBackgroundColor(barColor);
            }
            getWindow().setStatusBarColor(barColor);
            getWindow().setNavigationBarColor(barColor);
            WindowInsetsControllerCompat ctrl = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
            if (ctrl != null) {
                ctrl.setAppearanceLightStatusBars(!isDark);
                ctrl.setAppearanceLightNavigationBars(!isDark);
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (webView != null) {
            webView.postDelayed(() -> {
                if (webView != null) {
                    webView.evaluateJavascript(
                            "if(typeof updateAdaptiveLayout==='function'){updateAdaptiveLayout();}",
                            null
                    );
                }
            }, 80);
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) {
            webView.saveState(outState);
        }
    }

    @Override
    protected void onDestroy() {
        closeAuthServerQuietly();
        if (pendingFileCallback != null) {
            pendingFileCallback.onReceiveValue(null);
            pendingFileCallback = null;
        }
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
