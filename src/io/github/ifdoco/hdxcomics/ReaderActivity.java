package io.github.ifdoco.hdxcomics;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.File;

public final class ReaderActivity extends Activity implements PageView.Listener, PageCache.Listener {
    private PageCache cache;
    private PageView page;
    private LinearLayout header;
    private ProgressBar loading;
    private SeekBar seek;
    private TextView number, shift;
    private SpreadPlan plan;
    private boolean[] single;
    private boolean landscape, wide, shifted;
    private SharedPreferences places;
    private String key;
    private int current, count;
    private int lastDrawn = -1, lastEnd = -1;
    private boolean tracking, active;

    static Intent intent(Context context, File file, String title, AzwPages index) {
        // At most 4096 page records. No bitmaps or background probe state in the Intent.
        return new Intent(context, ReaderActivity.class)
                .putExtra("file", file.getAbsolutePath()).putExtra("title", title)
                .putExtra("key", file.getAbsolutePath())
                .putExtra("offsets", index.offsets).putExtra("lengths", index.lengths)
                .putExtra("single", index.single)
                .putExtra("rtl", index.rtl);
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Intent intent = getIntent();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        hideSystemBars();
        int[] sizes = intent.getIntArrayExtra("lengths");
        count = sizes.length;
        key = intent.getStringExtra("key");
        places = getSharedPreferences("reader-pages", MODE_PRIVATE);
        current = Math.max(0, Math.min(count - 1, places.getInt(key, 0)));
        single = intent.getBooleanArrayExtra("single");
        shifted = places.getBoolean(key + ":shift", false);
        cache = new PageCache(this, new File(intent.getStringExtra("file")),
                intent.getLongArrayExtra("offsets"), sizes, this);
        boolean rtl = intent.getBooleanExtra("rtl", false);
        FrameLayout root = new FrameLayout(this);
        page = new PageView(this, count, rtl, current, this);
        root.addView(page);
        loading = new ProgressBar(this);
        root.addView(loading, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        header = new LinearLayout(this);
        header.setBackgroundColor(0xed10161b);
        header.setPadding(0, 0, dp(16), 0);
        TextView close = label("\u2190 Books", 0xff9bdec8);
        close.setTextSize(19);
        close.setPadding(dp(16), 0, dp(20), 0);
        close.setContentDescription("Close book");
        close.setOnClickListener(v -> finish());
        header.addView(close, -2, -1);
        TextView title = label(intent.getStringExtra("title"), 0xfff3f3ec);
        title.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(title, new LinearLayout.LayoutParams(0, -1, 1));
        shift = label("", 0xff9bdec8);
        shift.setPadding(dp(16), 0, dp(16), 0);
        shift.setOnClickListener(v -> {
            if (!wide) return;
            shifted = !shifted;
            places.edit().putBoolean(key + ":shift", shifted).apply();
            applyLayout(page.getWidth(), page.getHeight());
        });
        header.addView(shift, -2, -1);
        number = label("", 0xff9bdec8);
        number.setPadding(dp(12), 0, 0, 0);
        header.addView(number, -2, -1);
        root.addView(header, new FrameLayout.LayoutParams(-1, dp(54), Gravity.TOP));

        seek = new SeekBar(this);
        seek.setBackgroundColor(0xed10161b);
        seek.setPadding(dp(28), 0, dp(28), 0);
        seek.setMax(count - 1);
        seek.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        seek.setScaleX(rtl ? -1f : 1f);
        seek.setContentDescription("Page position");
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar bar, int value, boolean user) {
                if (!user || plan == null) return;
                if (tracking) number.setText(plan.progress(value));
                else page.jump(value);
            }
            public void onStartTrackingTouch(SeekBar bar) { tracking = true; }
            public void onStopTrackingTouch(SeekBar bar) {
                if (!tracking) return;
                tracking = false;
                page.jump(bar.getProgress());
            }
        });
        root.addView(seek, new FrameLayout.LayoutParams(-1, dp(60), Gravity.BOTTOM));
        header.setVisibility(View.GONE);
        seek.setVisibility(View.GONE);
        setContentView(root);
    }

    private int dp(int units) {
        return Math.round(units * getResources().getDisplayMetrics().density);
    }

    private TextView label(String text, int color) {
        TextView v = new TextView(this);
        v.setSingleLine();
        v.setTextColor(color);
        v.setTextSize(17);
        v.setGravity(Gravity.CENTER_VERTICAL);
        v.setText(text);
        return v;
    }

    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus && header.getVisibility() != View.VISIBLE) hideSystemBars();
    }

    @Override public Bitmap bitmap(int index) { return cache.get(index); }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (header.getVisibility() != View.VISIBLE) hideSystemBars();
        // PageView reports the usable pixels after layout, not the old display metrics.
    }

    @Override public void sizeChanged(int width, int height) {
        if (width <= 0 || height <= 0) return;
        if (plan == null || landscape != (width > height)
                || wide != SpreadPlan.enabled(width, height)) {
            applyLayout(width, height);
        } else {
            // System bars may resize the content without changing the grouping.
            cache.configure(width, height, plan);
            cache.select(current);
        }
    }

    private void applyLayout(int width, int height) {
        landscape = width > height;
        wide = SpreadPlan.enabled(width, height);
        tracking = false;
        shift.setVisibility(wide ? View.VISIBLE : View.GONE);
        shift.setText(shifted ? "Shift one page: on" : "Shift one page: off");
        shift.setBackgroundColor(shifted ? 0xff224538 : 0x00000000);
        plan = new SpreadPlan(count, wide, shifted, single);
        cache.configure(width, height, plan);
        loading.setVisibility(View.VISIBLE);
        page.reflow(plan);
    }

    @Override public void selected(int index) {
        current = index;
        cache.select(index);
        if (!tracking) {
            seek.setProgress(index);
            number.setText(plan.progress(index));
        }
        ready(index);
    }

    @Override public void ready(int index) {
        int other = plan.second(current);
        if (cache.get(current) != null && (other < 0 || cache.get(other) != null))
            loading.setVisibility(View.GONE);
        page.invalidate();
    }

    @Override public void drawn(int index) {
        if (!active || isFinishing() || index != current) return;
        int end = Math.max(index, plan.second(index));
        if (index == lastDrawn && end == lastEnd) return;
        // Keep the read edge when rotation or portrait reopen shows only the
        // first member. A different anchor is a real move, even when going back.
        int savedEnd = end;
        if (index > 0 && end == index && index + 1 < count
                && places.getInt(key, -1) == index && places.getInt(key + ":count", 0) == count
                && places.getInt(key + ":progressEnd", index) == index + 1)
            savedEnd = index + 1;
        // An aborted drag or a jump still in flight is not a bookmark.
        places.edit().putInt(key, index).putInt(key + ":count", count)
                .putInt(key + ":progressEnd", savedEnd).apply();
        if (lastDrawn == -1)
            new Shelf(this).opened(new File(getIntent().getStringExtra("file")));
        // Fresh first page stays clean. A return to page one after turning still counts.
        if ((lastDrawn != -1 || index > 0) && header.getVisibility() != View.VISIBLE)
            page.showProgress(plan.progress(index));
        lastDrawn = index;
        lastEnd = end;
    }

    @Override public void unreadable() {
        if (isFinishing()) return;
        setResult(RESULT_FIRST_USER, new Intent().putExtra("file", getIntent().getStringExtra("file"))
                .putExtra("reason", "Could not read the page image."));
        finish();
    }

    @Override public void toggleControls() {
        page.clearProgress();
        int visibility = header.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE;
        header.setVisibility(visibility);
        seek.setVisibility(visibility);
        if (visibility == View.VISIBLE) {
            // show the system back/home bar together with our controls
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        } else hideSystemBars();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                page.turn(code == KeyEvent.KEYCODE_VOLUME_DOWN ? 1 : -1);
            }
            return true; // swallow releases and repeats too, without touching audio
        }
        return super.dispatchKeyEvent(event);
    }

    @Override protected void onResume() {
        super.onResume();
        active = true;
        page.invalidate();
    }

    @Override protected void onPause() {
        active = false;
        page.clearProgress();
        super.onPause();
    }

    @Override public void onBackPressed() {
        finish();
    }

    @Override protected void onStart() {
        super.onStart();
        cache.setRunning(true);
    }

    @Override protected void onStop() {
        cache.setRunning(false);
        super.onStop();
    }

    @Override protected void onDestroy() {
        cache.close();
        super.onDestroy();
    }
}
