package com.gametranslator;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 앱과 떠 있는 창이 함께 쓰는 색과 부품. */
final class Ui {
    static final int BACK = 0xFFFFFFFF, PANEL = 0xFFF1F3F5, LINE = 0xFFD5D9DE;
    static final int TEXT = 0xFF191F28, MUTED = 0xFF6B7684, ACCENT = 0xFF2F6FED;
    static final int SIZE_MIN = 12, SIZE_MAX = 34;

    private Ui() {
    }

    static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable shape(Context context, int color, float radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(context, radius));
        return drawable;
    }

    static Drawable pressable(Context context, GradientDrawable base, float radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x22000000), base,
                shape(context, 0xFFFFFFFF, radius));
    }

    static TextView text(Context context, String value, float size, int color, boolean bold) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setLineSpacing(0, 1.2f);
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        return view;
    }

    static TextView button(Context context, String label, float size, int color, Runnable action) {
        TextView view = text(context, label, size, on(color), true);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(context, 56));
        view.setBackground(pressable(context, shape(context, color, 12), 12));
        view.setOnClickListener(v -> action.run());
        return view;
    }

    /** 바탕색 위에 얹을 글자색. */
    static int on(int color) {
        return color == ACCENT ? 0xFFFFFFFF : TEXT;
    }

    static int captionSize(Context context) {
        return MainActivity.prefs(context).getInt("caption_size", 17);
    }

    /** 자막 크기를 한 단계 바꾸고 새 크기를 돌려준다. */
    static int stepCaptionSize(Context context, int step) {
        int size = Math.max(SIZE_MIN, Math.min(SIZE_MAX, captionSize(context) + step));
        MainActivity.prefs(context).edit().putInt("caption_size", size).apply();
        return size;
    }

    static LinearLayout.LayoutParams row(Context context, float top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(context, top);
        return p;
    }
}
