// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Shared language preference store synchronized between Flutter (Mobile UI),
 * Qt (Desktop OBS UI), libobs modules, and Android native dialogs/toasts.
 *
 * Canonical persistence:
 * 1. {@code <filesDir>/obs-studio/user.ini} -> {@code [General] Language=<es-ES|pt-BR|en-US>}
 * 2. {@code SharedPreferences("obs_android_prefs")} -> {@code app_language}
 *
 * Supported languages:
 * - {@code es-ES} (Español — default)
 * - {@code pt-BR} (Português brasileiro)
 * - {@code en-US} (English)
 */
public final class ObsLanguage {
    private static final String TAG = "ObsLanguage";
    private static final String PREFS_NAME = "obs_android_prefs";
    private static final String KEY_APP_LANGUAGE = "app_language";

    public static final String LANG_ES = "es-ES";
    public static final String LANG_PT_BR = "pt-BR";
    public static final String LANG_EN = "en-US";

    private static final Object LOCK = new Object();
    private static volatile String sCached = LANG_ES;

    public static String normalize(String raw) {
        if (raw == null) return LANG_ES;
        String clean = raw.trim().replace('_', '-').toLowerCase(Locale.ROOT);
        if (clean.startsWith("pt")) return LANG_PT_BR;
        if (clean.startsWith("en")) return LANG_EN;
        if (clean.startsWith("es")) return LANG_ES;
        return LANG_ES;
    }

    public static boolean isSupported(String raw) {
        if (raw == null) return false;
        String clean = raw.trim().replace('_', '-').toLowerCase(Locale.ROOT);
        return clean.startsWith("es") || clean.startsWith("pt") || clean.startsWith("en");
    }

    private static File userIniFile(Context ctx) {
        return new File(new File(ctx.getFilesDir(), "obs-studio"), "user.ini");
    }

