package io.github.internetbugs.localainotif;

import android.app.ActivityManager;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Process;
import android.os.SystemClock;
import android.provider.MediaStore;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Collects structured diagnostics, cross-process hook logs (via on-demand broadcast),
 * persisted {@code :inference} logs, and UID-scoped {@code logcat} (main + crash, including
 * native MNN / Hexagon NPU / Vulkan output) into a sanitized plain-text report without root.
 */
final class LogExporter {
    static final String PROC_SYSTEM_SERVER = "system_server";
    static final String PROC_SYSTEM_UI = "com.android.systemui";
    static final String PROC_SETTINGS = "com.android.settings";
    static final String PROC_MIUI_NOTIF = "com.miui.notification";

    private static final String[] TARGET_PACKAGES = {
            "android",
            PROC_SYSTEM_UI,
            PROC_SETTINGS,
            PROC_MIUI_NOTIF,
            MiMoProtocol.AI_SERVICE_PACKAGE
    };
    private static final String[] ORDERED_PROCESSES = {
            PROC_SYSTEM_SERVER,
            PROC_SYSTEM_UI,
            PROC_SETTINGS,
            PROC_MIUI_NOTIF,
            MiMoProtocol.AI_SERVICE_PACKAGE
    };

    private static final long CROSS_PROCESS_WAIT_MS = 750L;
    private static final long LOGCAT_TIMEOUT_SECONDS = 4L;
    private static final int MAIN_LOGCAT_FETCH_LINES = 3000;
    private static final int MAIN_LOGCAT_MAX_BYTES = 512 * 1024;
    private static final int MAIN_LOGCAT_KEEP_LINES = 2200;
    private static final int UI_LOGCAT_TAIL_CONTEXT = 150;
    private static final int CRASH_LOGCAT_FETCH_LINES = 500;
    private static final int CRASH_LOGCAT_MAX_BYTES = 128 * 1024;
    private static final int APP_FILE_LOG_MAX_BYTES = 64 * 1024;
    private static final int MAX_CACHED_EXPORT_FILES = 3;

