package com.example.lenslingo.ocr;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.SystemClock;

import com.example.lenslingo.data.Prefs;
import com.example.lenslingo.data.local.AppDatabase;
import com.example.lenslingo.data.local.GlossaryEntry;
import com.example.lenslingo.data.model.OcrResult;
import com.example.lenslingo.data.model.OcrWord;
import com.google.mlkit.vision.common.InputImage;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import com.example.lenslingo.R;
import com.example.lenslingo.BuildConfig;

public class OCRRepository {
    private static final int BUDGET_MS = BuildConfig.GEMINI_BUDGET_MS;
    private static final int ATTEMPT_MS = BuildConfig.GEMINI_ATTEMPT_MS;
    private static final long MIN_ATTEMPT_MS = 2500;
    private static final boolean ENHANCE_EXPERIMENT = false;
    private static final boolean USE_ENHANCED_BOXES = false;

    private final Context appContext;
    private final LocalMLDataSource localDataSource;
    private final RemoteDataSource remoteDataSource;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final LocalTranslationDataSource translationSource;
    private String[] models = BuildConfig.GEMINI_MODELS.split("\\s*,\\s*");

    @androidx.annotation.VisibleForTesting
    public void setModelsForTest(String... models) {
        this.models = models;
    }

    public OCRRepository(Context context) {
        appContext = context.getApplicationContext();
        localDataSource = new LocalMLDataSource();
        remoteDataSource = new RemoteDataSource();
        translationSource = new LocalTranslationDataSource(appContext);
    }

    public interface OcrCallback {
        void onSuccess(OcrResult result, boolean wasOffline);
        void onFailure(Exception e);
    }

    public void processImage(Bitmap bitmap, OcrCallback callback) {
        OcrLog.startRun(bitmap.getWidth(), bitmap.getHeight());
        final long start = SystemClock.elapsedRealtime();

        localDataSource.recognizeText(InputImage.fromBitmap(bitmap, 0),
                new LocalMLDataSource.OcrCallback() {
                    @Override
                    public void onSuccess(OcrResult original) {
                        OcrLog.d("ML Kit finished in " + (SystemClock.elapsedRealtime() - start) + " ms");
                        OcrLog.dumpWords("ML_KIT", original.words);

                        if (!ENHANCE_EXPERIMENT || original.words.isEmpty()) {
                            proceed(bitmap, original, callback);
                            return;
                        }

                        Bitmap enhanced = ImageEnhancer.enhance(bitmap);
                        localDataSource.recognizeText(InputImage.fromBitmap(enhanced, 0),
                                new LocalMLDataSource.OcrCallback() {
                                    @Override
                                    public void onSuccess(OcrResult enh) {
                                        OcrLog.dumpWords("ML_KIT_ENHANCED", enh.words);
                                        compareBoxes(original.words, enh.words);
                                        boolean useEnh = USE_ENHANCED_BOXES && !enh.words.isEmpty();
                                        OcrLog.d("BOXES SOURCE: " + (useEnh ? "enhanced" : "original"));
                                        proceed(bitmap, useEnh ? enh : original, callback);
                                    }

                                    @Override
                                    public void onFailure(Exception e) {
                                        OcrLog.d("Enhanced pass failed: " + e);
                                        proceed(bitmap, original, callback);
                                    }
                                });
                    }

                    @Override
                    public void onFailure(Exception e) {
                        OcrLog.d("ML Kit failed: " + e);
                        callback.onFailure(e);
                    }
                });
    }

    private void proceed(Bitmap bitmap, OcrResult local, OcrCallback callback) {
        if (local.words.isEmpty()) {
            OcrLog.d("RESULT: no text found");
            callback.onFailure(new IllegalStateException("No text found"));
        } else if (isNetworkAvailable() && Prefs.onlineTranslation(appContext)) {
            translateOnline(bitmap, local, callback);
        } else {
            OcrLog.d("MODE offline: " + (Prefs.onlineTranslation(appContext)
                    ? "no network" : "online translation disabled by user"));
            finishOffline(local, callback);
        }
    }

