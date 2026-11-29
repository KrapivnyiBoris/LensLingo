package com.example.lenslingo.ocr;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.example.lenslingo.R;
import com.example.lenslingo.data.model.OcrWord;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.common.model.RemoteModelManager;
import com.google.mlkit.nl.languageid.LanguageIdentification;
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions;
import com.google.mlkit.nl.languageid.LanguageIdentifier;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.TranslateRemoteModel;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class LocalTranslationDataSource {

    public static final Set<String> SUPPORTED =
            new HashSet<>(Arrays.asList("en", "es", "de", "fr", "it"));

    private static final float LANG_MIN_WORD_CONFIDENCE = 0.6f;

    public static class Outcome {
        public String language = "auto";
        public String notice;
        public Map<Integer, String> lines = new HashMap<>();
    }

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LanguageIdentifier identifier = LanguageIdentification.getClient(
            new LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.3f).build());

    public LocalTranslationDataSource(Context context) {
        this.appContext = context.getApplicationContext();
    }

    private void toast(String message) {
        main.post(() -> Toast.makeText(appContext, message, Toast.LENGTH_LONG).show());
    }

    // Лише впевнені слова з латинськими літерами; якщо таких нема, усі слова
    private String textForLanguageDetection(List<OcrWord> words) {
        StringBuilder sb = new StringBuilder();
        for (OcrWord w : words) {
            if (w.confidence >= LANG_MIN_WORD_CONFIDENCE && w.text.length() >= 3
                    && w.text.matches("[\\p{IsLatin}'’\\-.,!?()]+")) {
                sb.append(w.text).append(' ');
            }
        }
        if (sb.length() == 0) {
            for (OcrWord w : words) sb.append(w.text).append(' ');
        }
        return sb.toString();
    }

    // Блокуючий метод: викликати лише з фонового потоку
    public Outcome translateWords(List<OcrWord> words, List<OcrWord> contextWords) {
        Outcome out = new Outcome();

        String lang;
        try {
            lang = Tasks.await(identifier.identifyLanguage(textForLanguageDetection(words)));
        } catch (Exception e) {
            OcrLog.d("LangID failed: " + e);
            out.notice = appContext.getString(R.string.notice_lang_unknown);
            return out;
        }

        if ("und".equals(lang)) {
            OcrLog.d("LangID: undetermined");
            out.notice = appContext.getString(R.string.notice_lang_unknown);
            return out;
        }
        out.language = lang;
        OcrLog.d("LangID: " + lang);

        String source = TranslateLanguage.fromLanguageTag(lang);
        if (!SUPPORTED.contains(lang) || source == null) {
            out.notice = appContext.getString(R.string.notice_lang_unsupported, lang);
            return out;
        }

        boolean downloaded = false;
        try {
            RemoteModelManager mm = RemoteModelManager.getInstance();
            boolean src = Tasks.await(mm.isModelDownloaded(
                    new TranslateRemoteModel.Builder(source).build()));
            boolean tgt = Tasks.await(mm.isModelDownloaded(
                    new TranslateRemoteModel.Builder(TranslateLanguage.UKRAINIAN).build()));
            downloaded = src && tgt;
        } catch (Exception ignored) {
        }

        if (!downloaded && !isOnline()) {
            OcrLog.d("Translate model missing and no network");
            out.notice = appContext.getString(R.string.notice_download);
            return out;
        }
        if (!downloaded) {
            toast(appContext.getString(R.string.toast_downloading, lang));
        }

        Translator translator = Translation.getClient(new TranslatorOptions.Builder()
                .setSourceLanguage(source)
                .setTargetLanguage(TranslateLanguage.UKRAINIAN)
                .build());

        Task<Void> download = translator.downloadModelIfNeeded(new DownloadConditions.Builder().build());
        try {
            long t0 = System.currentTimeMillis();
            Tasks.await(download, 90, TimeUnit.SECONDS);
            OcrLog.d("Translate model ready in " + (System.currentTimeMillis() - t0) + " ms");
        } catch (TimeoutException e) {
            // Завантаження триває у фоні: не закриваємо translator, щоб воно не перервалось
            download.addOnCompleteListener(t -> translator.close());
            out.notice = appContext.getString(R.string.notice_download_in_progress);
            return out;
        } catch (Exception e) {
            OcrLog.d("Translate model unavailable: " + e);
            out.notice = appContext.getString(R.string.notice_download);
            translator.close();
            return out;
        }

        Map<String, String> cache = new HashMap<>();
        for (OcrWord w : words) {
            String clean = w.text.replaceAll("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$", "");
            String key = clean.toLowerCase(Locale.ROOT);
            if (!clean.isEmpty() && !clean.equals(w.text)) w.displayText = clean;

            if (isArticle(lang, key)) {
                w.translation = "(артикль)";
                w.highlight = true;
                continue;
            }

            String translated = cache.get(key);
            if (translated == null) {
                try {
                    translated = tidy(Tasks.await(translator.translate(normalizeCaps(clean))), clean);
                } catch (Exception e) {
                    translated = "";
                }
                cache.put(key, translated);
            }

            boolean useful = !translated.isEmpty() && !translated.equalsIgnoreCase(clean);
            w.translation = useful ? translated : null;
            w.highlight = useful;
        }

        List<OcrWord> sources = contextWords != null && !contextWords.isEmpty() ? contextWords : words;
        Map<Integer, StringBuilder> lineTexts = new LinkedHashMap<>();
        for (OcrWord w : sources) {
            String clean = w.text.replaceAll("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$", "");
            if (clean.isEmpty()) continue;
            lineTexts.computeIfAbsent(w.lineIndex, k -> new StringBuilder())
                    .append(clean).append(' ');
        }
        for (Map.Entry<Integer, StringBuilder> e : lineTexts.entrySet()) {
            String text = e.getValue().toString().trim();
            if (text.split("\\s+").length < 2) continue;
            try {
                String translated = tidy(Tasks.await(translator.translate(normalizeLine(text))), text);
                if (!translated.isEmpty() && !translated.equalsIgnoreCase(text)) {
                    out.lines.put(e.getKey(), translated);
                }
            } catch (Exception ignored) {
            }
        }

        for (Map.Entry<Integer, String> e : out.lines.entrySet()) {
            int line = e.getKey();

            int tokens = 0;
            for (OcrWord w : sources) if (w.lineIndex == line) tokens++;
            if (tokens != 2) continue;

            OcrWord article = null;
            OcrWord noun = null;
            for (OcrWord w : words) {
                if (w.lineIndex != line) continue;
                if ("(артикль)".equals(w.translation)) article = w;
                else noun = w;
            }
            if (article == null || noun == null) continue;

            String lineTranslation = e.getValue();
            if (lineTranslation.equalsIgnoreCase(noun.text)) continue;

            noun.translation = lineTranslation;
            noun.highlight = true;
        }

        translator.close();
        return out;
    }

    private static boolean isAllCaps(String s) {
        return s.equals(s.toUpperCase(Locale.ROOT)) && !s.equals(s.toLowerCase(Locale.ROOT));
    }

    private static String normalizeCaps(String word) {
        return word.length() >= 4 && isAllCaps(word) ? word.toLowerCase(Locale.ROOT) : word;
    }

    private static String normalizeLine(String line) {
        if (!isAllCaps(line)) return line;
        String lower = line.toLowerCase(Locale.ROOT);
        return Character.toUpperCase(lower.charAt(0)) + lower.substring(1);
    }

    private String tidy(String raw, String source) {
        String t = raw.trim().replaceAll("[\\p{P}&&[^()]]+$", "").trim();
        if (t.isEmpty()) return "";
        if (t.matches("[\\p{N}\\p{P}\\s]*") && !source.matches(".*\\p{N}.*")) return "";
        if (!source.isEmpty() && (Character.isLowerCase(source.charAt(0)) || isAllCaps(source))) {
            t = Character.toLowerCase(t.charAt(0)) + t.substring(1);
        }
        return t;
    }

    private static boolean isArticle(String lang, String w) {
        switch (lang) {
            case "en": return Arrays.asList("the", "a", "an").contains(w);
            case "es": return Arrays.asList("el", "la", "los", "las", "un", "una", "unos", "unas", "lo").contains(w);
            case "de": return Arrays.asList("der", "die", "das", "den", "dem", "des",
                    "ein", "eine", "einen", "einem", "einer").contains(w);
            case "fr": return Arrays.asList("le", "la", "les", "un", "une", "des", "du").contains(w);
            case "it": return Arrays.asList("il", "lo", "la", "i", "gli", "le", "un", "una", "uno").contains(w);
            default: return false;
        }
    }

    // Неблокуючий: фонове завантаження моделі після успішного онлайн-запиту
    public void prefetch(String lang) {
        String source = TranslateLanguage.fromLanguageTag(lang == null ? "" : lang);
        if (source == null || !SUPPORTED.contains(lang)) return;

        Translator translator = Translation.getClient(new TranslatorOptions.Builder()
                .setSourceLanguage(source)
                .setTargetLanguage(TranslateLanguage.UKRAINIAN)
                .build());
        translator.downloadModelIfNeeded(new DownloadConditions.Builder().build())
                .addOnCompleteListener(task -> {
                    OcrLog.d("Prefetch " + lang + ": " + (task.isSuccessful() ? "ok" : "failed"));
                    translator.close();
                });
    }

    private boolean isOnline() {
        ConnectivityManager cm = (ConnectivityManager)
                appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network network = cm.getActiveNetwork();
        if (network == null) return false;
        NetworkCapabilities capabilities = cm.getNetworkCapabilities(network);
        return capabilities != null
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }
}