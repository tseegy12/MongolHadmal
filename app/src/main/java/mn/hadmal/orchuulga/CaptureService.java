package mn.hadmal.orchuulga;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Утаснаас гарч буй дууг авч, Gemini-ээр орчуулж, дэлгэцэн дээр хадмал харуулна. */
public class CaptureService extends Service {

    public static final String ACTION_START = "mn.hadmal.orchuulga.START";
    public static final String ACTION_STOP = "mn.hadmal.orchuulga.STOP";
    public static final String EXTRA_CODE = "code";
    public static final String EXTRA_DATA = "data";

    public static volatile boolean running = false;

    private static final String CHANNEL = "hadmal";
    private static final int NOTIF_ID = 1;

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private AudioRecord recorder;
    private Thread captureThread;
    private Thread workerThread;
    private volatile boolean active = false;
    private final ArrayBlockingQueue<Object[]> queue = new ArrayBlockingQueue<>(3);
    private final java.util.concurrent.atomic.AtomicLong seqGen = new java.util.concurrent.atomic.AtomicLong();
    private long shownSeq = -1;
    private Thread workerThread2;

    private WindowManager wm;
    private TextView overlay;
    private WindowManager.LayoutParams overlayParams;

    private String apiKey, model, langHint;
    private int chunkSec;
    private float textSize;
    private String prevSub = "", lastSub = "";

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (active) return START_NOT_STICKY;

        startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);

        int code = intent.getIntExtra(EXTRA_CODE, 0);
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        if (data == null) { stopSelf(); return START_NOT_STICKY; }

        SharedPreferences p = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        apiKey = p.getString("apiKey", "");
        model = p.getString("model", MainActivity.DEFAULT_MODEL);
        langHint = MainActivity.LANG_HINTS[Math.max(0, Math.min(p.getInt("lang", 0), MainActivity.LANG_HINTS.length - 1))];
        chunkSec = p.getInt("chunk", 3);
        textSize = p.getInt("textSize", 18);

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        try {
            projection = mpm.getMediaProjection(code, data);
        } catch (Exception e) {
            projection = null;
        }
        if (projection == null) { stopSelf(); return START_NOT_STICKY; }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { main.post(CaptureService.this::stopSelf); }
        }, main);

        showOverlay();
        active = true;
        running = true;
        if (!startRecorder()) {
            setSubtitle("Дуу авч чадсангүй. Микрофоны зөвшөөрлийг шалгана уу.", true);
            return START_NOT_STICKY;
        }
        startWorker();
        setSubtitle("Бичлэгийн дууг сонсож байна…", true);
        return START_NOT_STICKY;
    }

    // ---------------- Дуу авах ----------------

    @SuppressLint("MissingPermission")
    private boolean startRecorder() {
        try {
            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(Gemini.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build();
            int min = AudioRecord.getMinBufferSize(Gemini.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            recorder = new AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(Math.max(min * 4, Gemini.SAMPLE_RATE * 2))
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build();
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) return false;
            recorder.startRecording();
        } catch (Exception e) {
            return false;
        }

        captureThread = new Thread(this::captureLoop, "capture");
        captureThread.start();
        return true;
    }

    private void captureLoop() {
        final int block = Gemini.SAMPLE_RATE / 10;            // 0.1 секунд
        final int minSamples = Gemini.SAMPLE_RATE * chunkSec;  // хамгийн бага урт
        final int maxSamples = minSamples + Gemini.SAMPLE_RATE * 3 / 2; // хамгийн их урт (+1.5 сек)
        final double quiet = 600;                              // нам гүм гэж үзэх RMS
        final double speech = 250;                             // хэсэгт дуу байгаа эсэх

        short[] buf = new short[block];
        ByteArrayOutputStream chunk = new ByteArrayOutputStream(maxSamples * 2);
        int samples = 0;
        double energy = 0;

        while (active) {
            int n = recorder.read(buf, 0, block);
            if (n <= 0) continue;
            double sum = 0;
            for (int i = 0; i < n; i++) {
                short s = buf[i];
                sum += (double) s * s;
                chunk.write(s & 0xff);
                chunk.write((s >> 8) & 0xff);
            }
            samples += n;
            energy += sum;
            double blockRms = Math.sqrt(sum / n);

            // Өгүүлбэрийн завсар (нам гүм) дээр тасална, эсвэл хэт урт болвол заавал тасална.
            boolean cut = (samples >= minSamples && blockRms < quiet) || samples >= maxSamples;
            if (cut) {
                double rms = Math.sqrt(energy / samples);
                if (rms > speech) {
                    Object[] item = {seqGen.getAndIncrement(), chunk.toByteArray()};
                    if (!queue.offer(item)) {      // хоцорвол хамгийн хуучныг хаяна
                        queue.poll();
                        queue.offer(item);
                    }
                }
                chunk.reset();
                samples = 0;
                energy = 0;
            }
        }
    }

    // ---------------- Орчуулга ----------------

    private void startWorker() {
        workerThread = new Thread(this::workerLoop, "translate1");
        workerThread2 = new Thread(this::workerLoop, "translate2");
        workerThread.start();
        workerThread2.start();
    }

    /** Хоёр урсгал зэрэг орчуулна; дарааллаа алдсан хоцорсон хариуг хаяна. */
    private void workerLoop() {
        while (active) {
            Object[] item;
            try {
                item = queue.poll(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                break;
            }
            if (item == null) continue;
            long seq = (Long) item[0];
            byte[] pcm = (byte[]) item[1];
            try {
                String ctx;
                synchronized (this) { ctx = (prevSub + "\n" + lastSub).trim(); }
                String mn = Gemini.translateAudio(apiKey, model, pcm, langHint, ctx);
                if (mn.isEmpty()) continue;
                synchronized (this) {
                    if (seq <= shownSeq) continue;
                    shownSeq = seq;
                    prevSub = lastSub;
                    lastSub = mn;
                }
                setSubtitle(null, false);
            } catch (Exception e) {
                setSubtitle("Алдаа: " + e.getMessage(), true);
            }
        }
    }

    // ---------------- Хадмалын цонх ----------------

    @SuppressLint("ClickableViewAccessibility")
    private void showOverlay() {
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        overlay = new TextView(this);
        overlay.setTextColor(Color.WHITE);
        overlay.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSize);
        overlay.setShadowLayer(4f, 0f, 0f, Color.BLACK);
        overlay.setMaxLines(5);
        int pad = dp(12);
        overlay.setPadding(pad, dp(8), pad, dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xB3000000);
        bg.setCornerRadius(dp(12));
        overlay.setBackground(bg);
        overlay.setGravity(Gravity.CENTER_HORIZONTAL);

        overlayParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        overlayParams.gravity = Gravity.BOTTOM;
        overlayParams.y = dp(120);
        overlayParams.horizontalMargin = 0.03f;

        // Чирж байрлалыг өөрчилнө.
        overlay.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.setTag(new float[]{e.getRawY(), overlayParams.y});
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float[] st = (float[]) v.getTag();
                    if (st != null) {
                        overlayParams.y = (int) (st[1] - (e.getRawY() - st[0]));
                        if (overlayParams.y < 0) overlayParams.y = 0;
                        wm.updateViewLayout(overlay, overlayParams);
                    }
                    return true;
                default:
                    return false;
            }
        });

        try {
            wm.addView(overlay, overlayParams);
        } catch (Exception e) {
            overlay = null;   // зөвшөөрөлгүй бол цонхгүйгээр үргэлжлүүлнэ
        }
    }

    /** status != null бол түр мэдэгдэл; үгүй бол сүүлийн хоёр хадмалыг харуулна. */
    private void setSubtitle(String status, boolean isStatus) {
        main.post(() -> {
            if (overlay == null) return;
            if (isStatus) {
                overlay.setText(status);
                return;
            }
            SpannableStringBuilder sb = new SpannableStringBuilder();
            if (!prevSub.isEmpty()) {
                sb.append(prevSub);
                sb.setSpan(new ForegroundColorSpan(0xFFBBBBBB), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new RelativeSizeSpan(0.85f), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.append("\n");
            }
            sb.append(lastSub);
            overlay.setText(sb);
        });
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    // ---------------- Мэдэгдэл ----------------

    private Notification buildNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Хадмал орчуулга",
                    NotificationManager.IMPORTANCE_LOW));
        }
        Intent stop = new Intent(this, CaptureService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 2, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("Монгол хадмал ажиллаж байна")
                .setContentText("Бичлэгийн дууг орчуулж байна")
                .setContentIntent(openPi)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Зогсоох", stopPi).build())
                .build();
    }

    @Override
    public void onDestroy() {
        active = false;
        running = false;
        if (captureThread != null) {
            try { captureThread.join(500); } catch (InterruptedException ignored) {}
        }
        if (workerThread != null) workerThread.interrupt();
        if (workerThread2 != null) workerThread2.interrupt();
        if (recorder != null) {
            try { recorder.stop(); } catch (Exception ignored) {}
            recorder.release();
            recorder = null;
        }
        if (projection != null) {
            try { projection.stop(); } catch (Exception ignored) {}
            projection = null;
        }
        if (overlay != null && wm != null) {
            try { wm.removeView(overlay); } catch (Exception ignored) {}
            overlay = null;
        }
        super.onDestroy();
    }
}
