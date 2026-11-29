package com.example.lenslingo;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.SystemClock;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.example.lenslingo.data.Prefs;
import com.example.lenslingo.data.model.OcrResult;
import com.example.lenslingo.data.model.OcrWord;
import com.example.lenslingo.ocr.LocalMLDataSource;
import com.example.lenslingo.ocr.OCRRepository;
import com.google.mlkit.vision.common.InputImage;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Порівнює якість розпізнавання та перекладу:
 *   1) ML Kit без Gemini (офлайн-шлях застосунку);
 *   2) ML Kit + Gemini (онлайн-шлях застосунку).
 *
 * Дані: папка app/src/androidTest/assets/ocr/ із зображеннями name.jpg (або .png).
 * Поруч можна покласти name.txt з еталонним текстом (будь-який текст «як є»: цифри, ціни
 * та однолітерні слова відфільтровуються автоматично). Без .txt для зображення рахуються
 * лише покриття перекладу, час і CSV для ручної оцінки, без recall/precision/CER.
 *
 * Метрики (слова порівнюються без урахування регістру й розділових знаків):
 *   - recall    — частка еталонних слів, знайдених у результаті;
 *   - precision — частка слів результату, що є в еталоні;
 *   - CER       — частка помилкових символів (без урахування порядку слів);
 *   - coverage  — частка слів, для яких отримано переклад.
 *
 * Результат: Logcat (тег OcrAccuracy) і файл translations.csv для ручної оцінки перекладів.
 */
@RunWith(AndroidJUnit4.class)
public class OcrAccuracyTest {

    private static final String TAG = "OcrAccuracy";
    private static final int ONLINE_REPEATS = 3;
    private static final long PAUSE_MS = 5000;      // не впиратися в ліміт 15 запитів/хв
    private static final long TIMEOUT_MS = 40000;
    private static final int MAX_SIDE = 1920;       // як у вимогах: зображення до 1920×1080
    private static final int MAX_CSV_ROWS_PER_IMAGE = 20;

    private final Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();

    @After
    public void restorePrefs() {
        Prefs.setOnlineTranslation(target, true);
    }

    private static final class Metrics {
        int gt, hits, rec, edits, gtChars;

        void add(List<String> gtTokens, List<String> recTokens) {
            gt += gtTokens.size();
            rec += recTokens.size();

            Map<String, Integer> pool = new HashMap<>();
            for (String r : recTokens) pool.merge(r, 1, Integer::sum);
            for (String g : gtTokens) {
                Integer c = pool.get(g);
                if (c != null && c > 0) {
                    hits++;
                    pool.put(g, c - 1);
                }
            }

            boolean[] used = new boolean[recTokens.size()];
            for (String g : gtTokens) {
                gtChars += g.length();
                int best = g.length();
                int bestIdx = -1;
                for (int j = 0; j < recTokens.size(); j++) {
                    if (used[j]) continue;
                    int d = TestSupport.levenshtein(g, recTokens.get(j));
                    if (d < best) {
                        best = d;
                        bestIdx = j;
                    }
                }
                if (bestIdx >= 0) used[bestIdx] = true;
                edits += best;
            }
        }

        String line() {
            return String.format(Locale.US, "recall=%s precision=%s CER=%s",
                    TestSupport.pct(hits, gt), TestSupport.pct(hits, rec), TestSupport.pct(edits, gtChars));
        }
    }

    private static List<String> tokensOf(List<OcrWord> words, boolean skipNoise) {
        List<String> out = new ArrayList<>();
        for (OcrWord w : words) {
            if (skipNoise && w.kind == OcrWord.KIND_NOISE) continue;
            out.addAll(TestSupport.tokens(w.shownText()));
        }
        return out;
    }

    private static int[] coverage(List<OcrWord> words) {
        int total = 0, translated = 0;
        for (OcrWord w : words) {
            if (w.kind == OcrWord.KIND_NOISE) continue;
            total++;
            if (w.translation != null && !w.translation.trim().isEmpty()) translated++;
        }
        return new int[]{translated, total};
    }

    /**
     * Еталонний текст: слова, які застосунок міг би запропонувати користувачу
     * (мінімум 2 літери, лише літери, дефіс/апостроф усередині). Цифри, ціни, символи
     * й однолітерні слова відкидаються автоматично, тож у .txt можна вставити
     * текст "як є" (наприклад, скопійований зі сторінки).
     */
    private static List<String> groundTruth(String text) {
        List<String> out = new ArrayList<>();
        for (String t : TestSupport.tokens(text)) {
            if (t.length() >= 2 && t.matches("\\p{L}+(?:['\u2019\\-]\\p{L}+)*")) out.add(t);
        }
        return out;
    }