    private static final DateTimeFormatter FILE_TS_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT);
    private static final DateTimeFormatter DISPLAY_TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss Z", Locale.ROOT);

    /**
     * Parses standard {@code logcat -v threadtime} prefix:
     * {@code MM-dd HH:mm:ss.SSS  1234  5678 I TagName: message}
     */
    private static final Pattern THREADTIME_PATTERN = Pattern.compile(
            "^\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\s+(\\d+)\\s+\\d+\\s+([VDIWEFA])\\s+([^:]+):(.*)$");

    static final class ProcessReport {
        final String processName;
        final boolean responded;
        final int pid;
        final int entryCount;
        final int droppedCount;
        final String text;

        ProcessReport(String processName, boolean responded, int pid, int entryCount, int droppedCount, String text) {
            this.processName = processName;
            this.responded = responded;
            this.pid = pid;
            this.entryCount = entryCount;
            this.droppedCount = droppedCount;
            this.text = text != null ? text : "";
        }
    }

    static final class ExportResult {
        final File file;
        final String fileName;
        final long sizeBytes;
        final boolean providerResponded;
        final int inferencePid;
        final int inferenceHistoryLines;
        final int appLogcatLines;
        final int crashLines;
        final Map<String, ProcessReport> processReports;

        ExportResult(
                File file,
                String fileName,
                long sizeBytes,
                boolean providerResponded,
                int inferencePid,
                int inferenceHistoryLines,
                int appLogcatLines,
                int crashLines,
                Map<String, ProcessReport> processReports) {
            this.file = file;
            this.fileName = fileName;
            this.sizeBytes = sizeBytes;
            this.providerResponded = providerResponded;
            this.inferencePid = inferencePid;
            this.inferenceHistoryLines = inferenceHistoryLines;
            this.appLogcatLines = appLogcatLines;
            this.crashLines = crashLines;
            this.processReports = processReports;
        }

        ProcessReport reportOf(String processName) {
            return processReports.get(processName);
        }
    }

    private LogExporter() {}

    static ExportResult collect(Context context, String uiDiagnosticsSummary) throws IOException {
        ZonedDateTime now = ZonedDateTime.now();
        String fileName = "LocalAiNotif-log-" + now.format(FILE_TS_FMT) + ".txt";
        String exportTimeDisplay = now.format(DISPLAY_TS_FMT);

        // 1. Start cross-process collection session on :inference provider.
        String requestId = null;
        try {
            Bundle begin = context.getContentResolver().call(
                    HyperSettingsUi.PROVIDER, Config.METHOD_BEGIN_LOG_EXPORT, null, null);
            if (begin != null && "0".equals(begin.getString("status"))) {
                requestId = begin.getString(Config.KEY_LOG_REQUEST_ID);
            }
        } catch (Throwable t) {
            DiagnosticLog.w("LocalAiNotif", "Failed to start log export session: " + t.getMessage());
        }

        // 2. Ask hooked system processes to snapshot and push their ring buffers asynchronously.
        long broadcastAt = SystemClock.elapsedRealtime();
        if (requestId != null && !requestId.isEmpty()) {
            for (String pkg : TARGET_PACKAGES) {
                try {
                    Intent dumpIntent = new Intent(Config.ACTION_DUMP_LOGS)
                            .setPackage(pkg)
                            .putExtra(Config.EXTRA_LOG_REQUEST_ID, requestId);
                    context.sendBroadcast(dumpIntent);
                } catch (Throwable ignored) {
                }
            }
        }

        // 3. Do local capture in parallel with the cross-process wait window.
        String deviceAndMemory = collectDeviceAndMemoryInfo(context);
        List<String> rawMainLogcat = captureLogcat("main", MAIN_LOGCAT_FETCH_LINES, MAIN_LOGCAT_MAX_BYTES);
        List<String> rawCrashLogcat = captureLogcat("crash", CRASH_LOGCAT_FETCH_LINES, CRASH_LOGCAT_MAX_BYTES);
        String appFileLogs = DiagnosticLog.readPersistedLogs(context, "app.log", APP_FILE_LOG_MAX_BYTES);
        DiagnosticLog.Snapshot appRing = DiagnosticLog.snapshot();

        if (requestId != null && !requestId.isEmpty()) {
            long remaining = CROSS_PROCESS_WAIT_MS - (SystemClock.elapsedRealtime() - broadcastAt);
            if (remaining > 0L) {
                try {
                    Thread.sleep(remaining);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        // 4. Finish session on :inference and gather all process snapshots + persisted inference logs.
        boolean providerResponded = false;
        int inferencePid = 0;
        String inferenceDiagnostics = "";
        String inferenceFileLogs = "";
        String inferenceRingLogs = "";
        int inferenceRingEntries = 0;
        int inferenceRingDropped = 0;
        Bundle processBundle = null;

        try {
            Bundle finish = context.getContentResolver().call(
                    HyperSettingsUi.PROVIDER, Config.METHOD_FINISH_LOG_EXPORT, requestId, null);
            if (finish != null && "0".equals(finish.getString("status"))) {
                providerResponded = true;
                inferencePid = finish.getInt(Config.KEY_INFERENCE_PID, 0);
                inferenceDiagnostics = nonNull(finish.getString(Config.KEY_INFERENCE_DIAGNOSTICS));
                inferenceFileLogs = nonNull(finish.getString(Config.KEY_INFERENCE_FILE_LOGS));
                inferenceRingLogs = nonNull(finish.getString(Config.KEY_INFERENCE_RING_LOGS));
                inferenceRingEntries = finish.getInt(Config.KEY_LOG_ENTRIES, 0);
                inferenceRingDropped = finish.getInt(Config.KEY_LOG_DROPPED, 0);
                processBundle = finish.getBundle(Config.KEY_PROCESS_LOG_BUNDLE);
            }
        } catch (Throwable t) {
            DiagnosticLog.w("LocalAiNotif", "Failed to finish log export session: " + t.getMessage());
        }

        Map<String, ProcessReport> processReports = new LinkedHashMap<>();
        for (String proc : ORDERED_PROCESSES) {
            Bundle b = processBundle != null ? processBundle.getBundle(proc) : null;
            if (b != null) {
                processReports.put(proc, new ProcessReport(
                        proc,
                        true,
                        b.getInt(Config.KEY_LOG_PID, 0),
                        b.getInt(Config.KEY_LOG_ENTRIES, 0),
                        b.getInt(Config.KEY_LOG_DROPPED, 0),
                        DiagnosticLog.sanitizeText(nonNull(b.getString(Config.KEY_LOG_TEXT)))));
            } else {
                processReports.put(proc, new ProcessReport(proc, false, 0, 0, 0, ""));
            }
        }

        List<String> filteredMainLogcat = filterAppAndInferenceLogcat(
                rawMainLogcat, Process.myPid(), inferencePid);
        List<String> sanitizedCrashLogcat = sanitizeLines(rawCrashLogcat);

        String inferenceHistoryText = !inferenceFileLogs.isEmpty() ? inferenceFileLogs : inferenceRingLogs;
        int inferenceHistoryLines = countNonEmptyLines(inferenceHistoryText);

        // 5. Assemble structured plain-text diagnostic report.
        StringBuilder report = new StringBuilder(64 * 1024);
        report.append("================================================================================\n");
        report.append("LocalAiNotif For HyperOS 诊断日志\n");
        report.append("================================================================================\n");
        report.append("导出时间: ").append(exportTimeDisplay).append('\n');
        report.append("隐私保护: 已自动隐藏通知标题与自定义通知 Tag，不含通知正文与摘要原文。\n\n");

        appendSectionHeader(report, "[1] 设备与模块环境");
        if (uiDiagnosticsSummary != null && !uiDiagnosticsSummary.isEmpty()) {
            report.append(uiDiagnosticsSummary.trim()).append('\n');
        }
        if (!deviceAndMemory.isEmpty()) {
            report.append('\n').append(deviceAndMemory.trim()).append('\n');
        }

        appendSectionHeader(report, "[2] 模块配置、模型与推理引擎状态 (:inference)");
        if (providerResponded && !inferenceDiagnostics.isEmpty()) {
            report.append(inferenceDiagnostics.trim()).append('\n');
        } else {
            report.append("(未能连接 :inference 进程，可能正在重启或受系统限制)\n");
        }

        appendSectionHeader(report, "[3] 跨进程 Hook 采集状态");
        for (ProcessReport pr : processReports.values()) {
            report.append("- ").append(pr.processName).append(": ");
            if (pr.responded) {
                report.append("已采集 (PID=").append(pr.pid)
                        .append(", ").append(pr.entryCount).append(" 条");
                if (pr.droppedCount > 0) {
                    report.append(", 已轮转丢弃 ").append(pr.droppedCount).append(" 条");
                }
                report.append(")\n");
            } else {
                report.append("未响应（进程未运行、Hook 未激活，或更新后尚未软重启）\n");
            }
        }

        appendProcessSection(report, "[4] system_server Hook 日志", processReports.get(PROC_SYSTEM_SERVER));
        appendProcessSection(report, "[5] com.android.systemui Hook 日志", processReports.get(PROC_SYSTEM_UI));

        ProcessReport settingsRep = processReports.get(PROC_SETTINGS);
        ProcessReport miuiNotifRep = processReports.get(PROC_MIUI_NOTIF);
        if ((settingsRep != null && settingsRep.responded) || (miuiNotifRep != null && miuiNotifRep.responded)) {
            appendSectionHeader(report, "[6] 系统设置与通知中心 Hook 日志");
            if (settingsRep != null && settingsRep.responded) {
                report.append("--- com.android.settings (PID=").append(settingsRep.pid).append(") ---\n");
                report.append(settingsRep.text.isEmpty() ? "(无日志)\n" : settingsRep.text + "\n");
            }
            if (miuiNotifRep != null && miuiNotifRep.responded) {
                report.append("--- com.miui.notification (PID=").append(miuiNotifRep.pid).append(") ---\n");
                report.append(miuiNotifRep.text.isEmpty() ? "(无日志)\n" : miuiNotifRep.text + "\n");
            }
        }

        appendSectionHeader(report, "[7] :inference 持久化历史日志（跨进程重启保留）");
        if (!inferenceFileLogs.isEmpty()) {
            report.append(inferenceFileLogs.trim()).append('\n');
        } else if (!inferenceRingLogs.isEmpty()) {
            report.append("(磁盘日志为空，回退内存缓冲: ")
                    .append(inferenceRingEntries).append(" 条, 丢弃 ")
                    .append(inferenceRingDropped).append(" 条)\n")
                    .append(inferenceRingLogs.trim()).append('\n');
        } else {
            report.append("(暂无记录)\n");
        }

        appendSectionHeader(report, "[8] 应用主进程日志 (UI / 模型下载)");
        String appLogs = !appFileLogs.isEmpty() ? appFileLogs : appRing.text;
        if (appLogs != null && !appLogs.trim().isEmpty()) {
            report.append(appLogs.trim()).append('\n');
        } else {
            report.append("(暂无记录)\n");
        }

        appendSectionHeader(report, "[9] 应用与推理进程实时 Logcat（含 Native MNN / Hexagon NPU / Vulkan）");
        if (!filteredMainLogcat.isEmpty()) {
            for (String line : filteredMainLogcat) {
                report.append(line).append('\n');
            }
        } else {
            report.append("(无可用 logcat 输出)\n");
        }

        appendSectionHeader(report, "[10] 崩溃日志 (logcat -b crash)");
        if (!sanitizedCrashLogcat.isEmpty()) {
            for (String line : sanitizedCrashLogcat) {
                report.append(line).append('\n');
            }
        } else {
            report.append("(无崩溃记录)\n");
        }

        appendProcessSection(report, "[11] 小米 AI 服务 Hook 日志",
                processReports.get(MiMoProtocol.AI_SERVICE_PACKAGE));

        // 6. Write report to cache/exported_logs/ for instant save or share.
        File exportDir = LogShareProvider.exportDirectory(context);
        if (!exportDir.exists() && !exportDir.mkdirs() && !exportDir.isDirectory()) {
            throw new IOException("无法创建日志缓存目录");
        }
        pruneOldExports(exportDir, MAX_CACHED_EXPORT_FILES - 1);
        File outFile = new File(exportDir, fileName);
        byte[] utf8Bytes = report.toString().getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            fos.write(utf8Bytes);
        }

        return new ExportResult(
                outFile,
                fileName,
                outFile.length(),
                providerResponded,
                inferencePid,
                inferenceHistoryLines,
                filteredMainLogcat.size(),
                sanitizedCrashLogcat.size(),
                processReports);
    }

    static String saveToDownloads(Context context, File sourceFile, String fileName) throws IOException {
        if (sourceFile == null || !sourceFile.isFile()) {
            throw new IOException("日志缓存文件不存在");
        }
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/LocalAiNotif");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);

        Uri itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (itemUri == null) {
            throw new IOException("无法在系统「下载」目录创建日志文件");
        }
        try {
            copyToUri(context, sourceFile, itemUri);
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(itemUri, done, null, null);
            return "Download/LocalAiNotif/" + fileName;
        } catch (IOException | RuntimeException e) {
            try {
                resolver.delete(itemUri, null, null);
            } catch (Throwable ignored) {
            }
            if (e instanceof IOException io) throw io;
            throw new IOException("保存日志失败: " + e.getMessage(), e);
        }
    }

    static void copyToUri(Context context, File sourceFile, Uri destinationUri) throws IOException {
        if (sourceFile == null || !sourceFile.isFile()) {
            throw new IOException("日志缓存文件不存在");
        }
        if (destinationUri == null) {
            throw new IOException("目标路径无效");
        }
        try (FileInputStream fis = new FileInputStream(sourceFile);
             OutputStream os = context.getContentResolver().openOutputStream(destinationUri, "w")) {
            if (os == null) {
                throw new IOException("无法打开目标输出流");
            }
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = fis.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
            os.flush();
        }
    }

    static Intent createShareIntent(File sourceFile, String fileName) {
        Uri uri = LogShareProvider.getUriForFile(sourceFile);
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.putExtra(Intent.EXTRA_SUBJECT, fileName);
        send.setClipData(ClipData.newRawUri(fileName, uri));
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return Intent.createChooser(send, "分享运行日志");
    }

    /**
     * Filters UID-scoped main logcat: keeps all lines from {@code :inference} (and any prior
     * restarted non-UI PIDs), keeps warnings/errors/module lines from the UI PID, and retains
     * a short tail of recent UI lines for context.
     */
    static List<String> filterAppAndInferenceLogcat(List<String> rawLines, int uiPid, int inferencePid) {
        if (rawLines == null || rawLines.isEmpty()) return List.of();
        List<String> sanitized = new ArrayList<>(rawLines.size());
        for (String line : rawLines) {
            if (line == null) continue;
            sanitized.add(DiagnosticLog.sanitizeLine(line));
        }

        boolean[] keep = new boolean[sanitized.size()];
        ArrayDeque<Integer> recentUiIndices = new ArrayDeque<>(UI_LOGCAT_TAIL_CONTEXT + 1);
        boolean lastLineKept = false;

        for (int i = 0; i < sanitized.size(); i++) {
            String line = sanitized.get(i);
            Matcher m = THREADTIME_PATTERN.matcher(line);
            if (!m.matches()) {
                // Continuation or header line (e.g. "--------- beginning of main")
                if (line.startsWith("--------- ") || lastLineKept) {
                    keep[i] = true;
                }
                continue;
            }
            int pid;
            try {
                pid = Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
                pid = -1;
            }
            char level = m.group(2).charAt(0);
            String tag = m.group(3).trim();
            String msg = m.group(4);

            boolean shouldKeep;
            if (uiPid > 0 && pid == uiPid) {
                shouldKeep = level == 'W' || level == 'E' || level == 'F' || level == 'A'
                        || isRelevantTagOrMessage(tag, msg);
                if (!shouldKeep) {
                    if (recentUiIndices.size() >= UI_LOGCAT_TAIL_CONTEXT) {
                        recentUiIndices.pollFirst();
                    }
                    recentUiIndices.addLast(i);
                }
            } else {
                // Keep all lines from :inference (current or prior restarted PIDs).
                shouldKeep = true;
            }
            keep[i] = shouldKeep;
            lastLineKept = shouldKeep;
        }
        for (Integer idx : recentUiIndices) {
            keep[idx] = true;
        }

        List<String> filtered = new ArrayList<>(Math.min(sanitized.size(), MAIN_LOGCAT_KEEP_LINES));
        for (int i = 0; i < sanitized.size(); i++) {
            if (keep[i]) filtered.add(sanitized.get(i));
        }
        if (filtered.size() > MAIN_LOGCAT_KEEP_LINES) {
            int start = filtered.size() - MAIN_LOGCAT_KEEP_LINES;
            List<String> capped = new ArrayList<>(MAIN_LOGCAT_KEEP_LINES + 1);
            capped.add("... (trimmed " + start + " older logcat lines) ...");
            capped.addAll(filtered.subList(start, filtered.size()));
            return capped;
        }
        return filtered;
    }

    private static boolean isRelevantTagOrMessage(String tag, String msg) {
        if (tag.startsWith("LocalAi") || tag.contains("MNN") || tag.contains("Hexagon")
                || tag.contains("FastRPC") || tag.contains("adsprpc") || tag.contains("cdsprpc")
                || tag.contains("Vulkan") || tag.contains("AndroidRuntime") || tag.equals("DEBUG")) {
            return true;
        }
        return msg.contains("LocalAi") || msg.contains("MNN") || msg.contains("Exception")
                || msg.contains("FATAL");
    }

    private static List<String> sanitizeLines(List<String> rawLines) {
        if (rawLines == null || rawLines.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(rawLines.size());
        for (String line : rawLines) {
            if (line == null) continue;
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--------- beginning of ")) {
                continue;
            }
            out.add(DiagnosticLog.sanitizeLine(line));
        }
        return out;
    }

    private static List<String> captureLogcat(String buffer, int maxLines, int maxBytes) {
        ProcessBuilder pb = new ProcessBuilder(
                "/system/bin/logcat", "-d", "-b", buffer, "-v", "threadtime", "-t", String.valueOf(maxLines));
        pb.redirectErrorStream(true);
        java.lang.Process proc = null;
        try {
            proc = pb.start();
            final java.lang.Process running = proc;
            final ArrayDeque<String> ring = new ArrayDeque<>();
            Thread reader = new Thread(() -> {
                int totalBytes = 0;
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(running.getInputStream(), StandardCharsets.UTF_8), 8192)) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        int lineBytes = line.length() + 1;
                        synchronized (ring) {
                            ring.addLast(line);
                            totalBytes += lineBytes;
                            while (totalBytes > maxBytes && ring.size() > 1) {
                                String removed = ring.pollFirst();
                                if (removed != null) {
                                    totalBytes -= (removed.length() + 1);
                                }
                            }
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "LocalAiNotif-logcat-" + buffer);
            reader.setDaemon(true);
            reader.start();
            boolean finished = proc.waitFor(LOGCAT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                try {
                    proc.getInputStream().close();
                } catch (IOException ignored) {
                }
            }
            reader.join(500L);
            synchronized (ring) {
                return new ArrayList<>(ring);
            }
        } catch (Throwable t) {
            return List.of("(logcat -b " + buffer + " 读取失败: " + t.getMessage() + ")");
        } finally {
            if (proc != null) {
                try {
                    proc.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String collectDeviceAndMemoryInfo(Context context) {
        StringBuilder sb = new StringBuilder();
        sb.append("ui_pid=").append(Process.myPid())
                .append(", uid=").append(Process.myUid())
                .append('\n');
        sb.append("manufacturer=").append(Build.MANUFACTURER)
                .append(", brand=").append(Build.BRAND)
                .append(", model=").append(Build.MODEL)
                .append(", device=").append(Build.DEVICE)
                .append(", hardware=").append(Build.HARDWARE)
                .append('\n');
        String socModel = Build.VERSION.SDK_INT >= 31 ? nonNull(Build.SOC_MODEL) : "";
        String socMfr = Build.VERSION.SDK_INT >= 31 ? nonNull(Build.SOC_MANUFACTURER) : "";
        String boardPlatform = getSystemProperty("ro.board.platform");
        sb.append("soc=").append(socMfr).append(' ').append(socModel)
                .append(", board_platform=").append(boardPlatform)
                .append(", abis=").append(Arrays.toString(Build.SUPPORTED_ABIS))
                .append('\n');
        sb.append("android=").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT)
                .append(", patch=").append(Build.VERSION.SECURITY_PATCH)
                .append("), fingerprint=").append(Build.FINGERPRINT)
                .append('\n');
        String osInc = getSystemProperty("ro.mi.os.version.incremental");
        String osName = getSystemProperty("ro.mi.os.version.name");
        if (!osInc.isEmpty() || !osName.isEmpty()) {
            sb.append("hyperos_incremental=").append(osInc)
                    .append(", hyperos_name=").append(osName)
                    .append('\n');
        }
        try {
            ActivityManager am = context.getSystemService(ActivityManager.class);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                sb.append("ram_avail=").append(ModelCatalog.formatBytes(mi.availMem))
                        .append(" / ram_total=").append(ModelCatalog.formatBytes(mi.totalMem))
                        .append(", low_memory=").append(mi.lowMemory)
                        .append('\n');
            }
        } catch (Throwable ignored) {
        }
        return sb.toString().trim();
    }

    private static String getSystemProperty(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getDeclaredMethod("get", String.class, String.class);
            Object val = get.invoke(null, key, "");
            return val != null ? val.toString().trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void appendSectionHeader(StringBuilder sb, String title) {
        sb.append('\n');
        sb.append("--------------------------------------------------------------------------------\n");
        sb.append(title).append('\n');
        sb.append("--------------------------------------------------------------------------------\n");
    }

    private static void appendProcessSection(StringBuilder sb, String title, ProcessReport rep) {
        appendSectionHeader(sb, title);
        if (rep == null || !rep.responded) {
            sb.append("(未收到进程响应；如刚更新模块，请软重启设备后再导出，或在 LSPosed 管理器中查看模块日志)\n");
        } else if (rep.text.trim().isEmpty()) {
            sb.append("(已响应 PID=").append(rep.pid).append("，暂无记录)\n");
        } else {
            sb.append(rep.text.trim()).append('\n');
        }
    }

    private static void pruneOldExports(File exportDir, int keepCount) {
        File[] files = exportDir.listFiles((dir, name) -> name != null && name.endsWith(".txt"));
        if (files == null || files.length <= keepCount) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        for (int i = Math.max(0, keepCount); i < files.length; i++) {
            files[i].delete();
        }
    }

    private static int countNonEmptyLines(String text) {
        if (text == null || text.isEmpty()) return 0;
        int count = 0;
        int start = 0;
        int len = text.length();
        while (start < len) {
            int nl = text.indexOf('\n', start);
            int end = nl >= 0 ? nl : len;
            for (int i = start; i < end; i++) {
                if (!Character.isWhitespace(text.charAt(i))) {
                    count++;
                    break;
                }
            }
            if (nl < 0) break;
            start = nl + 1;
        }
        return count;
    }

    private static String nonNull(String s) {
        return s != null ? s : "";
    }
}
