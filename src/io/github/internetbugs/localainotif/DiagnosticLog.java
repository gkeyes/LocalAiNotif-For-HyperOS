package io.github.internetbugs.localainotif;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import io.github.libxposed.api.XposedModule;

/**
 * Lightweight per-process diagnostic ring buffer, optional rotating file sink
 * (used only by the module's own processes), privacy redactor, and on-demand
 * cross-process broadcast dump responder.
 *
 * All recording operations are non-throwing and bounded in memory/disk so they
 * can never destabilize {@code system_server}, {@code com.android.systemui},
 * or {@code :inference}.
 */
final class DiagnosticLog {
    static final int MAX_RING_ENTRIES = 600;
    private static final int MAX_LINE_CHARS = 1024;
    private static final int MAX_STACK_LINES = 24;
    private static final int MAX_STACK_CHARS = 2800;
    static final long MAX_LOG_FILE_BYTES = 256L * 1024L;
    private static final long DUMP_COOLDOWN_MS = 1500L;
    private static final long FILE_FLUSH_TIMEOUT_MS = 600L;

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS", Locale.ROOT);

    /**
     * Redacts notification titles logged by InferenceProvider.classify(...):
     * {@code classify 0: class=important vip=true title=...} -> {@code ... title=<redacted>}
     */
    private static final Pattern CLASSIFY_TITLE_PATTERN = Pattern.compile(
            "(classify\\s+\\d+:\\s+class=\\S+\\s+vip=\\S+\\s+title=).*");

    /**
     * Redacts non-null custom tag segments inside Android StatusBarNotification keys
     * ({@code userId|package|id|tag|uid}), preserving the package name for debugging.
     */
    private static final Pattern SBN_KEY_TAG_PATTERN = Pattern.compile(
            "(\\b\\d+\\|[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+\\|-?\\d+\\|)(?!null\\|)([^|\\s]+)(\\|\\d+\\b)");

    static final class Snapshot {
        final String processName;
        final int pid;
        final int entryCount;
        final int droppedCount;
        final String text;

        Snapshot(String processName, int pid, int entryCount, int droppedCount, String text) {
            this.processName = processName;
            this.pid = pid;
            this.entryCount = entryCount;
            this.droppedCount = droppedCount;
            this.text = text;
        }
    }

    private static final Object RING_LOCK = new Object();
    private static final ArrayDeque<String> sRing = new ArrayDeque<>(MAX_RING_ENTRIES);
    private static int sDroppedCount;
    private static volatile String sProcessName = "unknown";

    private static final Object FILE_LOCK = new Object();
    private static File sLogDir;
    private static String sLogFileName;
    private static ExecutorService sFileExecutor;

    private static final Object DUMP_LOCK = new Object();
    private static boolean sDumpReceiverInstalled;
    private static long sLastDumpElapsedMs = -DUMP_COOLDOWN_MS;
    private static ExecutorService sDumpExecutor;

    private DiagnosticLog() {}

    static void initProcess(String processName) {
        if (processName != null && !processName.isEmpty()) {
            sProcessName = processName;
        }
    }

    static String processName() {
        return sProcessName;
    }

    /**
     * Enables asynchronous rotating file logging (2 x 256 KB max) inside app-private storage.
     * Should ONLY be called in the module's own app / {@code :inference} processes.
     */
    static void enableFileSink(Context context, String fileName) {
        if (context == null || fileName == null || fileName.isEmpty()) return;
        try {
            File dir = new File(context.getFilesDir(), "logs");
            enableFileSink(dir, fileName);
        } catch (Throwable ignored) {
        }
    }

