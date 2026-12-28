package com.gametranslator;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {
    static final String[][] LANGUAGES = {{"중국어 간체", "zh-CN"}, {"중국어 번체", "zh-TW"}, {"영어", "en"}};
    private static final int CAPTURE = 1, NOTIFY = 2;

    static SharedPreferences prefs(android.content.Context context) {
        return context.getSharedPreferences("settings", MODE_PRIVATE);
    }

    private TextView power, sample;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        int side = Ui.dp(this, 20);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER_VERTICAL);
        page.setPadding(side, side, side, side);

        power = Ui.button(this, "", 26, Ui.ACCENT, () -> {
            if (TranslateService.running) stopService(new Intent(this, TranslateService.class));
            else begin();
        });
        power.setMinHeight(Ui.dp(this, 132));
        page.addView(power, Ui.row(this, 0));

        page.addView(languages(), Ui.row(this, 24));

        LinearLayout size = new LinearLayout(this);
        size.setGravity(Gravity.CENTER_VERTICAL);
        TextView smaller = Ui.button(this, "−", 26, Ui.PANEL, () -> resize(-2));
        smaller.setContentDescription("글자 작게");
        TextView bigger = Ui.button(this, "+", 26, Ui.PANEL, () -> resize(2));
        bigger.setContentDescription("글자 크게");
        sample = Ui.text(this, "글자 크기", 17, Ui.TEXT, false);
        sample.setGravity(Gravity.CENTER);
        size.addView(smaller, new LinearLayout.LayoutParams(Ui.dp(this, 72), -2));
        size.addView(sample, new LinearLayout.LayoutParams(0, Ui.dp(this, 64), 1));
        size.addView(bigger, new LinearLayout.LayoutParams(Ui.dp(this, 72), -2));
        page.addView(size, Ui.row(this, 24));
        resize(0);

        page.addView(Ui.button(this, "연습해보기", 17, Ui.PANEL,
                () -> startActivity(new Intent(this, PracticeActivity.class))), Ui.row(this, 24));
        TextView note = Ui.text(this, "읽은 글자는 구글 번역으로 보내요.", 14, Ui.MUTED, false);
        note.setGravity(Gravity.CENTER);
        page.addView(note, Ui.row(this, 16));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setFitsSystemWindows(true);
        scroll.setBackgroundColor(Ui.BACK);
        scroll.addView(page);
        setContentView(scroll);
        scroll.setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
    }

    private void resize(int step) {
        sample.setTextSize(Ui.stepCaptionSize(this, step));
    }

    @Override
    protected void onResume() {
        super.onResume();
        TranslateService.onChange = this::refresh;
        refresh();
    }

    @Override
    protected void onPause() {
        TranslateService.onChange = null;
        super.onPause();
    }

    private void refresh() {
        boolean on = TranslateService.running;
        power.setText(on ? "번역기 끄기" : "번역기 켜기");
        power.setTextColor(Ui.on(on ? Ui.PANEL : Ui.ACCENT));
        power.setBackground(Ui.pressable(this, Ui.shape(this, on ? Ui.PANEL : Ui.ACCENT, 12), 12));
        resize(0);
    }

    private LinearLayout languages() {
        LinearLayout bar = new LinearLayout(this);
        TextView[] views = new TextView[LANGUAGES.length];
        String current = prefs(this).getString("language", "zh-CN");
        for (int i = 0; i < views.length; i++) {
            String value = LANGUAGES[i][1];
            int at = i;
            views[i] = Ui.button(this, LANGUAGES[i][0], 16, Ui.PANEL, () -> {
                prefs(this).edit().putString("language", value).apply();
                pick(views, at);
            });
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1);
            if (i > 0) p.leftMargin = Ui.dp(this, 8);
            bar.addView(views[i], p);
        }
        for (int i = 0; i < views.length; i++) if (LANGUAGES[i][1].equals(current)) pick(views, i);
        return bar;
    }

    private void pick(TextView[] views, int chosen) {
        for (int i = 0; i < views.length; i++) {
            views[i].setSelected(i == chosen);
            views[i].setTextColor(Ui.on(i == chosen ? Ui.ACCENT : Ui.PANEL));
            views[i].setBackground(Ui.pressable(this,
                    Ui.shape(this, i == chosen ? Ui.ACCENT : Ui.PANEL, 12), 12));
        }
    }

    private void begin() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "'다른 앱 위에 표시'를 허용하고 돌아와서 다시 눌러줘요", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFY);
            return;
        }
        askCapture();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        // 알림은 거절해도 번역에는 지장이 없다.
        if (code == NOTIFY) askCapture();
    }

    private void askCapture() {
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        startActivityForResult(Build.VERSION.SDK_INT >= 34
                ? manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                : manager.createScreenCaptureIntent(), CAPTURE);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != CAPTURE || result != RESULT_OK || data == null) return;
        startForegroundService(new Intent(this, TranslateService.class)
                .putExtra("result", result).putExtra("data", data));
    }
}