    private static String csv(String s) {
        return "\"" + (s == null ? "" : s.replace("\"", "\"\"")) + "\"";
    }

    private static Bitmap decode(Context testCtx, String file) throws Exception {
        Bitmap raw = BitmapFactory.decodeStream(testCtx.getAssets().open("ocr/" + file));
        return TestSupport.limitSide(raw, MAX_SIDE);
    }

    private static OcrResult mlKitOnly(LocalMLDataSource ml, Bitmap bmp, long[] msOut) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<OcrResult> res = new AtomicReference<>();
        long start = SystemClock.elapsedRealtime();
        ml.recognizeText(InputImage.fromBitmap(bmp, 0), new LocalMLDataSource.OcrCallback() {
            @Override
            public void onSuccess(OcrResult result) {
                res.set(result);
                latch.countDown();
            }

            @Override
            public void onFailure(Exception e) {
                latch.countDown();
            }
        });
        latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS);
        msOut[0] = SystemClock.elapsedRealtime() - start;
        return res.get();
    }

    @Test
    public void measureAccuracy() throws Exception {
        assertFalse("GEMINI_API_KEY is empty", BuildConfig.GEMINI_API_KEY.isEmpty());

        Context testCtx = InstrumentationRegistry.getInstrumentation().getContext();
        String[] files = testCtx.getAssets().list("ocr");
        assertTrue("Немає папки androidTest/assets/ocr", files != null && files.length > 0);

        Set<String> all = new HashSet<>(Arrays.asList(files));
        List<String> images = new ArrayList<>();
        for (String f : files) {
            String lower = f.toLowerCase(Locale.ROOT);
            if (!(lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png"))) continue;
            String base = f.substring(0, f.lastIndexOf('.'));
            images.add(f);
        }
        java.util.Collections.sort(images);
        assertTrue("Не знайдено зображень", !images.isEmpty());

        LocalMLDataSource ml = new LocalMLDataSource();
        OCRRepository repo = new OCRRepository(target);

        Metrics mOffline = new Metrics();
        Metrics mOnline = new Metrics();
        int offTr = 0, offTotal = 0, onTr = 0, onTotal = 0;
        int onlineRuns = 0, onlineOk = 0, switches = 0, gtImages = 0;
        int sent = 0, mismatch = 0, remap = 0, missing = 0;
        List<Long> mlMs = new ArrayList<>();
        List<Long> offMs = new ArrayList<>();
        List<Long> onMs = new ArrayList<>();

        File dir = new File(target.getExternalFilesDir(null), "ocr_benchmark");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File csvFile = new File(dir, "translations.csv");

        try (Writer csv = new OutputStreamWriter(new FileOutputStream(csvFile), StandardCharsets.UTF_8)) {
            csv.write("\uFEFF");
            csv.write("image,raw_ocr,shown_online,kind_online,translation_offline,translation_online,"
                    + "score_offline(0-2),score_online(0-2)\n");

            for (String file : images) {
                String base = file.substring(0, file.lastIndexOf('.'));
                List<String> gt = all.contains(base + ".txt")
                        ? groundTruth(TestSupport.readAll(testCtx.getAssets().open("ocr/" + base + ".txt")))
                        : null;
                if (gt != null) gtImages++;
                Bitmap bmp = decode(testCtx, file);
                Log.d(TAG, "--- " + file + " " + bmp.getWidth() + "x" + bmp.getHeight()
                        + " gt_words=" + (gt == null ? "none (no .txt)" : String.valueOf(gt.size())));

                // 1) лише ML Kit (час розпізнавання)
                long[] t = new long[1];
                OcrResult raw = mlKitOnly(ml, bmp, t);
                mlMs.add(t[0]);
                if (raw == null) {
                    Log.d(TAG, "ML Kit failed on " + file);
                    continue;
                }

                // 2) повний конвеєр, онлайн-шлях (кілька повторів, бо відповідь моделі змінюється).
                // Онлайн іде першим: після успіху застосунок завантажує офлайн-модель мови,
                // тож наступний офлайн-прогін уже має потрібну модель перекладу.
                Prefs.setOnlineTranslation(target, true);
                TestSupport.Run firstOnline = null;
                for (int rep = 1; rep <= ONLINE_REPEATS; rep++) {
                    TestSupport.logcatClear();
                    TestSupport.Run on = TestSupport.runPipeline(repo, bmp, TIMEOUT_MS);
                    String log = TestSupport.logcatDump();
                    onlineRuns++;
                    switches += TestSupport.count(log, "MODEL SWITCH");
                    if (on.ok && on.result.fromOnlineMode) {
                        onlineOk++;
                        onMs.add(on.ms);
                        if (gt != null) mOnline.add(gt, tokensOf(on.result.words, true));
                        int[] c2 = coverage(on.result.words);
                        onTr += c2[0];
                        onTotal += c2[1];
                        sent += TestSupport.sumSent(log);
                        mismatch += TestSupport.count(log, "MISMATCH id=");
                        remap += TestSupport.count(log, "REMAP id=");
                        missing += TestSupport.count(log, "MISSING id=");
                        if (firstOnline == null) firstOnline = on;
                    }
                    Log.d(TAG, String.format(Locale.US, "  online rep=%d ok=%b fromOnline=%b ms=%d %s",
                            rep, on.ok, on.ok && on.result.fromOnlineMode, on.ms, on.error));
                    Thread.sleep(PAUSE_MS);
                }

                // 3) повний конвеєр, офлайн-шлях (онлайн-переклад вимкнено в налаштуваннях)
                Prefs.setOnlineTranslation(target, false);
                TestSupport.Run off = TestSupport.runPipeline(repo, bmp, TIMEOUT_MS);
                if (!off.ok) {
                    Log.d(TAG, "offline pipeline failed on " + file + ": " + off.error);
                    continue;
                }
                offMs.add(off.ms);
                if (gt != null) mOffline.add(gt, tokensOf(off.result.words, true));
                int[] cov = coverage(off.result.words);
                offTr += cov[0];
                offTotal += cov[1];

                // CSV для ручної оцінки перекладів
                if (firstOnline != null) {
                    writeRows(csv, file, off.result.words, firstOnline.result.words);
                }
            }
        }

        Log.d(TAG, "===== SUMMARY images=" + images.size() + " (with ground truth: " + gtImages + ") =====");
        Log.d(TAG, "ML Kit only (offline path): " + mOffline.line()
                + " | translation coverage=" + TestSupport.pct(offTr, offTotal));
        Log.d(TAG, "ML Kit + Gemini (online path): " + mOnline.line()
                + " | translation coverage=" + TestSupport.pct(onTr, onTotal));
        Log.d(TAG, "Online runs fully online: " + onlineOk + "/" + onlineRuns
                + " (others fell back to offline), model switches=" + switches);
        Log.d(TAG, "ML Kit time: " + TestSupport.describe(mlMs));
        Log.d(TAG, "Offline pipeline time: " + TestSupport.describe(offMs));
        Log.d(TAG, "Online pipeline time: " + TestSupport.describe(onMs));
        Log.d(TAG, String.format(Locale.US,
                "Word mapping (from app logs): sent=%d, id_mismatch=%d, recovered_by_text=%d, lost=%d",
                sent, mismatch, remap, missing));
        Log.d(TAG, "CSV: " + csvFile.getAbsolutePath());
        Log.d(TAG, "===== END =====");
    }

    private void writeRows(Writer csv, String image, List<OcrWord> offline, List<OcrWord> online)
            throws Exception {
        Map<String, ArrayDeque<OcrWord>> byText = new HashMap<>();
        for (OcrWord w : online) {
            byText.computeIfAbsent(TestSupport.normalize(w.text), k -> new ArrayDeque<>()).add(w);
        }
        List<String[]> rows = new ArrayList<>();
        for (OcrWord off : offline) {
            ArrayDeque<OcrWord> q = byText.get(TestSupport.normalize(off.text));
            OcrWord on = q == null ? null : q.pollFirst();
            if (on == null || on.kind == OcrWord.KIND_NOISE) continue;
            rows.add(new String[]{
                    image, off.text, on.shownText(),
                    on.kind == OcrWord.KIND_NAME ? "name" : "word",
                    off.translation, on.translation});
        }
        int step = Math.max(1, (int) Math.ceil(rows.size() / (double) MAX_CSV_ROWS_PER_IMAGE));
        for (int i = 0; i < rows.size(); i += step) {
            String[] r = rows.get(i);
            String line = csv(r[0]) + "," + csv(r[1]) + "," + csv(r[2]) + "," + csv(r[3]) + ","
                    + csv(r[4]) + "," + csv(r[5]) + ",,\n";
            csv.write(line);
            Log.d(TAG, "CSV " + line.trim());
        }
    }
}