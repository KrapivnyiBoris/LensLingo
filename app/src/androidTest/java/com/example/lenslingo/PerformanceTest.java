package com.example.lenslingo;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.util.Log;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;
import androidx.room.Room;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.example.lenslingo.data.local.AppDatabase;
import com.example.lenslingo.data.local.ReviewDao;
import com.example.lenslingo.data.local.ReviewLogEntity;
import com.example.lenslingo.data.local.WordDao;
import com.example.lenslingo.data.local.WordEntity;
import com.example.lenslingo.data.model.OcrResult;
import com.example.lenslingo.ocr.LocalMLDataSource;
import com.google.mlkit.vision.common.InputImage;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Перевірка нефункціональних вимог до продуктивності (розділ 2.3.2):
 *   - обробка зображення ML Kit до 1920×1080 — не більше 3 с;
 *   - завантаження словника до 1000 слів — не більше 500 мс.
 * Результати — у Logcat (тег PerfBench).
 */
@RunWith(AndroidJUnit4.class)
public class PerformanceTest {

    private static final String TAG = "PerfBench";
    private static final int RUNS = 10;
    private static final long ML_LIMIT_MS = 3000;
    private static final long DICT_LIMIT_MS = 500;
    private static final int WORDS = 1000;
    private static final int REVIEWS = 5000;

    private static final String[] LINES = {
            "Menú del día", "Sopa de verduras", "Paella valenciana", "Flan casero",
            "Pan con tomate", "Ensalada mixta", "Agua mineral", "Vino de la casa"
    };

    // ------------------------------------------------------------------ ML Kit

    private static long recognize(LocalMLDataSource ml, Bitmap bmp) throws Exception {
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
        assertTrue("ML Kit не відповів вчасно", latch.await(30, TimeUnit.SECONDS));
        long ms = SystemClock.elapsedRealtime() - start;
        assertNotNull("ML Kit повернув помилку", res.get());
        assertTrue("ML Kit не знайшов текст", !res.get().words.isEmpty());
        return ms;
    }

    @Test
    public void mlKitRecognitionTime() throws Exception {
        Bitmap bmp = TestSupport.drawImage(LINES, 1920, 1080);
        LocalMLDataSource ml = new LocalMLDataSource();

        long cold = recognize(ml, bmp);              // перший запуск: ініціалізація моделі
        List<Long> warm = new ArrayList<>();
        for (int i = 0; i < RUNS; i++) warm.add(recognize(ml, bmp));

        Log.d(TAG, "ML Kit 1920x1080, first (cold) run: " + cold + " ms -> "
                + (cold <= ML_LIMIT_MS ? "PASS" : "FAIL") + " (limit " + ML_LIMIT_MS + " ms)");
        Log.d(TAG, "ML Kit 1920x1080, warm: " + TestSupport.describe(warm) + " -> "
                + (TestSupport.max(warm) <= ML_LIMIT_MS ? "PASS" : "FAIL"));

        assertTrue("Перевищено 3 с: max=" + TestSupport.max(warm) + " ms",
                TestSupport.max(warm) <= ML_LIMIT_MS);
    }

    // ------------------------------------------------------------------ словник

    private static long timeLiveData(Instrumentation instr, LiveData<List<WordEntity>> data)
            throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        long[] finish = new long[1];
        Observer<List<WordEntity>> observer = list -> {
            if (list != null) {
                finish[0] = SystemClock.elapsedRealtime();
                latch.countDown();
            }
        };
        long start = SystemClock.elapsedRealtime();
        instr.runOnMainSync(() -> data.observeForever(observer));
        assertTrue("LiveData не віддав дані", latch.await(30, TimeUnit.SECONDS));
        instr.runOnMainSync(() -> data.removeObserver(observer));
        return finish[0] - start;
    }

    @Test
    public void dictionaryLoadTime() throws Exception {
        Instrumentation instr = InstrumentationRegistry.getInstrumentation();
        Context ctx = instr.getTargetContext();
        AppDatabase db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase.class).build();
        try {
            WordDao dao = db.wordDao();
            ReviewDao reviews = db.reviewDao();
            String[] langs = {"es", "en", "de"};
            long now = System.currentTimeMillis();

            for (int i = 0; i < WORDS; i++) {
                WordEntity w = new WordEntity();
                w.word = "word" + i;
                w.translation = "слово" + i;
                w.sourceLanguage = langs[i % langs.length];
                w.photoUri = null;
                w.dateAdded = now - i * 1000L;
                w.easeFactor = 2.5f;
                w.repetitionCount = 0;
                w.intervalDays = 0;
                w.nextReviewDate = now - 1000;
                dao.insert(w);
            }
            for (int i = 0; i < REVIEWS; i++) {
                reviews.insert(new ReviewLogEntity(i % WORDS + 1,
                        now - (i % 30) * 86_400_000L, i % 6));
            }

            long cold = timeLiveData(instr, dao.getAllWords());
            List<Long> all = new ArrayList<>();
            List<Long> search = new ArrayList<>();
            List<Long> due = new ArrayList<>();
            List<Long> stats = new ArrayList<>();
            long offset = TimeZone.getDefault().getOffset(now);

            for (int i = 0; i < RUNS; i++) {
                all.add(timeLiveData(instr, dao.getAllWords()));
                search.add(timeLiveData(instr, dao.searchWords("word5")));

                long t = SystemClock.elapsedRealtime();
                int dueCount = dao.getWordsDueForReview(System.currentTimeMillis()).size();
                due.add(SystemClock.elapsedRealtime() - t);
                assertTrue(dueCount == WORDS);

                t = SystemClock.elapsedRealtime();
                reviews.distinctDays(offset);
                reviews.countsSince(offset, now - 7 * 86_400_000L);
                dao.languageBreakdown();
                dao.countLearnedSync(1);
                stats.add(SystemClock.elapsedRealtime() - t);
            }

            Log.d(TAG, "Dictionary " + WORDS + " words, first (cold) load: " + cold + " ms");
            Log.d(TAG, "Dictionary load (all words): " + TestSupport.describe(all) + " -> "
                    + (TestSupport.max(all) <= DICT_LIMIT_MS ? "PASS" : "FAIL")
                    + " (limit " + DICT_LIMIT_MS + " ms)");
            Log.d(TAG, "Dictionary search 'word5': " + TestSupport.describe(search));
            Log.d(TAG, "Training start (due words query): " + TestSupport.describe(due));
            Log.d(TAG, "Stats queries (" + REVIEWS + " reviews): " + TestSupport.describe(stats));
            Log.d(TAG, "Note: DB->list time only; RecyclerView rendering is measured with gfxinfo");

            assertTrue("Перевищено 500 мс: max=" + TestSupport.max(all) + " ms",
                    TestSupport.max(all) <= DICT_LIMIT_MS);
        } finally {
            db.close();
        }
    }
}
