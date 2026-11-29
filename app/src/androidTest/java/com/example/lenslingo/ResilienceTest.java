package com.example.lenslingo;

import static org.junit.Assert.assertFalse;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.example.lenslingo.data.Prefs;
import com.example.lenslingo.data.model.OcrWord;
import com.example.lenslingo.ocr.OCRRepository;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Надійність гібридного режиму. Для кожного сценарію збою запускається повний
 * конвеєр застосунку N разів, і підраховується:
 *   - скільки разів користувач отримав результат (delivered);
 *   - скільки з них онлайн, скільки через офлайн-режим;
 *   - час до результату.
 * "Застосунок лише з онлайн-розпізнаванням" у таких самих умовах дав би
 * лише онлайн-результати (рядок baseline).
 *
 * ПЕРЕД ЗАПУСКОМ:
 *   1) потрібна невелика зміна в OCRRepository (метод setModelsForTest, див. опис);
 *   2) один раз переклади іспанський текст онлайн у застосунку, щоб завантажилась
 *      офлайн-модель es (інакше в сценарії без мережі переклади будуть порожніми);
 *   3) телефон підключений кабелем (сценарій без мережі вимикає Wi-Fi та дані).
 */
@RunWith(AndroidJUnit4.class)
public class ResilienceTest {

    private static final String TAG = "Resilience";
    private static final int N = 10;
    private static final long PAUSE_ONLINE_MS = 5000;   // ліміт 15 запитів/хв
    private static final long PAUSE_FAST_MS = 500;
    private static final long TIMEOUT_MS = 40000;

    private static final String[] LINES = {
            "Menú del día", "Sopa de verduras", "Paella valenciana",
            "Flan casero", "Pan con tomate", "Agua y vino"
    };

    private Context ctx;

    @Before
    public void setUp() {
        ctx = InstrumentationRegistry.getInstrumentation().getTargetContext();
        assertFalse("GEMINI_API_KEY is empty", BuildConfig.GEMINI_API_KEY.isEmpty());
        Prefs.setOnlineTranslation(ctx, true);
    }

    @After
    public void restoreNetwork() {
        Prefs.setOnlineTranslation(ctx, true);
        TestSupport.setNetwork(ctx, true);
    }

    private static final class Scenario {
        String name;
        int delivered, online, offline, switches, translatedSum, wordsSum;
        List<Long> ms = new ArrayList<>();
    }

    private Scenario run(String name, String[] models, long pauseMs, Bitmap bmp)
            throws Exception {
        OCRRepository repo = new OCRRepository(ctx);
        repo.setModelsForTest(models);

        Scenario s = new Scenario();
        s.name = name;
        for (int i = 1; i <= N; i++) {
            TestSupport.logcatClear();
            TestSupport.Run r = TestSupport.runPipeline(repo, bmp, TIMEOUT_MS);
            String log = TestSupport.logcatDump();
            s.switches += TestSupport.count(log, "MODEL SWITCH");
            if (r.ok) {
                s.delivered++;
                s.ms.add(r.ms);
                if (r.result.fromOnlineMode) s.online++;
                else s.offline++;
                int words = 0, translated = 0;
                for (OcrWord w : r.result.words) {
                    if (w.kind == OcrWord.KIND_NOISE) continue;
                    words++;
                    if (w.translation != null && !w.translation.trim().isEmpty()) translated++;
                }
                s.wordsSum += words;
                s.translatedSum += translated;
            }
            Log.d(TAG, String.format(Locale.US, "%s run=%d ok=%b online=%b ms=%d %s",
                    name, i, r.ok, r.ok && r.result.fromOnlineMode, r.ms, r.error));
            Thread.sleep(pauseMs);
        }
        return s;
    }

    private static String[] prepend(String first, String[] rest) {
        String[] out = new String[rest.length + 1];
        out[0] = first;
        System.arraycopy(rest, 0, out, 1, rest.length);
        return out;
    }

    @Test
    public void measureResilience() throws Exception {
        String[] defaults = BuildConfig.GEMINI_MODELS.split("\\s*,\\s*");
        Bitmap bmp = TestSupport.drawImage(LINES, 1280, 960);
        List<Scenario> all = new ArrayList<>();

        all.add(run("A normal (model cascade)", defaults, PAUSE_ONLINE_MS, bmp));
        all.add(run("B one model only", new String[]{defaults[0]}, PAUSE_ONLINE_MS, bmp));
        all.add(run("C first model unavailable", prepend("nonexistent-model-a", defaults),
                PAUSE_ONLINE_MS, bmp));
        all.add(run("D all models unavailable",
                new String[]{"nonexistent-model-a", "nonexistent-model-b"}, PAUSE_FAST_MS, bmp));

        if (TestSupport.setNetwork(ctx, false)) {
            all.add(run("E no network", defaults, PAUSE_FAST_MS, bmp));
        } else {
            Log.d(TAG, "E no network: SKIPPED (не вдалося вимкнути мережу; вимкни її вручну "
                    + "і запусти тест ще раз лише для цього сценарію)");
        }
        TestSupport.setNetwork(ctx, true);

        Log.d(TAG, "===== SUMMARY (N=" + N + " per scenario) =====");
        for (Scenario s : all) {
            Log.d(TAG, String.format(Locale.US,
                    "%s: delivered=%d/%d (%s) | online=%d offline=%d | "
                            + "online-only baseline=%d/%d (%s) | model switches=%d | "
                            + "translated words=%s | time %s",
                    s.name, s.delivered, N, TestSupport.pct(s.delivered, N),
                    s.online, s.offline,
                    s.online, N, TestSupport.pct(s.online, N),
                    s.switches,
                    TestSupport.pct(s.translatedSum, s.wordsSum),
                    TestSupport.describe(s.ms)));
        }
        Log.d(TAG, "===== END =====");
    }
}
