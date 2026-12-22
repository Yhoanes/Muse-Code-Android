package com.mc.ide.core;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Persists redacted Java crashes and non-fatal background errors that previously
 * vanished with no trace.
 *
 * <p>Appends full redacted stack traces to {@code files/logs/crash.log} before
 * delegating to the previous uncaught-exception handler, surfaces the newest
 * unseen crash summary once on the splash screen, and mirrors logs best-effort
 * to {@code Download/Muse_Code/} (off the main thread for non-fatal/marker
 * events).
 */
public final class CrashReporter {

    private static final String TAG = "CrashReporter";
    public static final String CRASH_LOG_NAME = "crash.log";
    private static final long MAX_LOG_BYTES = 1024 * 1024L;
    private static final String PREFS = "mc_crash_reporter";
    private static final String KEY_SEEN_TS = "seen_crash_ts";
    private static final String HEADER_PREFIX = "=== CRASH ts=";
    /** User-visible log folder: {@code Download/Muse_Code}. */
    public static final String EXTERNAL_DIR_NAME = "Muse_Code";
    private static final long MAX_EXTERNAL_APPEND_BYTES = 512 * 1024L;
    private static final int MAX_EXTERNAL_CRASH_FILES = 20;
    private static final Charset UTF8 = StandardCharsets.UTF_8;

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static final ExecutorService IO_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "McCrashLogIO");
        t.setDaemon(true);
        return t;
    });
    private static volatile Thread.UncaughtExceptionHandler previousHandler;
    private static volatile Context appContextRef;

    private CrashReporter() {
    }

    /** Installs the default uncaught-exception handler. Idempotent; call first in entry points. */
    public static void install(Context context) {
        if (context == null || !INSTALLED.compareAndSet(false, true)) {
            return;
        }
        final Context ctx = context.getApplicationContext();
        appContextRef = ctx;
        previousHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable throwable) {
                try {
                    // Synchronous for fatal crashes since the process is terminating.
                    appendRecord(appContextRef, "CRASH", thread.getName(), throwable, false);
                } catch (Throwable ignored) {
                    // Never let reporting mask the original crash.
                }
                Thread.UncaughtExceptionHandler prev = previousHandler;
                if (prev != null) {
                    prev.uncaughtException(thread, throwable);
                } else {
                    Log.e(TAG, "Uncaught exception on thread " + thread.getName(), throwable);
                    android.os.Process.killProcess(android.os.Process.myPid());
                    System.exit(10);
                }
            }
        });
        Log.i(TAG, "crash reporter installed (log: logs/" + CRASH_LOG_NAME + ")");
        final String startLine = "START ts=" + System.currentTimeMillis()
                + " date=" + nowStamp()
                + " pid=" + android.os.Process.myPid()
                + " version=" + safeVersion(ctx);
        IO_EXEC.execute(() -> {
            appendInternalLine(ctx, "=== " + startLine + " ===");
            externalAppend(ctx, "app.log.txt", startLine + "\n");
        });
    }

    /** Records that the UI became ready in this process (paired with the START marker). */
    public static void markReady(Context context) {
        if (context == null) {
            return;
        }
        final Context ctx = context.getApplicationContext();
        final String line = "READY ts=" + System.currentTimeMillis()
                + " date=" + nowStamp()
                + " pid=" + android.os.Process.myPid();
        IO_EXEC.execute(() -> {
            appendInternalLine(ctx, "=== " + line + " ===");
            externalAppend(ctx, "app.log.txt", line + "\n");
        });
    }

    private static String nowStamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
    }

    private static synchronized void appendInternalLine(Context context, String line) {
        if (context == null) {
            return;
        }
        try {
            File dir = new File(context.getFilesDir(), "logs");
            if (!dir.isDirectory()) {
                dir.mkdirs();
            }
            File logFile = new File(dir, CRASH_LOG_NAME);
            rotateIfLarge(logFile);
            try (Writer out = new OutputStreamWriter(new FileOutputStream(logFile, true), UTF8)) {
                out.write(line);
                out.write('\n');
                out.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    /** Records a throwable caught on a background thread without blocking the caller. */
    public static void reportNonFatal(Context context, String where, Throwable throwable) {
        if (context == null || throwable == null) {
            return;
        }
        final Context ctx = context.getApplicationContext();
        try {
            appendRecord(ctx, "NON-FATAL", where, throwable, true);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Returns a short summary of the newest crash if it has not been shown yet,
     * marking it seen. Returns null when there is nothing new to surface.
     */
    public static synchronized String pendingSummary(Context context) {
        if (context == null) {
            return null;
        }
        Context ctx = context.getApplicationContext();
        String tail = readCrashLogTail(ctx.getFilesDir(), 64 * 1024);
        if (tail == null || tail.isEmpty()) {
            return null;
        }
        int headerAt = tail.lastIndexOf(HEADER_PREFIX);
        if (headerAt < 0) {
            return null;
        }
        String record = tail.substring(headerAt);
        long ts = parseHeaderTs(record);
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long seen = prefs.getLong(KEY_SEEN_TS, 0L);
        if (ts <= seen) {
            return null;
        }
        prefs.edit().putLong(KEY_SEEN_TS, ts).apply();
        String[] lines = record.split("\n");
        StringBuilder sb = new StringBuilder();
        int take = Math.min(lines.length, 7);
        for (int i = 0; i < take; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    /** Reads the last {@code maxBytes} of logs/crash.log (UTF-8), or "" when absent. */
    public static String readCrashLogTail(File filesDir, int maxBytes) {
        if (filesDir == null) {
            return "";
        }
        File logFile = new File(new File(filesDir, "logs"), CRASH_LOG_NAME);
        if (!logFile.isFile() || logFile.length() == 0) {
            return "";
        }
        try (RandomAccessFile raf = new RandomAccessFile(logFile, "r")) {
            long len = raf.length();
            long start = Math.max(0L, len - maxBytes);
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            String chunk = new String(buf, UTF8);
            int nl = start > 0 ? chunk.indexOf('\n') : -1;
            return nl >= 0 ? chunk.substring(nl + 1) : chunk;
        } catch (Exception e) {
            return "";
        }
    }

    public static File crashLogFile(File filesDir) {
        return new File(new File(filesDir, "logs"), CRASH_LOG_NAME);
    }

    private static void externalAppend(Context context, String fileName, String text) {
        if (context == null || text == null || text.isEmpty()) {
            return;
        }
        try {
            if (externalWriteDirect(fileName, text, true, false)) {
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            externalWriteMediaStore(context, fileName, text, true);
        } catch (Throwable ignored) {
        }
    }

    private static void externalWriteNew(Context context, String fileName, String text) {
        if (context == null || text == null) {
            return;
        }
        try {
            if (externalWriteDirect(fileName, text, false, true)) {
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            externalWriteMediaStore(context, fileName, text, false);
        } catch (Throwable ignored) {
        }
    }

    private static boolean externalWriteDirect(String fileName, String text,
                                               boolean append, boolean pruneCrashFiles) {
        File dir = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), EXTERNAL_DIR_NAME);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return false;
        }
        File target = new File(dir, fileName);
        if (append) {
            rotateExternalIfLarge(target);
        }
        try (OutputStream out = new FileOutputStream(target, append)) {
            out.write(text.getBytes(UTF8));
            out.flush();
        } catch (Exception e) {
            return false;
        }
        if (pruneCrashFiles) {
            pruneOldCrashFiles(dir);
        }
        return true;
    }

    private static void pruneOldCrashFiles(File dir) {
        try {
            File[] files = dir.listFiles((d, name) -> name.startsWith("crash-") && name.endsWith(".txt"));
            if (files == null || files.length <= MAX_EXTERNAL_CRASH_FILES) {
                return;
            }
            Arrays.sort(files, Comparator.comparing(File::getName));
            int removeCount = files.length - MAX_EXTERNAL_CRASH_FILES;
            for (int i = 0; i < removeCount; i++) {
                files[i].delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void rotateExternalIfLarge(File target) {
        try {
            if (target.isFile() && target.length() > MAX_EXTERNAL_APPEND_BYTES) {
                File rotated = new File(target.getParentFile(), target.getName() + ".1");
                rotated.delete();
                target.renameTo(rotated);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void externalWriteMediaStore(Context context, String fileName, String text,
                                                boolean append) throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return;
        }
        Uri uri = append ? findMediaStoreUri(context, fileName) : null;
        boolean inserted = false;
        if (uri == null) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
            values.put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/" + EXTERNAL_DIR_NAME + "/");
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            uri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                return;
            }
            inserted = true;
        }
        try (OutputStream out = context.getContentResolver().openOutputStream(uri, append ? "wa" : "w")) {
            if (out == null) {
                return;
            }
            out.write(text.getBytes(UTF8));
            out.flush();
        }
        if (inserted) {
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            context.getContentResolver().update(uri, done, null, null);
        }
    }

    private static Uri findMediaStoreUri(Context context, String fileName) {
        try (android.database.Cursor cursor = context.getContentResolver().query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Downloads._ID},
                MediaStore.Downloads.DISPLAY_NAME + "=? AND " + MediaStore.Downloads.RELATIVE_PATH + "=?",
                new String[]{fileName, Environment.DIRECTORY_DOWNLOADS + "/" + EXTERNAL_DIR_NAME + "/"},
                null)) {
            if (cursor != null && cursor.moveToFirst()) {
                long id = cursor.getLong(0);
                return Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        String.valueOf(id));
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Last ~16 KiB of files/logs/core.log (redacted) as text for crash .txt context. */
    private static String coreLogTail(File filesDir) {
        if (filesDir == null) {
            return "";
        }
        File logFile = new File(new File(filesDir, "logs"), "core.log");
        if (!logFile.isFile() || logFile.length() == 0) {
            return "";
        }
        try (RandomAccessFile raf = new RandomAccessFile(logFile, "r")) {
            long len = raf.length();
            long start = Math.max(0L, len - 16 * 1024L);
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            String chunk = new String(buf, UTF8);
            int nl = start > 0 ? chunk.indexOf('\n') : -1;
            return CoreLogRedactor.redact(nl >= 0 ? chunk.substring(nl + 1) : chunk);
        } catch (Exception e) {
            return "";
        }
    }

    private static long parseHeaderTs(String record) {
        try {
            String rest = record.substring(HEADER_PREFIX.length());
            int end = rest.indexOf(' ');
            return end > 0 ? Long.parseLong(rest.substring(0, end)) : 0L;
        } catch (Exception e) {
            return 0L;
        }
    }

    private static String formatRecord(Context context, String kind, String where, Throwable throwable) {
        StringWriter trace = new StringWriter();
        throwable.printStackTrace(new PrintWriter(trace));
        String when = nowStamp();
        StringBuilder sb = new StringBuilder();
        sb.append(HEADER_PREFIX.replace("CRASH", kind));
        sb.append(System.currentTimeMillis());
        sb.append(" date=").append(when);
        sb.append(" where=").append(where != null ? where : "?");
        sb.append(" version=").append(safeVersion(context));
        sb.append(" device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(") API ").append(Build.VERSION.SDK_INT);
        sb.append('\n');
        sb.append(throwable.getClass().getName());
        if (throwable.getMessage() != null && !throwable.getMessage().isEmpty()) {
            sb.append(": ").append(CoreLogRedactor.redact(throwable.getMessage()));
        }
        sb.append('\n');
        sb.append(CoreLogRedactor.redact(trace.toString()));
        sb.append('\n');
        return sb.toString();
    }

    private static void appendRecord(Context context, String kind, String where,
                                     Throwable throwable, boolean asyncExternal) throws Exception {
        if (context == null || throwable == null) {
            return;
        }
        final String recordText = formatRecord(context, kind, where, throwable);
        final File filesDir = context.getFilesDir();

        // Always persist internally first.
        if (asyncExternal) {
            IO_EXEC.execute(() -> {
                appendInternalLine(context, recordText.endsWith("\n")
                        ? recordText.substring(0, recordText.length() - 1) : recordText);
                externalAppend(context, "errors.txt", recordText);
            });
        } else {
            appendInternalLine(context, recordText.endsWith("\n")
                    ? recordText.substring(0, recordText.length() - 1) : recordText);
            String fileName = "crash-" + new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US)
                    .format(new Date()) + ".txt";
            String tail = coreLogTail(filesDir);
            externalWriteNew(context, fileName, recordText
                    + (tail.isEmpty() ? "" : "\n--- core.log tail (files/logs/core.log) ---\n" + tail));
        }
        Log.e(TAG, kind + " recorded to logs/" + CRASH_LOG_NAME + " (" + where + "): "
                + throwable.getClass().getSimpleName());
    }

    private static void rotateIfLarge(File logFile) {
        try {
            if (logFile.isFile() && logFile.length() > MAX_LOG_BYTES) {
                File rotated = new File(logFile.getParentFile(), CRASH_LOG_NAME + ".1");
                rotated.delete();
                logFile.renameTo(rotated);
            }
        } catch (Throwable ignored) {
        }
    }

    private static String safeVersion(Context context) {
        try {
            android.content.pm.PackageInfo pi =
                    context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? pi.getLongVersionCode() : pi.versionCode;
            return pi.versionName + " (" + code + ")";
        } catch (Exception e) {
            return "unknown";
        }
    }
}