    private void compareBoxes(List<OcrWord> orig, List<OcrWord> enh) {
        float sumL = 0, sumR = 0;
        int matched = 0;

        for (OcrWord o : orig) {
            float[] ob = o.box();
            if (ob == null) continue;

            OcrWord best = null;
            float bestDist = Float.MAX_VALUE;
            for (OcrWord e : enh) {
                float[] eb = e.box();
                if (eb == null || !norm(e.text).equals(norm(o.text))) continue;
                float dist = Math.abs((eb[0] + eb[2]) - (ob[0] + ob[2]))
                        + Math.abs((eb[1] + eb[3]) - (ob[1] + ob[3]));
                if (dist < bestDist) {
                    bestDist = dist;
                    best = e;
                }
            }

            if (best == null) {
                OcrLog.d("CMP \"" + o.text + "\" not found in enhanced");
                continue;
            }

            float[] eb = best.box();
            float dL = ob[0] - eb[0];
            float dR = eb[2] - ob[2];
            sumL += dL;
            sumR += dR;
            matched++;
            OcrLog.d(String.format(Locale.US, "CMP \"%s\" dLeft=%+.3f dRight=%+.3f conf %.2f->%.2f",
                    o.text, dL, dR, o.confidence, best.confidence));
        }

        if (matched > 0) {
            OcrLog.d(String.format(Locale.US, "CMP SUMMARY matched=%d/%d avgLeft=%+.4f avgRight=%+.4f",
                    matched, orig.size(), sumL / matched, sumR / matched));
        }
    }

    private void translateOnline(Bitmap bitmap, OcrResult local, OcrCallback callback) {
        executor.execute(() -> {
            String base64 = ImageUtils.toBase64(bitmap);
            requestGemini(base64, local, callback, 0, SystemClock.elapsedRealtime());
        });
    }

    private void requestGemini(String base64, OcrResult local, OcrCallback callback,
                               int modelIndex, long start) {
        final String model = models[modelIndex];
        final boolean last = modelIndex == models.length - 1;
        final long remaining = BUDGET_MS - (SystemClock.elapsedRealtime() - start);
        final long timeout = Math.max(1000, last ? remaining : Math.min(ATTEMPT_MS, remaining));
        final String config = models.length + " models, budget " + BUDGET_MS + "/" + ATTEMPT_MS;

        remoteDataSource.translateWords(model, timeout, base64, local.words,
                new RemoteDataSource.TranslationCallback() {
                    @Override
                    public void onSuccess(String sourceLanguage, List<GeminiTranslationPayload.Item> items,
                                          List<GeminiTranslationPayload.Line> lines) {
                        long total = SystemClock.elapsedRealtime() - start;
                        OcrLog.d("ONLINE_RESULT ok model=" + model + " attempt=" + (modelIndex + 1)
                                + "/" + models.length + " total_ms=" + total + " cfg=[" + config + "]"
                                + " items=" + items.size() + " sent=" + local.words.size());

                        applyTranslations(local.words, items);
                        flagSuspects(local.words);
                        OcrLog.dumpWords("FINAL", local.words);

                        String lang = sourceLanguage != null ? sourceLanguage : "auto";
                        translationSource.prefetch(lang);

                        OcrResult result = new OcrResult(local.words, lang, true);
                        result.lineTranslations = toLineMap(lines, local.words);
                        result.entities = local.entities;
                        callback.onSuccess(result, false);
                    }

                    @Override
                    public void onFailure(Exception e) {
                        long spent = SystemClock.elapsedRealtime() - start;
                        boolean next = !last && BUDGET_MS - spent >= MIN_ATTEMPT_MS && isRetryable(e);
                        if (next) {
                            OcrLog.d("MODEL SWITCH " + model + " -> " + models[modelIndex + 1]
                                    + " after " + spent + " ms, reason: " + shortMessage(e));
                            requestGemini(base64, local, callback, modelIndex + 1, start);
                        } else {
                            OcrLog.d("ONLINE_RESULT fail model=" + model + " attempt=" + (modelIndex + 1)
                                    + "/" + models.length + " total_ms=" + spent + " cfg=[" + config + "]"
                                    + " reason: " + shortMessage(e));
                            finishOffline(local, callback, true);
                        }
                    }
                });
    }

