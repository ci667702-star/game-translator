package com.gametranslator;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class TranslateService extends Service {
    private static final int INTERVAL = 700;
    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread frameThread, workThread;
    private Handler frames, work;
    private WindowManager windows;
    private SharedPreferences prefs;
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private Image latest;
    private final Object frameLock = new Object();
    private TextRecognizer recognizer;

    private TextView bubble, caption;
    private LinearLayout menu;
    private View selector;
    private WindowManager.LayoutParams bubbleParams, captionParams;
    private float density;
    private int width, height;
    private volatile Rect region;
    private volatile boolean auto, closed;

    // 아래는 작업 스레드에서만 쓴다.
    private final Map<String, String> cache = new HashMap<>();
    private Bitmap lastCrop;
    private String lastText = "", previous = "", shown = "", lastLanguage = "";

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        startAsForeground();
        if (projection != null) return START_NOT_STICKY;
        Intent data = intent == null ? null : intent.getParcelableExtra("data");
        if (data == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        windows = getSystemService(WindowManager.class);
        prefs = MainActivity.prefs(this);
        density = getResources().getDisplayMetrics().density;
        frameThread = new HandlerThread("frames");
        frameThread.start();
        frames = new Handler(frameThread.getLooper());
        workThread = new HandlerThread("work");
        workThread.start();
        work = new Handler(workThread.getLooper());
        recognizer = TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());

        projection = getSystemService(MediaProjectionManager.class)
                .getMediaProjection(intent.getIntExtra("result", 0), data);
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                stopSelf();
            }
        }, main);
        measure();
        reader = newReader();
        display = projection.createVirtualDisplay("translator", width, height,
                getResources().getDisplayMetrics().densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, null);
        buildCaption();
        buildBubble();
        loadRegion();
        toast("짧게 누르면 번역, 길게 누르면 메뉴");
        return START_NOT_STICKY;
    }

    private void startAsForeground() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(
                new NotificationChannel("run", "번역기 실행 중", NotificationManager.IMPORTANCE_LOW));
        Notification notice = new Notification.Builder(this, "run")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("게임 번역기 실행 중")
                .setContentIntent(PendingIntent.getActivity(this, 0,
                        new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, notice);
        }
    }

    // ---------- 화면 캡처 ----------
    private void measure() {
        DisplayMetrics metrics = new DisplayMetrics();
        getSystemService(DisplayManager.class).getDisplay(0).getRealMetrics(metrics);
        width = metrics.widthPixels;
        height = metrics.heightPixels;
    }

    private ImageReader newReader() {
        ImageReader created = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
        // 화면이 멈춰 있으면 새 프레임이 안 오므로 마지막 프레임을 계속 들고 있는다.
        created.setOnImageAvailableListener(source -> {
            synchronized (frameLock) {
                if (source != reader) return;
                Image image = source.acquireLatestImage();
                if (image == null) return;
                if (latest != null) latest.close();
                latest = image;
            }
        }, frames);
        return created;
    }

    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (display == null) return;
        int oldWidth = width, oldHeight = height;
        measure();
        if (width == oldWidth && height == oldHeight) return;
        closeSelector();
        closeMenu();
        hideCaption();
        synchronized (frameLock) {
            if (latest != null) latest.close();
            latest = null;
            ImageReader old = reader;
            reader = newReader();
            display.resize(width, height, getResources().getDisplayMetrics().densityDpi);
            display.setSurface(reader.getSurface());
            old.close();
        }
        clampBubble();
        loadRegion();
    }

    private Bitmap crop(Rect wanted) {
        synchronized (frameLock) {
            if (latest == null) return null;
            Rect r = new Rect(wanted);
            if (!r.intersect(0, 0, latest.getWidth(), latest.getHeight())) return null;
            Image.Plane plane = latest.getPlanes()[0];
            int stride = plane.getRowStride();
            ByteBuffer source = plane.getBuffer().duplicate();
            source.position(r.top * stride);
            source.limit(Math.min(source.capacity(), r.bottom * stride));
            ByteBuffer rows = ByteBuffer.allocate(stride * r.height());
            rows.put(source);
            rows.rewind();
            Bitmap strip = Bitmap.createBitmap(stride / 4, r.height(), Bitmap.Config.ARGB_8888);
            strip.copyPixelsFromBuffer(rows);
            Bitmap out = Bitmap.createBitmap(strip, r.left, 0, r.width(), r.height())
                    .copy(Bitmap.Config.ARGB_8888, true);
            // 영역 위에 떠 있는 번역 버튼은 읽지 않게 가린다.
            Rect button = bubbleRect;
            Paint paint = new Paint();
            paint.setColor(Color.BLACK);
            new Canvas(out).drawRect(button.left - r.left, button.top - r.top,
                    button.right - r.left, button.bottom - r.top, paint);
            return out;
        }
    }

    // ---------- 인식과 번역 (작업 스레드) ----------
    private String read(Rect area, String language) throws Exception {
        Bitmap image = crop(area);
        if (image == null) throw new IllegalStateException("화면을 아직 못 받았어요");
        if (lastCrop != null && language.equals(lastLanguage) && lastCrop.sameAs(image)) return lastText;
        // 너무 작은 이미지는 인식기가 받지 않으므로 키운다.
        int shorter = Math.min(image.getWidth(), image.getHeight());
        Bitmap input = shorter >= 64 ? image : Bitmap.createScaledBitmap(image,
                image.getWidth() * 64 / shorter, image.getHeight() * 64 / shorter, true);
        Text result = Tasks.await(recognizer.process(InputImage.fromBitmap(input, 0)));
        List<Text.TextBlock> blocks = new ArrayList<>(result.getTextBlocks());
        blocks.sort((a, b) -> a.getBoundingBox().top - b.getBoundingBox().top);
        StringBuilder text = new StringBuilder();
        for (Text.TextBlock block : blocks) {
            for (Text.Line line : block.getLines()) {
                if (text.length() > 0 && !language.startsWith("zh")) text.append(' ');
                text.append(line.getText().trim());
            }
        }
        lastCrop = image;
        lastLanguage = language;
        lastText = text.toString();
        return lastText;
    }

    private String translate(String text, String language) throws Exception {
        String key = language + "\n" + text;
        String cached = cache.get(key);
        if (cached != null) return cached;
        HttpURLConnection http = (HttpURLConnection) new URL(
                "https://translate.googleapis.com/translate_a/single?client=gtx&dt=t&tl=ko&sl=" + language)
                .openConnection();
        try {
            http.setConnectTimeout(8000);
            http.setReadTimeout(8000);
            http.setDoOutput(true);
            http.setRequestProperty("User-Agent", "Mozilla/5.0");
            try (OutputStream out = http.getOutputStream()) {
                out.write(("q=" + URLEncoder.encode(text, "UTF-8")).getBytes("UTF-8"));
            }
            if (http.getResponseCode() != 200) {
                throw new IllegalStateException("번역 서버 응답 " + http.getResponseCode());
            }
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try (InputStream in = http.getInputStream()) {
                byte[] chunk = new byte[8192];
                for (int n; (n = in.read(chunk)) > 0; ) body.write(chunk, 0, n);
            }
            JSONArray parts = new JSONArray(body.toString("UTF-8")).getJSONArray(0);
            StringBuilder korean = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) {
                if (!parts.getJSONArray(i).isNull(0)) korean.append(parts.getJSONArray(i).getString(0));
            }
            if (cache.size() > 500) cache.clear();
            cache.put(key, korean.toString());
            return korean.toString();
        } finally {
            http.disconnect();
        }
    }

    private void once() {
        Rect area = region;
        if (area == null) {
            openSelector();
            return;
        }
        bubble.setText("...");
        String language = prefs.getString("language", "zh-CN");
        work.post(() -> {
            try {
                String text = read(area, language);
                if (text.isEmpty()) {
                    post(() -> {
                        hideCaption();
                        toast("글자를 못 찾았어요. 영역을 다시 잡아봐요");
                    });
                } else {
                    String korean = translate(text, language);
                    post(() -> showCaption(korean, area));
                }
            } catch (Exception error) {
                post(() -> toast("오류: " + error.getMessage()));
            }
            post(this::labelBubble);
        });
    }

    private final Runnable loop = new Runnable() {
        @Override
        public void run() {
            Rect area = region;
            if (!auto || closed || area == null) return;
            int wait = INTERVAL;
            String language = prefs.getString("language", "zh-CN");
            try {
                String text = read(area, language);
                // 한 글자씩 나오는 대사는 멈출 때까지 기다렸다가 번역한다.
                if (text.equals(previous) && !text.equals(shown)) {
                    if (text.isEmpty()) {
                        post(TranslateService.this::hideCaption);
                    } else {
                        String korean = translate(text, language);
                        post(() -> {
                            if (auto && area == region) showCaption(korean, area);
                        });
                    }
                    shown = text;
                }
                previous = text;
            } catch (Exception error) {
                post(() -> toast("오류: " + error.getMessage()));
                wait = 4000;
            }
            work.postDelayed(this, wait);
        }
    };

    private void setAuto(boolean on) {
        auto = on;
        work.removeCallbacks(loop);
        if (on) {
            work.post(() -> previous = shown = "");
            work.post(loop);
        } else {
            hideCaption();
        }
        labelBubble();
    }

    private void post(Runnable action) {
        main.post(() -> {
            if (!closed) action.run();
        });
    }

    // ---------- 떠 있는 창 ----------
    private WindowManager.LayoutParams params(int w, int h, int extraFlags) {
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(w, h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS | extraFlags,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.LEFT;
        if (Build.VERSION.SDK_INT >= 30) {
            p.setFitInsetsTypes(0);
            p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } else if (Build.VERSION.SDK_INT >= 28) {
            p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        return p;
    }

    private int dp(float value) {
        return Math.round(value * density);
    }

    private GradientDrawable shape(int color, float radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private volatile Rect bubbleRect = new Rect();

    private void buildBubble() {
        int size = dp(54);
        bubble = new TextView(this);
        bubble.setTextColor(Color.WHITE);
        bubble.setTextSize(14);
        bubble.setGravity(Gravity.CENTER);
        bubble.setContentDescription("번역 버튼");
        bubbleParams = params(size, size, 0);
        bubbleParams.x = width - size - dp(8);
        bubbleParams.y = height / 3;
        labelBubble();
        bubble.setOnTouchListener(new View.OnTouchListener() {
            float startX, startY;
            int fromX, fromY;
            boolean moved, held;
            final Runnable hold = () -> {
                held = true;
                toggleMenu();
            };

            @Override
            public boolean onTouch(View view, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = e.getRawX();
                        startY = e.getRawY();
                        fromX = bubbleParams.x;
                        fromY = bubbleParams.y;
                        moved = held = false;
                        main.postDelayed(hold, ViewConfiguration.getLongPressTimeout());
                        break;
                    case MotionEvent.ACTION_MOVE:
                        float dx = e.getRawX() - startX, dy = e.getRawY() - startY;
                        if (!moved && !held && Math.hypot(dx, dy) > dp(10)) {
                            moved = true;
                            main.removeCallbacks(hold);
                            closeMenu();
                        }
                        if (moved) {
                            bubbleParams.x = fromX + Math.round(dx);
                            bubbleParams.y = fromY + Math.round(dy);
                            clampBubble();
                        }
                        break;
                    case MotionEvent.ACTION_UP:
                        main.removeCallbacks(hold);
                        if (!moved && !held) {
                            closeMenu();
                            once();
                        }
                        break;
                    case MotionEvent.ACTION_CANCEL:
                        main.removeCallbacks(hold);
                        break;
                }
                return true;
            }
        });
        windows.addView(bubble, bubbleParams);
        clampBubble();
    }

    private void clampBubble() {
        bubbleParams.x = Math.max(0, Math.min(bubbleParams.x, width - bubbleParams.width));
        bubbleParams.y = Math.max(0, Math.min(bubbleParams.y, height - bubbleParams.height));
        windows.updateViewLayout(bubble, bubbleParams);
        bubbleRect = new Rect(bubbleParams.x, bubbleParams.y,
                bubbleParams.x + bubbleParams.width, bubbleParams.y + bubbleParams.height);
    }

    private void labelBubble() {
        bubble.setText(auto ? "자동" : "번역");
        GradientDrawable circle = shape(auto ? 0xE6C8323A : 0xE623304A, 27);
        circle.setStroke(dp(2), 0xCCFFFFFF);
        bubble.setBackground(circle);
    }

    private void toggleMenu() {
        if (menu != null) {
            closeMenu();
            return;
        }
        menu = new LinearLayout(this);
        menu.setBackground(shape(0xF223304A, 14));
        menuItem("영역", this::openSelector);
        menuItem(auto ? "자동 끄기" : "자동 켜기", () -> {
            if (region == null) openSelector();
            else setAuto(!auto);
        });
        menuItem("종료", this::stopSelf);
        menu.measure(0, 0);
        WindowManager.LayoutParams p = params(menu.getMeasuredWidth(), menu.getMeasuredHeight(),
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH);
        p.x = Math.max(0, Math.min(bubbleParams.x, width - p.width));
        p.y = bubbleParams.y + bubbleParams.height + dp(6);
        if (p.y + p.height > height) p.y = bubbleParams.y - p.height - dp(6);
        windows.addView(menu, p);
    }

    private void menuItem(String label, Runnable action) {
        TextView item = new TextView(this);
        item.setText(label);
        item.setTextColor(Color.WHITE);
        item.setTextSize(16);
        item.setPadding(dp(16), dp(14), dp(16), dp(14));
        item.setOnClickListener(v -> {
            closeMenu();
            action.run();
        });
        menu.addView(item);
    }

    private void closeMenu() {
        if (menu != null) windows.removeView(menu);
        menu = null;
    }

    private void buildCaption() {
        caption = new TextView(this);
        caption.setTextColor(Color.WHITE);
        caption.setTextSize(17);
        caption.setPadding(dp(14), dp(10), dp(14), dp(10));
        caption.setBackground(shape(0xFF111111, 8));
        caption.setVisibility(View.GONE);
        captionParams = params(1, 1, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        // 안드로이드 12부터 불투명도가 0.8을 넘으면 터치가 게임으로 통과되지 않는다.
        captionParams.alpha = 0.8f;
        windows.addView(caption, captionParams);
    }

    private void showCaption(String text, Rect area) {
        caption.setText(text);
        int most = Math.min(width, Math.max(area.width(), dp(280)));
        caption.measure(View.MeasureSpec.makeMeasureSpec(most, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        captionParams.width = caption.getMeasuredWidth();
        captionParams.height = caption.getMeasuredHeight();
        captionParams.x = Math.max(0, Math.min(area.left, width - captionParams.width));
        int above = area.top - captionParams.height - dp(6);
        captionParams.y = above >= 0 ? above
                : Math.min(area.bottom + dp(6), height - captionParams.height);
        windows.updateViewLayout(caption, captionParams);
        caption.setVisibility(View.VISIBLE);
    }

    private void hideCaption() {
        caption.setVisibility(View.GONE);
    }

    // ---------- 영역 ----------
    private String regionKey() {
        return width > height ? "region_land" : "region_port";
    }

    private void loadRegion() {
        Rect saved = Rect.unflattenFromString(prefs.getString(regionKey(), ""));
        region = saved != null && saved.intersect(0, 0, width, height) ? saved : null;
        if (region == null && auto) setAuto(false);
        else if (auto) setAuto(true);
    }

    private void openSelector() {
        if (selector != null) return;
        if (auto) setAuto(false);
        hideCaption();
        Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
        border.setStyle(Paint.Style.STROKE);
        border.setStrokeWidth(dp(3));
        border.setColor(0xFFFF3355);
        Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
        label.setColor(Color.WHITE);
        label.setTextSize(dp(18));
        label.setTextAlign(Paint.Align.CENTER);
        selector = new View(this) {
            float x1, y1, x2, y2;
            boolean dragging;

            @Override
            protected void onDraw(Canvas canvas) {
                canvas.drawColor(0x88000000);
                if (dragging) {
                    int[] at = new int[2];
                    getLocationOnScreen(at);
                    canvas.drawRect(Math.min(x1, x2) - at[0], Math.min(y1, y2) - at[1],
                            Math.max(x1, x2) - at[0], Math.max(y1, y2) - at[1], border);
                } else {
                    canvas.drawText("대사가 나오는 부분을 드래그하세요", getWidth() / 2f, dp(90), label);
                }
            }

            @Override
            public boolean onTouchEvent(MotionEvent e) {
                x2 = e.getRawX();
                y2 = e.getRawY();
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    x1 = x2;
                    y1 = y2;
                    dragging = true;
                } else if (e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                    // 화면 끝에서 시작하면 뒤로 가기 동작이 드래그를 가로챈다. 처음부터 다시 받는다.
                    dragging = false;
                    toast("화면 끝에서 조금 안쪽부터 드래그해줘요");
                } else if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                    finishSelect(new Rect(Math.round(Math.min(x1, x2)), Math.round(Math.min(y1, y2)),
                            Math.round(Math.max(x1, x2)), Math.round(Math.max(y1, y2))));
                }
                invalidate();
                return true;
            }
        };
        WindowManager.LayoutParams p = params(WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT, 0);
        // 선택하는 동안에는 포커스를 가져와 뒤로 가기가 게임으로 넘어가지 않게 한다.
        p.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        selector.setSystemUiVisibility(View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        windows.addView(selector, p);
    }

    private void finishSelect(Rect picked) {
        closeSelector();
        if (picked.width() < dp(30) || picked.height() < dp(16)
                || !picked.intersect(0, 0, width, height)) {
            toast("영역이 너무 작아요. 다시 잡아줘요");
            return;
        }
        // 화면 끝 가까이 잡았으면 끝까지 넓혀준다.
        int edge = dp(36);
        if (picked.left < edge) picked.left = 0;
        if (picked.right > width - edge) picked.right = width;
        region = picked;
        prefs.edit().putString(regionKey(), picked.flattenToString()).apply();
        // 어두운 선택 화면이 캡처에서 사라질 때까지 잠깐 기다린다.
        main.postDelayed(() -> {
            if (!closed) once();
        }, 400);
    }

    private void closeSelector() {
        if (selector != null) windows.removeView(selector);
        selector = null;
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    @Override
    public void onDestroy() {
        closed = true;
        auto = false;
        if (projection != null) {
            closeSelector();
            closeMenu();
            if (bubble != null) windows.removeView(bubble);
            if (caption != null) windows.removeView(caption);
            if (display != null) display.release();
            projection.stop();
            synchronized (frameLock) {
                if (latest != null) latest.close();
                latest = null;
                if (reader != null) reader.close();
            }
            frameThread.quitSafely();
            workThread.quitSafely();
            recognizer.close();
        }
        super.onDestroy();
    }
}
