package com.example.lenslingo;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;

import androidx.test.platform.app.InstrumentationRegistry;

import com.example.lenslingo.data.model.OcrResult;
import com.example.lenslingo.ocr.OCRRepository;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Спільні утиліти для тестів-бенчмарків (androidTest).
 */
final class TestSupport {

    private static final String TAG = "TestSupport";
    static final String APP_LOG_TAG = "LensLingoDebug";

    private TestSupport() {}

    // ---------------------------------------------------------------- зображення

    /** Малює білий аркуш із чорним текстом (по одному рядку на рядок масиву). */
    static Bitmap drawImage(String[] lines, int w, int h) {
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.WHITE);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.BLACK);
        float lineH = h / (lines.length + 2f);
        float size = lineH * 0.6f;
        p.setTextSize(size);
        float maxW = 0;
        for (String l : lines) maxW = Math.max(maxW, p.measureText(l));
        if (maxW > w * 0.9f) {
            size *= (w * 0.9f) / maxW;
            p.setTextSize(size);
        }
        float x = w * 0.05f;
        for (int i = 0; i < lines.length; i++) {
            c.drawText(lines[i], x, lineH * (i + 1.3f), p);
        }
        return bmp;
    }

    /** Зменшує зображення так, щоб довша сторона не перевищувала maxSide. */
    static Bitmap limitSide(Bitmap src, int maxSide) {
        int longer = Math.max(src.getWidth(), src.getHeight());
        if (longer <= maxSide) return src;
        float k = maxSide / (float) longer;
        return Bitmap.createScaledBitmap(src, Math.round(src.getWidth() * k),
                Math.round(src.getHeight() * k), true);
    }

    // ---------------------------------------------------------------- статистика

    static long median(List<Long> values) {
        if (values.isEmpty()) return 0;
        List<Long> s = new ArrayList<>(values);
        Collections.sort(s);
        int n = s.size();
        return n % 2 == 1 ? s.get(n / 2) : (s.get(n / 2 - 1) + s.get(n / 2)) / 2;
    }

    static long max(List<Long> values) {
        long m = 0;
        for (long v : values) m = Math.max(m, v);
        return m;
    }

    static long mean(List<Long> values) {
        if (values.isEmpty()) return 0;
        long sum = 0;
        for (long v : values) sum += v;
        return sum / values.size();
    }

    static String describe(List<Long> values) {
        return String.format(Locale.US, "median=%d ms, mean=%d ms, max=%d ms (n=%d)",
                median(values), mean(values), max(values), values.size());
    }

    static String pct(double a, double b) {
        return b == 0 ? "n/a" : String.format(Locale.US, "%.1f%%", 100.0 * a / b);
    }

    // ---------------------------------------------------------------- текст

    static String normalize(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT).replaceAll("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$", "");
    }

    /** Розбиває рядок на нормалізовані слова (порожні відкидаються). */
    static List<String> tokens(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        for (String part : text.split("\\s+")) {
            String n = normalize(part);
            if (!n.isEmpty()) out.add(n);
        }
        return out;
    }

    static int levenshtein(String a, String b) {
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] t = prev;
            prev = cur;
            cur = t;
        }
        return prev[b.length()];
    }

    static String readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toString(StandardCharsets.UTF_8.name());
    }

    // ---------------------------------------------------------------- конвеєр

    static final class Run {
        OcrResult result;
        boolean ok;
        long ms;
        String error = "";
    }

    /** Запускає повний конвеєр OCRRepository і чекає на результат. */
    static Run runPipeline(OCRRepository repo, Bitmap bmp, long timeoutMs)
            throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<OcrResult> res = new AtomicReference<>();
        AtomicReference<String> err = new AtomicReference<>();
        long start = SystemClock.elapsedRealtime();
        repo.processImage(bmp, new OCRRepository.OcrCallback() {
            @Override
            public void onSuccess(OcrResult result, boolean wasOffline) {
                res.set(result);
                latch.countDown();
            }

            @Override
            public void onFailure(Exception e) {
                err.set(String.valueOf(e));
                latch.countDown();
            }
        });
        boolean finished = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        Run r = new Run();
        r.ms = SystemClock.elapsedRealtime() - start;
        r.result = res.get();
        r.ok = finished && r.result != null;
        r.error = !finished ? "timeout" : (err.get() == null ? "" : err.get());
        return r;
    }

    // ---------------------------------------------------------------- shell / мережа / logcat

    /** Виконує shell-команду з правами shell (через UiAutomation) і повертає вивід. */
    static String shell(String cmd) {
        try {
            ParcelFileDescriptor pfd = InstrumentationRegistry.getInstrumentation()
                    .getUiAutomation().executeShellCommand(cmd);
            try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
                return readAll(in);
            }
        } catch (Exception e) {
            Log.w(TAG, "shell failed: " + cmd + " -> " + e);
            return "";
        }
    }

    static boolean hasNetwork(Context ctx) {
        ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network n = cm.getActiveNetwork();
        if (n == null) return false;
        NetworkCapabilities capabilities = cm.getNetworkCapabilities(n);
        return capabilities != null
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }

    /**
     * Вмикає/вимикає Wi-Fi та мобільні дані. Повертає true, якщо стан мережі
     * справді змінився. Увага: при налагодженні "по Wi-Fi" зв'язок із ПК обірветься,
     * тому телефон треба підключати кабелем.
     */
    static boolean setNetwork(Context ctx, boolean on) {
        shell("svc wifi " + (on ? "enable" : "disable"));
        shell("svc data " + (on ? "enable" : "disable"));
        long deadline = SystemClock.elapsedRealtime() + 30000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (hasNetwork(ctx) == on) {
                SystemClock.sleep(2000);
                return true;
            }
            SystemClock.sleep(500);
        }
        return false;
    }

    static void logcatClear() {
        shell("logcat -c");
    }

    static String logcatDump() {
        return shell("logcat -d -s " + APP_LOG_TAG + ":D");
    }

    static int count(String text, String needle) {
        int c = 0, i = 0;
        while ((i = text.indexOf(needle, i)) >= 0) {
            c++;
            i += needle.length();
        }
        return c;
    }

    /** Сума значень sent=N з рядків ONLINE_RESULT ok ... у логах застосунку. */
    static int sumSent(String log) {
        Matcher m = Pattern.compile("ONLINE_RESULT ok .*? sent=(\\d+)").matcher(log);
        int s = 0;
        while (m.find()) s += Integer.parseInt(m.group(1));
        return s;
    }
}
