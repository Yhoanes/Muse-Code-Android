package com.mc.ide.core;

import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.Charset;

/**
 * Appends core stdout to files/logs/core.log with rotation (~2 MiB) and session headers.
 */
public final class CoreLogWriter {

    private static final String TAG = "CoreLogWriter";
    private static final long MAX_CORE_LOG_BYTES = 2L * 1024 * 1024;

    private CoreLogWriter() {
    }

    public static Writer open(File filesDir) {
        try {
            File dir = new File(filesDir, "logs");
            if (!dir.isDirectory()) {
                dir.mkdirs();
            }
            File logFile = new File(dir, "core.log");
            rotateIfLarge(logFile);
            Writer writer = new OutputStreamWriter(new FileOutputStream(logFile, true),
                    Charset.forName("UTF-8"));
            writeLine(writer, "=== core session start "
                    + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                            .format(new java.util.Date()) + " pid="
                    + android.os.Process.myPid() + " ===");
            return writer;
        } catch (Exception e) {
            Log.w(TAG, "cannot open core log", e);
            return null;
        }
    }

    private static void rotateIfLarge(File logFile) {
        try {
            if (logFile.isFile() && logFile.length() > MAX_CORE_LOG_BYTES) {
                File rotated = new File(logFile.getParentFile(), "core.log.1");
                rotated.delete();
                logFile.renameTo(rotated);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void writeLine(Writer log, String line) {
        if (log == null || line == null) {
            return;
        }
        try {
            log.write(CoreLogRedactor.redact(line));
            log.write('\n');
            log.flush();
        } catch (Exception ignored) {
        }
    }

    public static void closeQuietly(Writer writer) {
        if (writer != null) {
            try {
                writer.close();
            } catch (Exception ignored) {
            }
        }
    }
}
