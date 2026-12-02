package com.gupzy.gupcut;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private static final String HOME = "https://gupcut.gupzy.com/";
    private static final int PICK = 1, MIC = 2, STORAGE = 3;

    /* Sends the exported video to the app in small pieces (WebView cannot download blob: links itself). */
    private static final String SAVE_JS =
        "(function(){if(window.__gcApp||typeof save!=='function'||!window.GupcutAndroid)return;window.__gcApp=1;"
      + "save=async function(b,n){var A=window.GupcutAndroid;if(!A.begin(n,b.type||''))return;"
      + "try{for(var i=0;i<b.size;i+=524288){var u=await new Promise(function(ok,no){var r=new FileReader();"
      + "r.onload=function(){ok(r.result)};r.onerror=no;r.readAsDataURL(b.slice(i,i+524288))});"
      + "if(!A.chunk(u.slice(u.lastIndexOf(',')+1)))return}A.finish()}catch(e){A.cancel()}}})()";

    private FrameLayout root;
    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private PermissionRequest micRequest;
    private View fullView;
    private WebChromeClient.CustomViewCallback fullCallback;
    private Saver saver;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        if (Build.VERSION.SDK_INT >= 35) {
            root.setOnApplyWindowInsetsListener((v, in) -> {
                android.graphics.Insets i = in.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(i.left, i.top, i.right, i.bottom);
                return WindowInsets.CONSUMED;
            });
        }
        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);

        saver = new Saver(this);
        web.addJavascriptInterface(saver, "GupcutAndroid");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (isOurs(u)) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                v.evaluateJavascript(SAVE_JS, null);
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (!r.isForMainFrame()) return;
                v.loadDataWithBaseURL(HOME, "<body style='background:#000;color:#fff;font-family:sans-serif;"
                        + "text-align:center;padding-top:40vh'><p>No internet connection</p>"
                        + "<a style='color:#22d3ee;font-size:18px' href='" + HOME + "?r=1'>Try again</a></body>",
                        "text/html", "utf-8", null);
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            /* This opens the gallery / file picker for the website's buttons */
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                List<String> types = new ArrayList<>();
                boolean any = false;
                for (String a : p.getAcceptTypes()) {
                    for (String t : a.split(",")) {
                        t = t.trim();
                        if (t.isEmpty()) continue;
                        if (t.contains("/")) types.add(t); else any = true;
                    }
                }
                if (!any && types.size() == 1) {
                    i.setType(types.get(0));
                } else {
                    i.setType("*/*");
                    if (!any && !types.isEmpty()) i.putExtra(Intent.EXTRA_MIME_TYPES, types.toArray(new String[0]));
                }
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, p.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
                try {
                    startActivityForResult(Intent.createChooser(i, "Select file"), PICK);
                } catch (Exception e) {
                    fileCallback = null;
                    Toast.makeText(MainActivity.this, "No gallery app found", Toast.LENGTH_LONG).show();
                    return false;
                }
                return true;
            }

            @Override
            public void onPermissionRequest(PermissionRequest r) {
                runOnUiThread(() -> {
                    boolean audio = false;
                    for (String x : r.getResources())
                        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(x)) audio = true;
                    if (!audio || !isOurs(r.getOrigin())) { r.deny(); return; }
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        r.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                    } else {
                        micRequest = r;
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC);
                    }
                });
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback cb) {
                if (fullView != null) { cb.onCustomViewHidden(); return; }
                fullView = view;
                fullCallback = cb;
                view.setBackgroundColor(Color.BLACK);
                root.addView(view, new ViewGroup.LayoutParams(-1, -1));
            }

            @Override
            public void onHideCustomView() { closeFull(); }
        });

        if (Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, STORAGE);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
        web.loadUrl(HOME);
    }

    private static boolean isOurs(Uri u) {
        String h = u.getHost();
        return "https".equals(u.getScheme()) && h != null && (h.equals("gupzy.com") || h.endsWith(".gupzy.com"));
    }

    private void closeFull() {
        if (fullView == null) return;
        root.removeView(fullView);
        fullView = null;
        fullCallback.onCustomViewHidden();
        fullCallback = null;
    }

    /* Back: editor -> Gupcut home -> exit */
    private void handleBack() {
        if (fullView != null) { closeFull(); return; }
        web.evaluateJavascript(
                "(function(){var h=document.getElementById('home');if(!h)return 'exit';"
              + "if(h.classList.contains('off')){goHome();return 'ok'}"
              + "var p=document.getElementById('p-edit');if(p&&!p.classList.contains('on')){nav('edit');return 'ok'}"
              + "return 'exit'})()",
                r -> { if (!"\"ok\"".equals(r)) finish(); });
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() { handleBack(); }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != PICK || fileCallback == null) return;
        Uri[] uris = null;
        if (result == RESULT_OK && data != null) {
            ClipData c = data.getClipData();
            if (c != null) {
                uris = new Uri[c.getItemCount()];
                for (int i = 0; i < uris.length; i++) uris[i] = c.getItemAt(i).getUri();
            } else if (data.getData() != null) {
                uris = new Uri[]{data.getData()};
            }
        }
        fileCallback.onReceiveValue(uris);
        fileCallback = null;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (code != MIC || micRequest == null) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED)
            micRequest.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
        else micRequest.deny();
        micRequest = null;
    }

    @Override
    protected void onDestroy() {
        saver.cancel();
        web.destroy();
        super.onDestroy();
    }
}