    static String readUserIniLanguage(Context ctx) {
        if (ctx == null) return null;
        File ini = userIniFile(ctx);
        if (!ini.isFile()) return null;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(ini), StandardCharsets.UTF_8))) {
            boolean inGeneral = false;
            String line;
            boolean firstLine = true;
            while ((line = br.readLine()) != null) {
                if (firstLine && !line.isEmpty() && line.charAt(0) == '\uFEFF') {
                    line = line.substring(1);
                }
                firstLine = false;
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) {
                    continue;
                }
                if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                    String section = trimmed.substring(1, trimmed.length() - 1).trim();
                    inGeneral = "General".equalsIgnoreCase(section);
                    continue;
                }
                if (inGeneral) {
                    int eq = trimmed.indexOf('=');
                    if (eq > 0) {
                        String key = trimmed.substring(0, eq).trim();
                        if ("Language".equalsIgnoreCase(key)) {
                            String val = trimmed.substring(eq + 1).trim();
                            if (isSupported(val)) {
                                return normalize(val);
                            }
                            return null;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed reading Language from user.ini: " + t.getMessage());
        }
        return null;
    }

    static boolean writeUserIniLanguage(Context ctx, String lang) {
        if (ctx == null) return false;
        String norm = normalize(lang);
        File ini = userIniFile(ctx);
        File dir = ini.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            return false;
        }
        List<String> lines = new ArrayList<>();
        boolean hadBom = false;
        if (ini.isFile()) {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(ini), StandardCharsets.UTF_8))) {
                String line;
                boolean first = true;
                while ((line = br.readLine()) != null) {
                    if (first && !line.isEmpty() && line.charAt(0) == '\uFEFF') {
                        hadBom = true;
                        line = line.substring(1);
                    }
                    first = false;
                    lines.add(line);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed reading existing user.ini for update: " + t.getMessage());
                lines.clear();
            }
        }

        boolean inGeneral = false;
        boolean foundGeneral = false;
        boolean replacedKey = false;
        int generalInsertIdx = -1;

        for (int i = 0; i < lines.size(); i++) {
            String trimmed = lines.get(i).trim();
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                if (inGeneral && !replacedKey) {
                    generalInsertIdx = i;
                }
                String section = trimmed.substring(1, trimmed.length() - 1).trim();
                inGeneral = "General".equalsIgnoreCase(section);
                if (inGeneral) {
                    foundGeneral = true;
                }
                continue;
            }
            if (inGeneral && !trimmed.isEmpty() && !trimmed.startsWith("#") && !trimmed.startsWith(";")) {
                int eq = trimmed.indexOf('=');
                if (eq > 0 && "Language".equalsIgnoreCase(trimmed.substring(0, eq).trim())) {
                    lines.set(i, "Language=" + norm);
                    replacedKey = true;
                    break;
                }
            }
        }

        if (!replacedKey) {
            if (foundGeneral) {
                int idx = generalInsertIdx >= 0 ? generalInsertIdx : lines.size();
                lines.add(idx, "Language=" + norm);
            } else {
                if (!lines.isEmpty() && !lines.get(lines.size() - 1).trim().isEmpty()) {
                    lines.add("");
                }
                lines.add("[General]");
                lines.add("Language=" + norm);
            }
        }

        File tmp = new File(dir, "user.ini.lang.tmp");
        try (OutputStreamWriter out = new OutputStreamWriter(
                new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            if (hadBom) out.write('\uFEFF');
            for (String l : lines) {
                out.write(l);
                out.write('\n');
            }
            out.flush();
        } catch (Throwable t) {
            Log.w(TAG, "Failed writing user.ini.lang.tmp: " + t.getMessage());
            tmp.delete();
            return false;
        }
        if (tmp.renameTo(ini)) {
            return true;
        }
        // Fallback overwrite if rename fails on some filesystems
        try (FileInputStream in = new FileInputStream(tmp);
             FileOutputStream out = new FileOutputStream(ini)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Failed replacing user.ini: " + t.getMessage());
            return false;
        } finally {
            tmp.delete();
        }
    }

    /**
     * Resolves the active language from canonical OBS {@code user.ini} first,
     * falling back to {@code SharedPreferences}, and defaulting to {@code es-ES}.
     */
    public static String get(Context ctx) {
        if (ctx == null) return sCached;
        synchronized (LOCK) {
            SharedPreferences prefs = ctx.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String iniLang = readUserIniLanguage(ctx);
            String prefLang = prefs.getString(KEY_APP_LANGUAGE, null);

            if (iniLang != null) {
                if (!iniLang.equals(prefLang)) {
                    prefs.edit().putString(KEY_APP_LANGUAGE, iniLang).apply();
                }
                sCached = iniLang;
                return iniLang;
            }

            if (prefLang != null && isSupported(prefLang)) {
                String norm = normalize(prefLang);
                writeUserIniLanguage(ctx, norm);
                sCached = norm;
                return norm;
            }

            sCached = LANG_ES;
            return LANG_ES;
        }
    }

    /**
     * Persists the selected language synchronously to {@code SharedPreferences}
     * (using {@code commit()} so process handoffs never drop the update) and
     * optionally updates {@code obs-studio/user.ini}.
     */
    public static String set(Context ctx, String rawLang, boolean writeIni) {
        String norm = normalize(rawLang);
        synchronized (LOCK) {
            sCached = norm;
            if (ctx != null) {
                SharedPreferences prefs = ctx.getApplicationContext()
                        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                prefs.edit().putString(KEY_APP_LANGUAGE, norm).commit();
                if (writeIni) {
                    writeUserIniLanguage(ctx, norm);
                }
            }
            return norm;
        }
    }

    public static String currentCached() {
        return sCached;
    }

    /** Returns the string matching the active language ({@code es-ES}, {@code pt-BR}, or {@code en-US}). */
    public static String t(Context ctx, String es, String ptBr, String en) {
        String lang = ctx != null ? get(ctx) : sCached;
        if (LANG_PT_BR.equals(lang)) return ptBr;
        if (LANG_EN.equals(lang)) return en;
        return es;
    }

    public static String t(String es, String ptBr, String en) {
        String lang = sCached;
        if (LANG_PT_BR.equals(lang)) return ptBr;
        if (LANG_EN.equals(lang)) return en;
        return es;
    }

    private ObsLanguage() {}
}
