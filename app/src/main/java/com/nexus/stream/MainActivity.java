package com.nexus.stream;
import android.app.*;
import android.content.Intent;
import android.net.Uri;
import android.os.*;
import android.webkit.*;
import android.widget.Toast;

public class MainActivity extends Activity {
  WebView web;
  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    web = new WebView(this);
    web.getSettings().setJavaScriptEnabled(true);
    web.getSettings().setDomStorageEnabled(true);
    web.setWebChromeClient(new WebChromeClient());
    web.addJavascriptInterface(new Bridge(), "App");
    setContentView(web);
    web.loadUrl("file:///android_asset/index.html");
  }
  @Override public void onBackPressed() {
    web.evaluateJavascript("back()", r -> { if (!"true".equals(r)) finish(); });
  }
  class Bridge {
    @JavascriptInterface public void play(String url) {
      if (url.startsWith("https://"))
        startActivity(new Intent(MainActivity.this, PlayerActivity.class).putExtra("url", url));
    }
    @JavascriptInterface public void download(String url, String title) {
      if (!url.startsWith("https://")) return;
      DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
      r.setTitle(title);
      r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
      r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
          title.replaceAll("[^\\p{L}\\p{M}\\p{N} ._-]", "_") + ".mp4");
      ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(r);
      runOnUiThread(() -> Toast.makeText(MainActivity.this, "ডাউনলোড শুরু হয়েছে", Toast.LENGTH_SHORT).show());
    }
    @JavascriptInterface public void openDownloads() {
      startActivity(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS));
    }
  }
}
