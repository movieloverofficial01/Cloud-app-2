package com.nexus.stream;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.*;
import android.widget.*;

public class PlayerActivity extends Activity {
    VideoView v;
    String url;
    SharedPreferences p;
    int pos = 0;
    boolean shouldResume = false;
    boolean prepared = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        url = getIntent().getStringExtra("url");
        p = getSharedPreferences("pos", MODE_PRIVATE);
        pos = p.getInt(url, 0);

        FrameLayout f = new FrameLayout(this);
        v = new VideoView(this);
        f.addView(v, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        setContentView(f);

        MediaController c = new MediaController(this);
        c.setAnchorView(f);
        v.setMediaController(c);

        v.setOnPreparedListener(mp -> {
            prepared = true;
            if (pos > 0) {
                v.seekTo(pos);
            }
            v.start();
        });

        v.setOnCompletionListener(mp -> {
            p.edit().remove(url).apply();
            pos = 0;
            finish();
        });

        v.setOnErrorListener((mp, what, extra) -> {
            Toast.makeText(this, "Could not play video", Toast.LENGTH_LONG).show();
            finish();
            return true;
        });

        v.setVideoPath(url);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (v != null && v.isPlaying()) {
            shouldResume = true;
            pos = v.getCurrentPosition();
            p.edit().putInt(url, pos).apply();
        } else {
            shouldResume = false;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (prepared && shouldResume && v != null && !v.isPlaying()) {
            v.seekTo(pos);
            v.start();
        }
    }
}
