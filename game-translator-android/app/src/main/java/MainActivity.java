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
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {
    static final String[][] LANGUAGES = {{"중국어 간체", "zh-CN"}, {"중국어 번체", "zh-TW"}, {"영어", "en"}};
    private static final int CAPTURE = 1, NOTIFY = 2;

    static SharedPreferences prefs(android.content.Context context) {
        return context.getSharedPreferences("settings", MODE_PRIVATE);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        int pad = Math.round(24 * getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad);
        text(box, "게임 번역기", 30);
        text(box, "게임 화면의 글자를 읽어서 한국어 자막으로 띄워줘요.", 16);

        text(box, "\n게임 언어", 18);
        RadioGroup group = new RadioGroup(this);
        String current = prefs(this).getString("language", "zh-CN");
        for (int i = 0; i < LANGUAGES.length; i++) {
            RadioButton radio = new RadioButton(this);
            radio.setText(LANGUAGES[i][0]);
            radio.setTextSize(17);
            radio.setId(i + 1);
            radio.setChecked(LANGUAGES[i][1].equals(current));
            group.addView(radio);
        }
        group.setOnCheckedChangeListener((g, id) ->
                prefs(this).edit().putString("language", LANGUAGES[id - 1][1]).apply());
        box.addView(group);

        button(box, "번역기 켜기", this::begin);
        button(box, "번역기 끄기", () -> stopService(new Intent(this, TranslateService.class)));
        button(box, "연습 화면 열기", () -> startActivity(new Intent(this, PracticeActivity.class)));

        text(box, "\n쓰는 법", 18);
        text(box, "1. 번역기를 켜고 게임으로 가요.\n"
                + "2. 동그란 '번역' 버튼을 길게 눌러 메뉴를 열고, '영역'으로 대사 부분을 드래그해요.\n"
                + "3. 버튼을 짧게 누르면 한 번 번역해요.\n"
                + "4. 메뉴에서 '자동'을 켜면 대사가 바뀔 때마다 번역해요.\n\n"
                + "읽은 글자는 번역을 위해 구글로 전송돼요. 채팅이나 개인정보가 있는 곳은 영역에 넣지 마세요.", 16);

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.setBackgroundColor(0xFFFFFFFF);
        scroll.addView(box);
        setContentView(scroll);
        getWindow().getDecorView().setSystemUiVisibility(
                android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                        | android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
    }

    private void text(LinearLayout box, String value, int size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(0xFF1A2233);
        view.setLineSpacing(0, 1.25f);
        box.addView(view);
    }

    private void button(LinearLayout box, String label, Runnable action) {
        Button view = new Button(this);
        view.setText(label);
        view.setTextSize(17);
        view.setOnClickListener(v -> action.run());
        box.addView(view);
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
