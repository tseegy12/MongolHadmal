package mn.hadmal.orchuulga;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** Gemini API-тай харилцах хэсэг (REST, нэмэлт сангүй). */
public final class Gemini {

    public static final int SAMPLE_RATE = 16000;

    private Gemini() {}

    /** Яриаг таньж, монгол руу орчуулна. Яриа байхгүй бол хоосон мөр буцаана. */
    public static String translateAudio(String apiKey, String model, byte[] pcm16,
                                        String languageHint, String context) throws Exception {
        String wavB64 = Base64.encodeToString(toWav(pcm16), Base64.NO_WRAP);

        String prompt =
                "You are a live subtitle translator. The attached audio is a short segment of a video. "
                + languageHint + " "
                + "Listen to the speech and translate it into natural, fluent Mongolian written in Cyrillic script. "
                + "Output ONLY the Mongolian translation as plain text: no quotes, no original-language text, "
                + "no transcription, no explanations. Keep numbers, units and technical terms accurate. "
                + "If the segment contains no intelligible speech (silence, music, noise), output exactly: -";
        if (context != null && !context.isEmpty()) {
            prompt += "\nPrevious subtitles, for context only (do not repeat them):\n" + context;
        }

        JSONObject inline = new JSONObject()
                .put("mime_type", "audio/wav")
                .put("data", wavB64);
        JSONArray parts = new JSONArray()
                .put(new JSONObject().put("inline_data", inline))
                .put(new JSONObject().put("text", prompt));
        JSONObject body = new JSONObject()
                .put("contents", new JSONArray().put(new JSONObject().put("role", "user").put("parts", parts)))
                .put("generationConfig", new JSONObject().put("temperature", 0.2).put("maxOutputTokens", 300));

        String out = call(apiKey, model, body).trim();
        if (out.equals("-") || out.equals("—")) return "";
        return out;
    }

    /** Түлхүүр болон загварын нэрийг шалгах энгийн хүсэлт. */
    public static String ping(String apiKey, String model) throws Exception {
        JSONObject body = new JSONObject().put("contents", new JSONArray().put(
                new JSONObject().put("role", "user").put("parts", new JSONArray().put(
                        new JSONObject().put("text", "Translate to Mongolian (Cyrillic), output only the translation: Hello, the connection works.")))));
        return call(apiKey, model, body).trim();
    }

    private static String call(String apiKey, String model, JSONObject body) throws Exception {
        URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models/"
                + model.trim() + ":generateContent");
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("x-goog-api-key", apiKey.trim());
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            InputStream is = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
            String resp = is == null ? "" : readAll(is);
            if (code < 200 || code >= 300) {
                String msg = resp;
                try {
                    msg = new JSONObject(resp).getJSONObject("error").getString("message");
                } catch (Exception ignored) {}
                throw new Exception("HTTP " + code + ": " + msg);
            }
            JSONObject json = new JSONObject(resp);
            JSONArray cands = json.optJSONArray("candidates");
            if (cands == null || cands.length() == 0) return "";
            JSONObject content = cands.getJSONObject(0).optJSONObject("content");
            if (content == null) return "";
            JSONArray outParts = content.optJSONArray("parts");
            if (outParts == null) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < outParts.length(); i++) {
                JSONObject p = outParts.getJSONObject(i);
                if (p.optBoolean("thought", false)) continue;
                sb.append(p.optString("text", ""));
            }
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close();
        return bos.toString("UTF-8");
    }

    /** 16 кГц, моно, 16-бит PCM-ийг WAV болгоно. */
    static byte[] toWav(byte[] pcm) {
        int dataLen = pcm.length;
        ByteBuffer b = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        b.putInt(36 + dataLen);
        b.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        b.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        b.putInt(16);
        b.putShort((short) 1);              // PCM
        b.putShort((short) 1);              // моно
        b.putInt(SAMPLE_RATE);
        b.putInt(SAMPLE_RATE * 2);          // byte rate
        b.putShort((short) 2);              // block align
        b.putShort((short) 16);             // bits per sample
        b.put("data".getBytes(StandardCharsets.US_ASCII));
        b.putInt(dataLen);
        b.put(pcm);
        return b.array();
    }
}
