package com.nexus.stream;

import android.app.*;
import android.content.Intent;
import android.net.Uri;
import android.os.*;
import android.webkit.*;
import android.widget.Toast;

public class MainActivity extends Activity {
    WebView web;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "App");

        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    public void onBackPressed() {
        if (web == null) {
            finish();
            return;
        }
        web.evaluateJavascript("(typeof back === 'function') ? back() : false", value -> {
            boolean handled = "true".equals(value) || "\"true\"".equals(value);
            if (!handled) {
                finish();
            }
        });
    }

    class Bridge {
        @JavascriptInterface
        public void play(final String url) {
            if (url == null || (!url.startsWith("https://") && !url.startsWith("http://"))) return;
            runOnUiThread(() -> {
                Intent i = new Intent(MainActivity.this, PlayerActivity.class);
                i.putExtra("url", url);
                startActivity(i);
            });
        }

        @JavascriptInterface
        public void download(final String url, final String title) {
            if (url == null || (!url.startsWith("https://") && !url.startsWith("http://"))) return;
            try {
                String safeName = (title == null ? "video" : title)
                        .replaceAll("[^\\p{L}\\p{M}\\p{N} ._-]", "_");
                if (!safeName.toLowerCase().endsWith(".mp4")) {
                    safeName += ".mp4";
                }

                DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
                r.setTitle(title == null ? "Video" : title);
                r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, safeName);

                DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                if (dm != null) dm.enqueue(r);

                runOnUiThread(() ->
                        Toast.makeText(MainActivity.this, "Download started", Toast.LENGTH_SHORT).show());
            } catch (Exception e) {
                runOnUiThread(() ->
                        Toast.makeText(MainActivity.this, "Download failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }

        @JavascriptInterface
        public void openDownloads() {
            runOnUiThread(() ->
                    startActivity(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)));
        }
    }
}
