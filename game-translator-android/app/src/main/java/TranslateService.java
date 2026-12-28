package com.gametranslator;

import android.animation.ValueAnimator;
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
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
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
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
    private static final int INTERVAL = 350;
    private static final int MAX_SIDE = 1600;
    static boolean running;
    static Runnable onChange;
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

    private TextView face, caption;
    private LinearLayout bubble, menu;
    private View selector;
    private WindowManager.LayoutParams bubbleParams, captionParams;
    private Rect captionLines = new Rect();
    private float density;
    private int width, height;
    private volatile Rect region;
    private volatile boolean auto, closed;

    // 아래는 작업 스레드에서만 쓴다.
    private final Map<String, String> cache = new HashMap<>();
    private Bitmap lastCrop, lastFrame;
    private int moving;
    private String lastText = "", previous = "", shown = "", lastLanguage = "", lastError = "";
    private float lastTop, lastBottom;
    private Rect coveredBy;
    private String covered;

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
        setRunning(true);
        toast("게임에서 번역 버튼을 누르세요");
        return START_NOT_STICKY;
    }

    private static void setRunning(boolean value) {
        running = value;
        if (onChange != null) onChange.run();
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
        boolean right = bubbleParams.x + bubbleParams.width / 2 > oldWidth / 2;
        bubbleParams.x = right ? width - bubbleParams.width - dp(8) : dp(8);
        bubbleParams.y = bubbleParams.y * height / oldHeight;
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
            // 영역 위에 떠 있는 번역 버튼과 자막은 읽지 않게 가린다.
            Paint paint = new Paint();
            paint.setColor(Color.BLACK);
            Canvas canvas = new Canvas(out);
            canvas.translate(-r.left, -r.top);
            canvas.drawRect(bubbleRect, paint);
            canvas.drawRect(captionRect, paint);
            return out;
        }
    }

    // ---------- 인식과 번역 (작업 스레드) ----------
    private Bitmap grab(Rect area) {
        Bitmap image = crop(area);
        if (image == null) throw new IllegalStateException("화면을 아직 못 받았어요");
        return image;
    }

    private String read(Bitmap image, String language) throws Exception {
        if (lastCrop != null && language.equals(lastLanguage) && lastCrop.sameAs(image)) return lastText;
        // 너무 작은 이미지는 인식기가 받지 않으므로 키운다.
        int shorter = Math.min(image.getWidth(), image.getHeight());
        int longer = Math.max(image.getWidth(), image.getHeight());
        // 너무 크면 느려지므로 줄인다.
        float scale = Math.max(64f / shorter, Math.min(1, (float) MAX_SIDE / longer));
        Bitmap input = scale == 1 || shorter >= 64 && longer <= MAX_SIDE ? image
                : Bitmap.createScaledBitmap(image, Math.round(image.getWidth() * scale),
                        Math.round(image.getHeight() * scale), true);
        Text result = Tasks.await(recognizer.process(InputImage.fromBitmap(input, 0)));
        List<Lines.Line> lines = new ArrayList<>();
        int top = input.getHeight(), bottom = 0;
        for (Text.TextBlock block : result.getTextBlocks()) {
            for (Text.Line line : block.getLines()) {
                // 대사창 테두리를 세로줄 글자로 읽는 일이 있어 양 끝에서 떼어낸다.
                String part = line.getText().replaceAll("^[|｜\\s]+|[|｜\\s]+$", "");
                Rect box = line.getBoundingBox();
                if (part.isEmpty() || box == null) continue;
                lines.add(new Lines.Line(part, box.left, box.top, box.right, box.bottom));
                top = Math.min(top, box.top);
                bottom = Math.max(bottom, box.bottom);
            }
        }
        lastCrop = image;
        lastLanguage = language;
        lastText = Lines.join(lines, input.getWidth(), language.startsWith("zh"));
        lastTop = (float) top / input.getHeight();
        lastBottom = (float) bottom / input.getHeight();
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
                throw new IllegalStateException(http.getResponseCode() == 429
                        ? "번역 요청이 많아 잠시 막혔어요. 조금 뒤에 다시 해보세요"
                        : "번역 서버가 요청을 받지 않아요 (응답 " + http.getResponseCode() + ")");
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

    private static String explain(Exception error) {
        if (error instanceof IOException) return "번역 서버에 연결하지 못했어요. 인터넷을 확인해주세요";
        return error instanceof IllegalStateException ? error.getMessage() : "오류: " + error.getMessage();
    }

    /** 방금 읽은 글자가 화면에서 차지하는 자리. */
    private Rect textRect(Rect area) {
        return new Rect(area.left, area.top + (int) (lastTop * area.height()),
                area.right, area.top + (int) Math.ceil(lastBottom * area.height()));
    }

    private void once() {
        Rect area = region;
        if (area == null) {
            openSelector();
            return;
        }
        setBusy(true);
        String language = prefs.getString("language", "zh-CN");
        // 자막이 대사를 덮고 있으면 걷어내고, 화면에서 사라질 때까지 잠깐 기다린다.
        boolean overlap = Rect.intersects(captionRect, area);
        if (overlap) hideCaption();
        work.postDelayed(() -> {
            try {
                String text = read(grab(area), language);
                if (text.isEmpty()) {
                    post(() -> {
                        hideCaption();
                        toast("글자를 못 찾았어요. 영역을 다시 잡아봐요");
                    });
                } else {
                    Rect lines = textRect(area);
                    String korean = translate(text, language);
                    post(() -> {
                        showCaption(korean, area, lines);
                        // 한 번 번역은 읽을 시간이 지나면 스스로 사라진다.
                        if (!auto) main.postDelayed(hide, Math.max(6000, korean.length() * 180L));
                    });
                }
            } catch (Exception error) {
                post(() -> toast(explain(error)));
            }
            post(() -> setBusy(false));
        }, overlap ? 300 : 0);
    }

    private final Runnable loop = new Runnable() {
        @Override
        public void run() {
            Rect area = region;
            if (!auto || closed || area == null) return;
            int wait = INTERVAL;
            String language = prefs.getString("language", "zh-CN");
            try {
                Rect cover = captionRect;
                Bitmap image = grab(area);
                boolean still = lastFrame != null && lastFrame.sameAs(image);
                lastFrame = image;
                moving = still ? 0 : moving + 1;
                // 한 글자씩 나오는 대사는 화면이 멈춘 뒤에 읽는다.
                // 배경이 계속 움직이면 멈추지 않으므로, 몇 번 뒤부터는 같은 글자가 두 번 읽히는지로 판단한다.
                if (!still && moving < 6) {
                    work.postDelayed(this, wait);
                    return;
                }
                String text = read(image, language);
                boolean settled = still || text.equals(previous);
                if (cover != captionRect) {  // 읽는 사이에 자막이 바뀌었으면 이번 결과는 버린다.
                    work.postDelayed(this, wait);
                    return;
                }
                if (Rect.intersects(cover, area)) {
                    // 자막이 대사 일부를 덮었다. 안 덮인 글자가 바뀌면 자막을 걷고 처음부터 다시 읽는다.
                    if (settled && cover != coveredBy) {
                        coveredBy = cover;
                        covered = text;
                    } else if (settled && !text.equals(covered)) {
                        shown = "";
                        post(TranslateService.this::hideCaption);
                    }
                } else if (settled && !text.equals(shown)) {
                    if (text.isEmpty()) {
                        post(TranslateService.this::hideCaption);
                    } else {
                        Rect lines = textRect(area);
                        String korean = translate(text, language);
                        lastError = "";
                        post(() -> {
                            if (!auto || area != region) return;
                            showCaption(korean, area, lines);
                            // 대사를 덮을 수밖에 없으면 읽을 시간만 주고 비켜준다.
                            if (Rect.intersects(captionRect, lines)) {
                                main.postDelayed(hide, Math.max(6000, korean.length() * 180L));
                            }
                        });
                    }
                    shown = text;
                }
                previous = text;
            } catch (Exception error) {
                String message = explain(error);
                // 같은 오류는 다시 번역에 성공할 때까지 한 번만 알린다.
                if (!message.equals(lastError)) post(() -> toast(message));
                lastError = message;
                wait = 4000;
            }
            work.postDelayed(this, wait);
        }
    };

    private void setAuto(boolean on) {
        auto = on;
        work.removeCallbacks(loop);
        if (on) {
            work.post(() -> {
                previous = shown = lastError = "";
                lastFrame = null;
                moving = 0;
                // 돌고 있던 반복이 스스로 다시 예약했을 수 있으므로 지우고 하나만 돌린다.
                work.removeCallbacks(loop);
                loop.run();
            });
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

    private volatile Rect bubbleRect = new Rect(), captionRect = new Rect();

    private void buildBubble() {
        int size = dp(56), more = dp(40);
        bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.VERTICAL);
        face = Ui.text(this, "", 15, Ui.TEXT, true);
        face.setGravity(Gravity.CENTER);
        face.setContentDescription("번역 버튼");
        bubble.addView(face, new LinearLayout.LayoutParams(size, size));
        TextView dots = Ui.text(this, "메뉴", 13, Ui.TEXT, false);
        dots.setGravity(Gravity.CENTER);
        dots.setContentDescription("메뉴 버튼");
        bubble.addView(dots, new LinearLayout.LayoutParams(size, more));
        bubbleParams = params(size, size + more, 0);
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
                        wake();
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
                        wake();
                        if (moved) snap();
                        if (!moved && !held) {
                            if (e.getY() > face.getHeight()) {
                                toggleMenu();
                            } else {
                                closeMenu();
                                once();
                            }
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

    private final Runnable fade = () -> bubble.animate().alpha(0.5f).setDuration(400);

    /** 만지면 또렷해지고, 안 쓰면 게임을 덜 가리게 흐려진다. */
    private void wake() {
        main.removeCallbacks(fade);
        bubble.animate().cancel();
        bubble.setAlpha(1);
        main.postDelayed(fade, 3500);
    }

    private void snap() {
        int target = bubbleParams.x + bubbleParams.width / 2 > width / 2
                ? width - bubbleParams.width - dp(8) : dp(8);
        ValueAnimator slide = ValueAnimator.ofInt(bubbleParams.x, target);
        slide.setDuration(180);
        slide.addUpdateListener(a -> {
            if (closed) return;
            bubbleParams.x = (int) a.getAnimatedValue();
            clampBubble();
        });
        slide.start();
    }

    private void labelBubble() {
        face.setText(auto ? "자동" : "번역");
        face.setBackground(Ui.shape(this, auto ? Ui.ACCENT : Ui.BACK, 12));
        face.setTextColor(Ui.on(auto ? Ui.ACCENT : Ui.BACK));
        GradientDrawable back = Ui.shape(this, Ui.BACK, 12);
        back.setStroke(dp(1), Ui.LINE);
        bubble.setBackground(back);
        wake();
    }

    private void setBusy(boolean busy) {
        labelBubble();
        if (!busy) return;
        face.setText("읽는 중");
        main.removeCallbacks(fade);
    }

    private void toggleMenu() {
        if (menu != null) {
            closeMenu();
            return;
        }
        menu = new LinearLayout(this);
        menu.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable card = Ui.shape(this, Ui.BACK, 16);
        card.setStroke(dp(1), Ui.LINE);
        menu.setBackground(card);
        menu.setPadding(dp(6), dp(6), dp(6), dp(6));
        menuItem(auto ? "자동 번역 끄기" : "자동 번역 켜기", () -> {
            if (region == null) openSelector();
            else setAuto(!auto);
        });
        menuItem(region == null ? "영역 잡기" : "영역 다시 잡기", this::openSelector);
        LinearLayout size = new LinearLayout(this);
        size.setGravity(Gravity.CENTER_VERTICAL);
        size.addView(sizeButton("−", "글자 작게", -2), new LinearLayout.LayoutParams(dp(52), -2));
        TextView title = Ui.text(this, "글자 크기", 15, Ui.TEXT, false);
        title.setGravity(Gravity.CENTER);
        size.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        size.addView(sizeButton("+", "글자 크게", 2), new LinearLayout.LayoutParams(dp(52), -2));
        menu.addView(size, new LinearLayout.LayoutParams(-1, -2));
        menuItem("번역기 끄기", this::stopSelf);
        menu.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_OUTSIDE) closeMenu();
            return false;
        });
        menu.measure(View.MeasureSpec.makeMeasureSpec(dp(204), View.MeasureSpec.EXACTLY), 0);
        WindowManager.LayoutParams p = params(menu.getMeasuredWidth(), menu.getMeasuredHeight(),
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH);
        boolean right = bubbleParams.x + bubbleParams.width / 2 > width / 2;
        p.x = right ? bubbleParams.x - p.width - dp(8) : bubbleParams.x + bubbleParams.width + dp(8);
        p.y = Math.max(dp(8), Math.min(bubbleParams.y + (bubbleParams.height - p.height) / 2,
                height - p.height - dp(8)));
        windows.addView(menu, p);
    }

    private TextView sizeButton(String label, String description, int step) {
        TextView button = Ui.button(this, label, 22, Ui.PANEL, () -> {
            Ui.stepCaptionSize(this, step);
            // 바뀐 크기를 바로 보여준다.
            boolean showing = caption.getVisibility() == View.VISIBLE;
            Rect area = region != null ? region : new Rect(0, height / 2, width, height / 2 + dp(60));
            showCaption(showing ? caption.getText().toString() : "자막은 이 크기로 보여요", area,
                    showing ? captionLines : area);
            if (!auto || !showing) main.postDelayed(hide, showing ? 6000 : 2500);
        });
        button.setMinHeight(dp(48));
        button.setContentDescription(description);
        return button;
    }

    private void menuItem(String label, Runnable action) {
        TextView item = Ui.text(this, label, 16, Ui.TEXT, false);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setMinHeight(dp(48));
        item.setPadding(dp(16), 0, dp(20), 0);
        item.setBackground(Ui.pressable(this, Ui.shape(this, 0, 11), 11));
        item.setOnClickListener(v -> {
            closeMenu();
            action.run();
        });
        menu.addView(item, new LinearLayout.LayoutParams(-1, -2));
    }

    private void closeMenu() {
        if (menu != null) windows.removeView(menu);
        menu = null;
    }

    private void buildCaption() {
        caption = new TextView(this);
        caption.setTextColor(Color.WHITE);
        caption.setLineSpacing(0, 1.2f);
        caption.setPadding(dp(14), dp(10), dp(14), dp(10));
        caption.setBackground(Ui.shape(this, 0xFF111111, 8));
        caption.setVisibility(View.GONE);
        captionParams = params(1, 1, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        // 안드로이드 12부터 불투명도가 0.8을 넘으면 터치가 게임으로 통과되지 않는다.
        captionParams.alpha = 0.8f;
        windows.addView(caption, captionParams);
    }

    /** 영역 밖에 띄우고, 자리가 없으면 영역 안에서 글자(lines)를 피해 띄운다. */
    private void showCaption(String text, Rect area, Rect lines) {
        main.removeCallbacks(hide);
        captionLines = lines;
        caption.setTextSize(Ui.captionSize(this));
        caption.setText(text);
        int most = Math.min(width, Math.max(area.width(), dp(280)));
        caption.measure(View.MeasureSpec.makeMeasureSpec(most, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        captionParams.width = caption.getMeasuredWidth();
        captionParams.height = caption.getMeasuredHeight();
        captionParams.x = Math.max(0, Math.min(area.left, width - captionParams.width));
        int room = captionParams.height + dp(6);
        if (area.top >= room) captionParams.y = area.top - room;
        else if (area.bottom + room <= height) captionParams.y = area.bottom + dp(6);
        else if (lines.top >= room) captionParams.y = lines.top - room;
        else captionParams.y = Math.max(0, Math.min(lines.bottom + dp(6), height - captionParams.height));
        captionRect = new Rect(captionParams.x, captionParams.y,
                captionParams.x + captionParams.width, captionParams.y + captionParams.height);
        windows.updateViewLayout(caption, captionParams);
        caption.setVisibility(View.VISIBLE);
    }

    private final Runnable hide = this::hideCaption;

    private void hideCaption() {
        main.removeCallbacks(hide);
        caption.setVisibility(View.GONE);
        captionRect = new Rect();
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
        border.setColor(Color.WHITE);
        Paint clear = new Paint();
        clear.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
        Rect before = region;
        Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
        label.setColor(Color.WHITE);
        label.setTextSize(dp(18));
        label.setTextAlign(Paint.Align.CENTER);
        selector = new View(this) {
            float x1, y1, x2, y2;
            boolean dragging;

            @Override
            public boolean dispatchKeyEvent(KeyEvent e) {
                if (e.getKeyCode() != KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(e);
                if (e.getAction() == KeyEvent.ACTION_UP) closeSelector();
                return true;
            }

            @Override
            protected void onAttachedToWindow() {
                super.onAttachedToWindow();
                if (Build.VERSION.SDK_INT >= 33 && findOnBackInvokedDispatcher() != null) {
                    findOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                            OnBackInvokedDispatcher.PRIORITY_DEFAULT, TranslateService.this::closeSelector);
                }
            }

            @Override
            protected void onDraw(Canvas canvas) {
                canvas.drawColor(0xA6000000);
                int[] at = new int[2];
                getLocationOnScreen(at);
                RectF hole = dragging
                        ? new RectF(Math.min(x1, x2), Math.min(y1, y2), Math.max(x1, x2), Math.max(y1, y2))
                        : before == null ? null : new RectF(before);
                if (hole != null) {
                    hole.offset(-at[0], -at[1]);
                    canvas.drawRoundRect(hole, dp(6), dp(6), clear);
                    border.setAlpha(dragging ? 255 : 110);
                    canvas.drawRoundRect(hole, dp(6), dp(6), border);
                }
                if (!dragging) {
                    float y = before != null && before.top < dp(150) ? getHeight() - dp(80) : dp(90);
                    canvas.drawText("대사가 나오는 부분을 드래그하세요", getWidth() / 2f, y, label);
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
        // 게임이 시스템 바를 숨겼을 때만 똑같이 숨긴다. 바가 바뀌면 게임 화면이 밀려 영역이 어긋난다.
        WindowInsets insets = bubble.getRootWindowInsets();
        if (Build.VERSION.SDK_INT < 30 || insets == null
                || !insets.isVisible(WindowInsets.Type.navigationBars())) {
            selector.setSystemUiVisibility(View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
        windows.addView(selector, p);
        if (Build.VERSION.SDK_INT >= 29) {
            View view = selector;
            // 화면 끝에서 시작한 드래그가 뒤로 가기로 먹히지 않게 한다. (안드로이드가 아래쪽 200dp까지만 허용)
            view.post(() -> view.setSystemGestureExclusionRects(java.util.Collections.singletonList(
                    new Rect(0, Math.max(0, view.getHeight() - dp(200)), view.getWidth(), view.getHeight()))));
        }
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
        setRunning(false);
        main.removeCallbacksAndMessages(null);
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
