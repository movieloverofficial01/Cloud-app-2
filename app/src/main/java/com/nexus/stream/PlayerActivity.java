package com.nexus.stream;
import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.*;
import android.widget.*;

public class PlayerActivity extends Activity {
  VideoView v; String url; SharedPreferences p; int pos;
  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    url = getIntent().getStringExtra("url");
    p = getSharedPreferences("pos", MODE_PRIVATE);
    pos = p.getInt(url, 0);
    v = new VideoView(this);
    FrameLayout f = new FrameLayout(this);
    f.addView(v, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
    setContentView(f);
    MediaController c = new MediaController(this);
    c.setAnchorView(f); v.setMediaController(c);
    v.setOnPreparedListener(m -> { v.seekTo(pos); v.start(); });
    v.setOnCompletionListener(m -> { pos = 0; p.edit().remove(url).apply(); finish(); });
    v.setOnErrorListener((m, a, e) -> { Toast.makeText(this, "Could not play video", Toast.LENGTH_LONG).show(); finish(); return true; });
    v.setVideoPath(url);
  }
  @Override protected void onPause() {
    super.onPause();
    if (v.getCurrentPosition() > 0) { pos = v.getCurrentPosition(); p.edit().putInt(url, pos).apply(); }
  }
  @Override protected void onResume() { super.onResume(); if (v.getDuration() > 0) { v.seekTo(pos); v.start(); } }
}
