package com.gametranslator;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.TextView;

/** 게임 없이 번역기를 시험해보는 가짜 대사창. 누르면 다음 대사로 넘어간다. */
public class PracticeActivity extends Activity {
    private static final String[] LINES = {
            "桥断了。天黑之前你必须找到另一条过河的路。",
            "拿着这把钥匙，它能打开教堂后面的旧门。",
            "前面的森林裡有很多怪物，先去鐵匠鋪修理你的武器吧。"};
    private int index;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView view = new TextView(this);
        view.setBackgroundColor(0xFF23304A);
        view.setTextColor(0xFFF4E9C8);
        view.setTextSize(20);
        view.setGravity(Gravity.CENTER);
        view.setPadding(60, 60, 60, 60);
        view.setText(LINES[0]);
        view.setOnClickListener(v -> view.setText(LINES[++index % LINES.length]));
        setContentView(view);
    }
}
