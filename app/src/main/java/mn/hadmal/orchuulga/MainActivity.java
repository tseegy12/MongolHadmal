package mn.hadmal.orchuulga;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.text.method.LinkMovementMethod;
import android.text.Html;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {

    public static final String PREFS = "cfg";
    public static final String DEFAULT_MODEL = "gemini-3.5-flash-lite";

    static final String[] LANG_NAMES = {
            "Автоматаар таних", "Хятад", "Англи", "Орос", "Испани (Колумб)"
    };
    static final String[] LANG_HINTS = {
            "Detect the spoken language automatically.",
            "The spoken language is Chinese (Mandarin).",
            "The spoken language is English.",
            "The spoken language is Russian.",
            "The spoken language is Spanish (Colombian accent)."
    };

    private static final int REQ_PERMS = 10;
    private static final int REQ_PROJECTION = 11;

    private EditText keyEdit, modelEdit;
    private Spinner langSpinner;
    private SeekBar chunkBar, sizeBar;
    private TextView chunkLabel, sizeLabel, statusText;
    private SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        setContentView(buildUi());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    private View buildUi() {
        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Монгол хадмал");
        title.setTextSize(24);
        root.addView(title);

        TextView info = new TextView(this);
        info.setText(Html.fromHtml(
                "Утсан дээр тоглож буй бичлэгийн дууг сонсоод монгол хадмал гаргана.<br>"
                + "Gemini API түлхүүрийг <a href=\"https://aistudio.google.com/apikey\">aistudio.google.com/apikey</a> хаягаас үнэгүй авна.",
                Html.FROM_HTML_MODE_COMPACT));
        info.setMovementMethod(LinkMovementMethod.getInstance());
        info.setPadding(0, dp(8), 0, dp(12));
        root.addView(info);

        root.addView(label("Gemini API түлхүүр"));
        keyEdit = new EditText(this);
        keyEdit.setSingleLine(true);
        keyEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyEdit.setText(prefs.getString("apiKey", ""));
        root.addView(keyEdit);

        root.addView(label("Загвар (model)"));
        modelEdit = new EditText(this);
        modelEdit.setSingleLine(true);
        modelEdit.setText(prefs.getString("model", DEFAULT_MODEL));
        root.addView(modelEdit);

        root.addView(label("Бичлэгийн хэл"));
        langSpinner = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, LANG_NAMES) {
            @Override
            public View getView(int pos, View convert, android.view.ViewGroup parent) {
                View v = super.getView(pos, convert, parent);
                ((TextView) v).setTextColor(keyEdit.getCurrentTextColor());
                ((TextView) v).setTextSize(18);
                return v;
            }
        };
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        langSpinner.setAdapter(ad);
        langSpinner.setSelection(Math.min(prefs.getInt("lang", 0), LANG_NAMES.length - 1));
        root.addView(langSpinner);

        chunkLabel = label("");
        root.addView(chunkLabel);
        chunkBar = new SeekBar(this);
        chunkBar.setMax(8);                                // 2..10 секунд
        chunkBar.setProgress(prefs.getInt("chunk", 3) - 2);
        chunkBar.setOnSeekBarChangeListener(simpleSeek(() -> updateLabels()));
        root.addView(chunkBar);

        sizeLabel = label("");
        root.addView(sizeLabel);
        sizeBar = new SeekBar(this);
        sizeBar.setMax(20);                                // 12..32 sp
        sizeBar.setProgress(prefs.getInt("textSize", 18) - 12);
        sizeBar.setOnSeekBarChangeListener(simpleSeek(() -> updateLabels()));
        root.addView(sizeBar);
        updateLabels();

        Button test = new Button(this);
        test.setText("API шалгах");
        test.setOnClickListener(v -> testApi());
        root.addView(test);

        Button start = new Button(this);
        start.setText("▶ Эхлүүлэх");
        start.setOnClickListener(v -> startFlow());
        root.addView(start);

        Button stop = new Button(this);
        stop.setText("■ Зогсоох");
        stop.setOnClickListener(v -> {
            startService(new Intent(this, CaptureService.class).setAction(CaptureService.ACTION_STOP));
            statusText.postDelayed(this::refreshStatus, 400);
        });
        root.addView(stop);

        statusText = new TextView(this);
        statusText.setPadding(0, dp(12), 0, 0);
        root.addView(statusText);

        TextView help = new TextView(this);
        help.setPadding(0, dp(16), 0, 0);
        help.setText("Заавар:\n"
                + "1. Түлхүүрээ оруулаад «API шалгах» дарна.\n"
                + "2. «Эхлүүлэх» дарж, зөвшөөрлүүдийг өгнө. Дэлгэц хуваалцах асуултад «Бүтэн дэлгэц»-ийг сонгоно.\n"
                + "3. YouTube гэх мэт аппаа нээж бичлэгээ тоглуулна. Хадмал доод хэсэгт гарна, чирж зөөж болно.\n"
                + "4. Зогсоохдоо мэдэгдлийн «Зогсоох» товчийг дарна.\n\n"
                + "Зарим апп (Netflix гэх мэт) дуугаа бичүүлэхийг хориглодог тул тэдгээр дээр ажиллахгүй.");
        root.addView(help);

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        return sv;
    }

    private TextView label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setPadding(0, dp(10), 0, 0);
        return t;
    }

    private void updateLabels() {
        chunkLabel.setText("Хэсгийн урт: " + (chunkBar.getProgress() + 2)
                + " сек (богино = хурдан, урт = илүү зөв)");
        sizeLabel.setText("Үсгийн хэмжээ: " + (sizeBar.getProgress() + 12));
    }

    private void save() {
        prefs.edit()
                .putString("apiKey", keyEdit.getText().toString().trim())
                .putString("model", modelEdit.getText().toString().trim().isEmpty()
                        ? DEFAULT_MODEL : modelEdit.getText().toString().trim())
                .putInt("lang", langSpinner.getSelectedItemPosition())
                .putInt("chunk", chunkBar.getProgress() + 2)
                .putInt("textSize", sizeBar.getProgress() + 12)
                .apply();
    }

    private void refreshStatus() {
        if (statusText == null) return;
        statusText.setText(CaptureService.running ? "Төлөв: ажиллаж байна" : "Төлөв: зогссон");
    }

    private void testApi() {
        save();
        final String key = prefs.getString("apiKey", "");
        final String model = prefs.getString("model", DEFAULT_MODEL);
        if (key.isEmpty()) { toast("API түлхүүрээ оруулна уу"); return; }
        statusText.setText("Шалгаж байна…");
        new Thread(() -> {
            String msg;
            try {
                msg = "✓ Ажиллаж байна: " + Gemini.ping(key, model);
            } catch (Exception e) {
                msg = "✗ Алдаа: " + e.getMessage();
            }
            final String m = msg;
            runOnUiThread(() -> statusText.setText(m));
        }).start();
    }

    // ---------------- Эхлүүлэх дараалал ----------------

    private void startFlow() {
        save();
        if (prefs.getString("apiKey", "").isEmpty()) { toast("API түлхүүрээ оруулна уу"); return; }

        List<String> need = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), REQ_PERMS);
            return;
        }

        if (!Settings.canDrawOverlays(this)) {
            toast("«Бусад аппын дээр харуулах» зөвшөөрлийг асаагаад буцаж ирнэ үү");
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
            return;
        }

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        Intent capture;
        if (Build.VERSION.SDK_INT >= 34) {
            capture = mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay());
        } else {
            capture = mpm.createScreenCaptureIntent();
        }
        startActivityForResult(capture, REQ_PROJECTION);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQ_PERMS) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startFlow();
        } else {
            toast("Дуу авах (микрофон) зөвшөөрөл шаардлагатай");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PROJECTION) return;
        if (resultCode != RESULT_OK || data == null) {
            toast("Дэлгэц хуваалцахыг зөвшөөрөөгүй");
            return;
        }
        Intent svc = new Intent(this, CaptureService.class)
                .setAction(CaptureService.ACTION_START)
                .putExtra(CaptureService.EXTRA_CODE, resultCode)
                .putExtra(CaptureService.EXTRA_DATA, data);
        startForegroundService(svc);
        toast("Эхэллээ. Одоо бичлэгээ тоглуулна уу.");
        statusText.postDelayed(this::refreshStatus, 600);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private static SeekBar.OnSeekBarChangeListener simpleSeek(Runnable r) {
        return new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) { r.run(); }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        };
    }
}
