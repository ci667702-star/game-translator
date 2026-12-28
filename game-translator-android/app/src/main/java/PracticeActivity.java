package com.gametranslator;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

/** 게임 없이 번역기를 시험해보는 가짜 게임. 한 글자씩 나오고, 누르면 다음 대사로 넘어간다. */
public class PracticeActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String[] lines;
    private int index, shown;
    private TextView box;

    static String[] lines(String language) {
        if (language.equals("zh-TW")) return new String[]{
                "拿著這把鑰匙，它能打開教堂後面的舊門。",
                "前面的森林裡有很多怪物，先去鐵匠鋪修理你的武器吧。",
                "橋斷了。天黑之前你必須找到另一條過河的路。"};
        if (language.equals("en")) return new String[]{
                "Take this key. It opens the old gate behind the church.",
                "The forest ahead is full of monsters. Repair your weapon first.",
                "The bridge is out. Find another way across the river before nightfall."};
        return new String[]{
                "拿着这把钥匙，它能打开教堂后面的旧门。",
                "前面的森林里有很多怪物，先去铁匠铺修理你的武器吧。",
                "桥断了。天黑之前你必须找到另一条过河的路。"};
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        lines = lines(MainActivity.prefs(this).getString("language", "zh-CN"));
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF3C4A3E);

        FrameLayout safe = new FrameLayout(this);
        safe.setFitsSystemWindows(true);
        int gap = Ui.dp(this, 16);
        TextView hint = Ui.text(this, "화면을 누르면 다음 대사", 14, 0xFFFFFFFF, true);
        hint.setBackground(Ui.shape(this, 0x99000000, 20));
        hint.setPadding(gap, gap / 2, gap, gap / 2);
        FrameLayout.LayoutParams top = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        top.topMargin = gap;
        safe.addView(hint, top);

        box = Ui.text(this, "", 20, 0xFFFFFFFF, false);
        box.setBackgroundColor(0xE6101010);
        box.setPadding(gap, gap, gap, gap);
        box.setMinHeight(Ui.dp(this, 112));
        FrameLayout.LayoutParams bottom = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        bottom.setMargins(gap, 0, gap, gap * 2);
        safe.addView(box, bottom);
        root.addView(safe);
        root.setOnClickListener(v -> next());
        setContentView(root);
        // 진짜 게임처럼 시스템 바를 숨긴다.
        root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        type();
    }

    private void next() {
        handler.removeCallbacksAndMessages(null);
        if (shown < lines[index].length()) {
            shown = lines[index].length();
            box.setText(lines[index]);
            return;
        }
        index = (index + 1) % lines.length;
        shown = 0;
        type();
    }

    private void type() {
        box.setText(lines[index].substring(0, shown));
        if (shown < lines[index].length()) {
            shown++;
            handler.postDelayed(this::type, 45);
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