    private boolean isRetryable(Exception e) {
        if (e instanceof UnknownHostException) return false;
        if (e instanceof SocketTimeoutException) return true;

        String m = e.getMessage();
        if (m != null && m.startsWith("Gemini API error ") && m.length() >= 20) {
            try {
                int code = Integer.parseInt(m.substring(17, 20));
                return code == 404 || code == 429 || code >= 500;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        return true;
    }

    private Map<Integer, String> toLineMap(List<GeminiTranslationPayload.Line> lines,
                                           List<OcrWord> words) {
        Map<Integer, String> map = new HashMap<>();
        if (lines == null) return map;
        for (GeminiTranslationPayload.Line l : lines) {
            if (l.t == null || l.t.trim().isEmpty()) continue;
            String original = originalOfLine(words, l.n);
            if (norm(l.t).equals(norm(original))) continue; // повернув оригінал: це не переклад
            map.put(l.n, l.t.trim());
        }
        return map;
    }

    private String originalOfLine(List<OcrWord> words, int line) {
        StringBuilder sb = new StringBuilder();
        for (OcrWord w : words) {
            if (w.lineIndex == line) sb.append(w.shownText()).append(' ');
        }
        return sb.toString();
    }

    private String shortMessage(Exception e) {
        String m = String.valueOf(e);
        int nl = m.indexOf('\n');
        return nl > 0 ? m.substring(0, nl) : m;
    }

    private void finishOffline(OcrResult local, OcrCallback callback) {
        finishOffline(local, callback, false);
    }

    private void finishOffline(OcrResult local, OcrCallback callback, boolean onlineFailed) {
        executor.execute(() -> {
            long start = SystemClock.elapsedRealtime();
            LocalTranslationDataSource.Outcome outcome =
                    translationSource.translateWords(local.words, local.contextWords);

            applyGlossary(local.words, outcome.language);
            OcrLog.d("Offline translation took " + (SystemClock.elapsedRealtime() - start) + " ms");
            OcrLog.dumpWords("OFFLINE_FINAL", local.words);
            for (Map.Entry<Integer, String> e : outcome.lines.entrySet()) {
                OcrLog.d("OFFLINE_LINE " + e.getKey() + ": " + e.getValue());
            }

            boolean any = false;
            for (OcrWord w : local.words) {
                if (w.translation != null) { any = true; break; }
            }
            String notice = outcome.notice;
            if (notice == null && !any) notice = appContext.getString(R.string.notice_no_translation);
            if (notice == null && onlineFailed) notice = appContext.getString(R.string.notice_online_busy);

            OcrResult result = new OcrResult(local.words, outcome.language, false);
            result.lineTranslations = outcome.lines;
            result.entities = local.entities;
            result.notice = notice;
            callback.onSuccess(result, true);
        });
    }

    private void applyTranslations(List<OcrWord> words, List<GeminiTranslationPayload.Item> items) {
        Map<Integer, GeminiTranslationPayload.Item> byId = new HashMap<>();
        Map<String, ArrayDeque<GeminiTranslationPayload.Item>> byText = new HashMap<>();
        for (GeminiTranslationPayload.Item item : items) {
            byId.put(item.id, item);
            byText.computeIfAbsent(norm(item.w), k -> new ArrayDeque<>()).add(item);
        }

        Set<GeminiTranslationPayload.Item> used = new HashSet<>();

        for (int i = 0; i < words.size(); i++) {
            OcrWord word = words.get(i);
            int id = i + 1;
            GeminiTranslationPayload.Item item = byId.get(id);

            boolean idOk = item != null
                    && (item.w == null || item.w.isEmpty()
                    || norm(item.w).equals(norm(word.text)));

            if (!idOk) {
                if (item != null) {
                    OcrLog.d("MISMATCH id=" + id + " expected=\"" + word.text
                            + "\" got=\"" + item.w + "\"");
                }
                item = null;
                ArrayDeque<GeminiTranslationPayload.Item> candidates = byText.get(norm(word.text));
                if (candidates != null) {
                    for (GeminiTranslationPayload.Item c : candidates) {
                        if (!used.contains(c)) {
                            item = c;
                            OcrLog.d("REMAP id=" + id + " \"" + word.text
                                    + "\" taken from item id=" + c.id);
                            break;
                        }
                    }
                }
            }

            if (item == null) {
                OcrLog.d("MISSING id=" + id + " \"" + word.text + "\"");
                word.translation = null;
                word.highlight = false;
                continue;
            }

            used.add(item);
            apply(word, item);
        }
    }

    private void apply(OcrWord word, GeminiTranslationPayload.Item item) {
        String t = item.t == null ? ""
                : item.t.trim().replaceAll("[\\p{P}&&[^()]]+$", "");
        String kind = item.k == null ? "word" : item.k.trim().toLowerCase(Locale.ROOT);
        String c = item.c == null ? "" : item.c.trim();

        word.kind = kind.equals("name") ? OcrWord.KIND_NAME
                : kind.equals("noise") ? OcrWord.KIND_NOISE
                  : OcrWord.KIND_WORD;

        String base = !c.isEmpty() ? c : word.text;
        String clean = base.replaceAll("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$", "");
        if (!clean.isEmpty() && !clean.equals(word.text)) {
            word.displayText = clean;
        }

        word.translation = t.isEmpty() ? null : t;
        word.highlight = word.kind != OcrWord.KIND_NOISE && !t.isEmpty();
    }

    private String norm(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private boolean isNetworkAvailable() {
        ConnectivityManager cm = (ConnectivityManager)
                appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network network = cm.getActiveNetwork();
        if (network == null) return false;

        NetworkCapabilities capabilities = cm.getNetworkCapabilities(network);
        return capabilities != null
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }

    private void flagSuspects(List<OcrWord> words) {
        for (int i = 1; i < words.size(); i++) {
            OcrWord a = words.get(i - 1);
            OcrWord b = words.get(i);
            if (a.lineIndex == b.lineIndex && a.translation != null
                    && a.translation.equalsIgnoreCase(b.translation)
                    && !a.text.equalsIgnoreCase(b.text)) {
                OcrLog.d("SUSPECT same translation \"" + a.translation + "\" for \""
                        + a.text + "\" and \"" + b.text + "\"");
            }
        }
    }

    private void applyGlossary(List<OcrWord> words, String lang) {
        if (lang == null || "auto".equals(lang)) return;

        List<GlossaryEntry> entries = AppDatabase.getInstance(appContext).wordDao().glossary(lang);
        if (entries.isEmpty()) return;

        Map<String, String> glossary = new HashMap<>();
        for (GlossaryEntry e : entries) glossary.put(glossaryKey(e.word), e.translation);

        for (OcrWord w : words) {
            if (w.translation != null && w.translation.startsWith("(")) continue;

            String own = glossary.get(glossaryKey(w.shownText()));
            if (own == null) continue;

            w.fromGlossary = true;
            w.glossaryTranslation = own;
            if (w.translation == null || w.translation.isEmpty()) w.translation = own;
            w.highlight = true;

            OcrLog.d("GLOSSARY \"" + w.shownText() + "\": dict=\"" + own + "\" main=\"" + w.translation + "\"");
        }
    }

    private static String glossaryKey(String text) {
        return text.replaceAll("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$", "").toLowerCase(Locale.ROOT);
    }
}