    static void enableFileSink(File logDir, String fileName) {
        if (logDir == null || fileName == null || fileName.isEmpty()) return;
        synchronized (FILE_LOCK) {
            if (sLogDir != null && fileName.equals(sLogFileName)) return;
            sLogDir = logDir;
            sLogFileName = fileName;
            if (sFileExecutor == null) {
                sFileExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "LocalAiNotif-log-writer");
                    t.setDaemon(true);
                    return t;
                });
            }
            String banner = formatLine(Log.INFO, "LocalAiNotif",
                    "--- Session started: process=" + sProcessName
                            + " pid=" + safePid()
                            + " version=v" + Config.MODULE_VERSION_NAME
                            + " (" + Config.MODULE_VERSION_CODE + ") ---",
                    null);
            sFileExecutor.execute(() -> appendToFileLocked(logDir, fileName, banner));
        }
    }

    static void v(String tag, String msg) {
        try { Log.v(tag, safeMsg(msg)); } catch (Throwable ignored) {}
        record(Log.VERBOSE, tag, msg, null);
    }

    static void d(String tag, String msg) {
        try { Log.d(tag, safeMsg(msg)); } catch (Throwable ignored) {}
        record(Log.DEBUG, tag, msg, null);
    }

    static void i(String tag, String msg) {
        try { Log.i(tag, safeMsg(msg)); } catch (Throwable ignored) {}
        record(Log.INFO, tag, msg, null);
    }

    static void w(String tag, String msg) {
        try { Log.w(tag, safeMsg(msg)); } catch (Throwable ignored) {}
        record(Log.WARN, tag, msg, null);
    }

    static void w(String tag, String msg, Throwable t) {
        try { Log.w(tag, safeMsg(msg), t); } catch (Throwable ignored) {}
        record(Log.WARN, tag, msg, t);
    }

    static void e(String tag, String msg) {
        try { Log.e(tag, safeMsg(msg)); } catch (Throwable ignored) {}
        record(Log.ERROR, tag, msg, null);
    }

    static void e(String tag, String msg, Throwable t) {
        try { Log.e(tag, safeMsg(msg), t); } catch (Throwable ignored) {}
        record(Log.ERROR, tag, msg, t);
    }

    static void xposed(XposedModule module, int priority, String tag, String msg) {
        if (module != null) {
            try { module.log(priority, tag, safeMsg(msg)); } catch (Throwable ignored) {}
        }
        record(priority, tag, msg, null);
    }

    static void xposed(XposedModule module, int priority, String tag, String msg, Throwable t) {
        if (module != null) {
            try { module.log(priority, tag, safeMsg(msg), t); } catch (Throwable ignored) {}
        }
        record(priority, tag, msg, t);
    }

    static void record(int priority, String tag, String msg, Throwable t) {
        try {
            String formatted = formatLine(priority, tag, msg, t);
            synchronized (RING_LOCK) {
                if (sRing.size() >= MAX_RING_ENTRIES) {
                    sRing.pollFirst();
                    sDroppedCount++;
                }
                sRing.addLast(formatted);
            }
            ExecutorService executor;
            File dir;
            String fileName;
            synchronized (FILE_LOCK) {
                executor = sFileExecutor;
                dir = sLogDir;
                fileName = sLogFileName;
            }
            if (executor != null && dir != null && fileName != null) {
                executor.execute(() -> appendToFileLocked(dir, fileName, formatted));
            }
        } catch (Throwable ignored) {
        }
    }

    static Snapshot snapshot() {
        synchronized (RING_LOCK) {
            StringBuilder sb = new StringBuilder(Math.min(64 * 1024, sRing.size() * 96));
            boolean first = true;
            for (String entry : sRing) {
                if (!first) sb.append('\n');
                sb.append(entry);
                first = false;
            }
            if (sb.length() > 0) sb.append('\n');
            sb.append(PerfBench.snapshot());
            return new Snapshot(sProcessName, safePid(), sRing.size(), sDroppedCount, sb.toString());
        }
    }

    /** Clears the in-memory ring buffer (intended for unit tests). */
    static void clearRingForTesting() {
        synchronized (RING_LOCK) {
            sRing.clear();
            sDroppedCount = 0;
        }
    }

    static String readPersistedLogs(Context context, String fileName, int maxBytes) {
        if (context == null || fileName == null || fileName.isEmpty()) return "";
        return readPersistedLogs(new File(context.getFilesDir(), "logs"), fileName, maxBytes);
    }

    static String readPersistedLogs(File logDir, String fileName, int maxBytes) {
        if (logDir == null || fileName == null || fileName.isEmpty() || maxBytes <= 0) return "";
        ExecutorService executor;
        synchronized (FILE_LOCK) {
            executor = sFileExecutor;
        }
        if (executor != null) {
            try {
                Future<?> barrier = executor.submit(() -> {});
                barrier.get(FILE_FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
            }
        }
        synchronized (FILE_LOCK) {
            File backup = new File(logDir, fileName + ".1");
            File current = new File(logDir, fileName);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            appendFileBytes(backup, out);
            appendFileBytes(current, out);
            byte[] all = out.toByteArray();
            if (all.length == 0) return "";
            if (all.length <= maxBytes) {
                return sanitizeText(new String(all, StandardCharsets.UTF_8)).trim();
            }
            int offset = all.length - maxBytes;
            // Advance to next newline so we never split a UTF-8 sequence or cut mid-line.
            while (offset < all.length && all[offset] != '\n') {
                offset++;
            }
            if (offset < all.length) offset++;
            String tail = new String(all, offset, all.length - offset, StandardCharsets.UTF_8);
            return "... (truncated earlier persisted logs) ...\n" + sanitizeText(tail).trim();
        }
    }

    /**
     * Installs an on-demand {@link Config#ACTION_DUMP_LOGS} receiver once per process.
     * Safe to invoke multiple times; retries automatically if early-boot registration failed.
     */
    static boolean installDumpReceiverOnce(Context context, String processLabel) {
        if (context == null || processLabel == null || processLabel.isEmpty()) return false;
        synchronized (DUMP_LOCK) {
            if (sDumpReceiverInstalled) return true;
            Context appCtx = context.getApplicationContext();
            if (appCtx == null) appCtx = context;
            final Context receiverCtx = appCtx;
            try {
                IntentFilter filter = new IntentFilter(Config.ACTION_DUMP_LOGS);
                receiverCtx.registerReceiver(new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context ctx, Intent intent) {
                        handleDumpBroadcast(receiverCtx, intent, processLabel);
                    }
                }, filter, Context.RECEIVER_EXPORTED);
                sDumpReceiverInstalled = true;
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    static void handleDumpBroadcast(Context context, Intent intent, String processLabel) {
        if (context == null || intent == null) return;
        if (!Config.ACTION_DUMP_LOGS.equals(intent.getAction())) return;
        String requestId = intent.getStringExtra(Config.EXTRA_LOG_REQUEST_ID);
        if (requestId == null || requestId.isEmpty() || requestId.length() > 64) return;

        long now = SystemClock.elapsedRealtime();
        ExecutorService executor;
        synchronized (DUMP_LOCK) {
            if (now - sLastDumpElapsedMs < DUMP_COOLDOWN_MS) return;
            sLastDumpElapsedMs = now;
            if (sDumpExecutor == null) {
                sDumpExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "LocalAiNotif-log-dump");
                    t.setDaemon(true);
                    return t;
                });
            }
            executor = sDumpExecutor;
        }

        Snapshot snap = snapshot();
        Context appCtx = context.getApplicationContext();
        final Context callCtx = appCtx != null ? appCtx : context;
        final String label = processLabel != null && !processLabel.isEmpty() ? processLabel : snap.processName;
        executor.execute(() -> pushSnapshotToProvider(callCtx, requestId, label, snap));
    }

    // A finish reply may carry eight process reports plus three local sections.
    static String ipcTail(String text) {
        int limit = 32 * 1024;
        if (text.length() <= limit) return text;
        String marker = "... (truncated) ...\n";
        int start = text.length() - limit + marker.length();
        if (Character.isLowSurrogate(text.charAt(start))) start++;
        return marker + text.substring(start);
    }

    private static void pushSnapshotToProvider(Context ctx, String requestId, String processLabel, Snapshot snap) {
        Uri uri = Uri.parse("content://" + Config.AUTHORITY);
        Bundle payload = new Bundle();
        payload.putString(Config.KEY_LOG_REQUEST_ID, requestId);
        payload.putString(Config.KEY_LOG_PROCESS, processLabel);
        payload.putInt(Config.KEY_LOG_PID, snap.pid);
        payload.putInt(Config.KEY_LOG_ENTRIES, snap.entryCount);
        payload.putInt(Config.KEY_LOG_DROPPED, snap.droppedCount);
        payload.putString(Config.KEY_LOG_TEXT, ipcTail(snap.text));
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Bundle reply = ctx.getContentResolver().call(
                        uri, Config.METHOD_REPORT_PROCESS_LOGS, processLabel, payload);
                if (reply != null) return;
            } catch (Throwable ignored) {
            }
            if (attempt == 0) {
                try {
                    Thread.sleep(150L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * Redacts privacy-sensitive fields (notification titles and custom notification tags)
     * from a single log line.
     */
    static String sanitizeLine(String line) {
        if (line == null || line.isEmpty()) return "";
        String out = line;
        if (out.contains("classify ") && out.contains("title=")) {
            out = CLASSIFY_TITLE_PATTERN.matcher(out).replaceFirst("$1<redacted>");
        }
        if (out.indexOf('|') >= 0) {
            out = SBN_KEY_TAG_PATTERN.matcher(out).replaceAll("$1<redacted>$3");
        }
        return out;
    }

    static String sanitizeText(String text) {
        if (text == null || text.isEmpty()) return "";
        if (!text.contains("title=") && text.indexOf('|') < 0) return text;
        String[] lines = text.split("\n", -1);
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) sb.append('\n');
            sb.append(sanitizeLine(lines[i]));
        }
        return sb.toString();
    }

    static String formatLine(int priority, String tag, String msg, Throwable t) {
        String ts;
        try {
            ts = LocalDateTime.now().format(TS_FMT);
        } catch (Throwable ignored) {
            ts = "00-00 00:00:00.000";
        }
        String safeTag = (tag == null || tag.isEmpty()) ? "LocalAiNotif" : tag;
        String body = sanitizeText(safeMsg(msg)).replace('\r', ' ');
        if (body.length() > MAX_LINE_CHARS) {
            body = body.substring(0, MAX_LINE_CHARS) + "…";
        }
        StringBuilder sb = new StringBuilder(body.length() + 64);
        sb.append(ts)
                .append(' ')
                .append(safePid())
                .append(' ')
                .append(safeTid())
                .append(' ')
                .append(levelChar(priority))
                .append(' ')
                .append(safeTag)
                .append(": ")
                .append(body);
        if (t != null) {
            appendStackTrace(sb, t);
        }
        return sb.toString();
    }

    private static void appendStackTrace(StringBuilder sb, Throwable t) {
        try {
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            t.printStackTrace(pw);
            pw.flush();
            String trace = sanitizeText(sw.toString()).replace("\r\n", "\n").replace('\r', '\n');
            String[] lines = trace.split("\n");
            int addedChars = 0;
            int count = Math.min(lines.length, MAX_STACK_LINES);
            for (int i = 0; i < count; i++) {
                String line = lines[i];
                if (addedChars + line.length() > MAX_STACK_CHARS) {
                    sb.append("\n    ... (stack trace truncated)");
                    return;
                }
                sb.append("\n    ").append(line);
                addedChars += line.length();
            }
            if (lines.length > count) {
                sb.append("\n    ... (").append(lines.length - count).append(" more lines)");
            }
        } catch (Throwable ignored) {
            sb.append("\n    ").append(t.getClass().getName());
        }
    }

    private static void appendToFileLocked(File logDir, String fileName, String entry) {
        synchronized (FILE_LOCK) {
            try {
                if (!logDir.exists() && !logDir.mkdirs() && !logDir.isDirectory()) return;
                File current = new File(logDir, fileName);
                byte[] bytes = (entry + "\n").getBytes(StandardCharsets.UTF_8);
                if (current.exists() && current.length() + bytes.length > MAX_LOG_FILE_BYTES) {
                    File backup = new File(logDir, fileName + ".1");
                    if (backup.exists()) {
                        backup.delete();
                    }
                    if (!current.renameTo(backup)) {
                        current.delete();
                    }
                }
                try (FileOutputStream fos = new FileOutputStream(current, true)) {
                    fos.write(bytes);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void appendFileBytes(File file, ByteArrayOutputStream out) {
        if (file == null || !file.isFile()) return;
        byte[] buf = new byte[8192];
        try (FileInputStream fis = new FileInputStream(file)) {
            int n;
            while ((n = fis.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } catch (IOException ignored) {
        }
    }

    private static char levelChar(int priority) {
        return switch (priority) {
            case Log.VERBOSE -> 'V';
            case Log.DEBUG -> 'D';
            case Log.INFO -> 'I';
            case Log.WARN -> 'W';
            case Log.ERROR -> 'E';
            case Log.ASSERT -> 'A';
            default -> 'I';
        };
    }

    private static int safePid() {
        try {
            return Process.myPid();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static long safeTid() {
        try {
            return Process.myTid();
        } catch (Throwable ignored) {
            return Thread.currentThread().getId();
        }
    }

    private static String safeMsg(String msg) {
        return msg != null ? msg : "";
    }
}
