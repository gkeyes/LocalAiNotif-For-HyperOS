package io.github.internetbugs.localainotif;

import android.content.Context;
import android.os.StatFs;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * Preset MNN-LLM model catalog, source URL helpers, and local model directory inspection.
 */
final class ModelCatalog {
    static final String MARKER_INCOMPLETE = ".incomplete";

    static final class ModelSpec {
        final String id;
        final String displayName;
        final String badgeText;
        final String shortSummary;
        final String specFootnote;
        final String detailDescription;
        final String quantizationLabel;
        final String peakRamLabel;
        final String speedLabel;
        final String dirName;
        final String modelScopeRepo;
        final String huggingFaceRepo;
        final long estimatedSizeBytes;
        /** Verified Hexagon body graph identity; 0 means this preset has no verified whole-graph body path yet. */
        final long npuGraphBytes;
        final String npuGraphSha256;
        /**
         * Whether this preset's Hexagon <em>mixed</em> inference path (non-body mode: operators the
         * DSP cannot run fall back to CPU per op) is verified on real hardware. Only meaningful for
         * presets without a whole-graph body identity; body-path presets (2B) decide via npuBody.
         */
        final boolean npuMixedVerified;
        /** Extra "NPU 摘要后内存" spec row; null means the preset has no such measurement. */
        final String npuSummaryRamLabel;
        /** Full footnote below the spec block, worded per preset because only some are measured. */
        final String measurementNote;
        /**
         * Auto mode skips Vulkan for this preset and falls back straight to CPU; a matching NPU
         * graph still puts Hexagon first. Set when the preset's Vulkan cold start times out on the
         * reference device (4B), so a doomed Vulkan attempt only costs the user a long wait.
         */
        final boolean preferCpu;

        ModelSpec(
                String id,
                String displayName,
                String badgeText,
                String shortSummary,
                String specFootnote,
                String detailDescription,
                String quantizationLabel,
                String peakRamLabel,
                String speedLabel,
                String dirName,
                String modelScopeRepo,
                String huggingFaceRepo,
                long estimatedSizeBytes,
                long npuGraphBytes,
                String npuGraphSha256,
                boolean npuMixedVerified,
                String npuSummaryRamLabel,
                String measurementNote,
                boolean preferCpu) {
            this.id = id;
            this.displayName = displayName;
            this.badgeText = badgeText;
            this.shortSummary = shortSummary;
            this.specFootnote = specFootnote;
            this.detailDescription = detailDescription;
            this.quantizationLabel = quantizationLabel;
            this.peakRamLabel = peakRamLabel;
            this.speedLabel = speedLabel;
            this.dirName = dirName;
            this.modelScopeRepo = modelScopeRepo;
            this.huggingFaceRepo = huggingFaceRepo;
            this.estimatedSizeBytes = estimatedSizeBytes;
            this.npuGraphBytes = npuGraphBytes;
            this.npuGraphSha256 = npuGraphSha256;
            this.npuMixedVerified = npuMixedVerified;
            this.npuSummaryRamLabel = npuSummaryRamLabel;
            this.measurementNote = measurementNote;
            this.preferCpu = preferCpu;
        }
    }

    // The two mirrors publish the same C4 text graph. Only hash the small graph, never the weights.
    private static final String NPU_BODY_SHA256 = "537118e2cd5228c87d05f7e32774625f4087e2cd4b14fc338f960951d695cfcd";

    static final ModelSpec RECOMMENDED = new ModelSpec(
            "qwen3.5-2b",
            "Qwen3.5-2B",
            "推荐",
            "用于中文通知分类和摘要，支持在骁龙 NPU 上运行模型主体和贪心采样。",
            "约 1.27 GB，MNN 4 位量化",
            "选择 Hexagon 时，NPU 运行 Transformer 并选出每个输出 token，CPU 负责分词。NPU 不可用时回退 CPU。",
            "MNN INT4",
            "CPU 1,725 MiB\nGPU（Vulkan）2,208 MiB\nNPU（Hexagon）593.5 MiB",
            "CPU 0.73 秒\nGPU（Vulkan）2.72 秒\nNPU（Hexagon）408 毫秒",
            Config.RECOMMENDED_MODEL_DIR,
            "MNN/Qwen3.5-2B-MNN",
            "taobao-mnn/Qwen3.5-2B-MNN",
            1_271_728_585L,
            2_603_920L,
            NPU_BODY_SHA256,
            false,
            "进程 RSS 279.3 MiB\n共享 DMA 缓冲区 1.07 GiB",
            "小米 15 实测。峰值内存为进程 RSS，响应速度为模型就绪后生成一条短通知摘要的耗时，均取中位数。"
                    + "NPU 采样版测八次，CPU 和 GPU 后端各测三次。NPU 加载含首次探测约 1.65 秒，解码约 34.9 token/s。共享缓冲区与进程 RSS 可能重叠。",
            false
    );

    static final List<ModelSpec> PRESETS = List.of(
            RECOMMENDED,
            new ModelSpec(
                    "qwen3.5-0.8b",
                    "Qwen3.5-0.8B",
                    null,
                    "可选的小模型，下载体积更小。",
                    "约 550 MB，MNN 4 位量化",
                    "选择 Hexagon 时使用 NPU 与 CPU 混合推理。NPU 不可用时回退 CPU。",
                    "MNN INT4",
                    "CPU 924 MiB\nGPU（Vulkan）1,020 MiB\nNPU 混合 299 MiB",
                    "CPU 0.36 秒\nGPU（Vulkan）0.68 秒\nNPU 混合 0.99 秒",
                    "qwen3.5-0.8b-mnn",
                    "MNN/Qwen3.5-0.8B-MNN",
                    "taobao-mnn/Qwen3.5-0.8B-MNN",
                    547_600_000L,
                    0L,
                    null,
                    true,
                    null,
                    "小米 15 实测。峰值内存为进程 RSS，响应速度为模型就绪后生成一条短通知摘要的耗时，均取中位数。各后端测三次。",
                    false
            ),
            new ModelSpec(
                    "qwen3-4b-instruct-2507",
                    "Qwen3-4B-Instruct-2507",
                    "更强",
                    "可选的大模型，中文通知分类和摘要质量更好，下载体积更大。",
                    "约 2.47 GB，MNN 4 位量化",
                    "质量强于 Qwen3.5-2B，适合更复杂的中文通知分类和摘要。选择 Hexagon 时，NPU 运行模型主体并选出每个输出 token，CPU 负责分词；NPU 不可用时回退 CPU。",
                    "MNN INT4",
                    "Hexagon NPU 约 117 MiB\nCPU 约 2,536 MiB",
                    "Hexagon NPU 约 2.4 秒\nCPU 约 3.9 秒",
                    "qwen3-4b-instruct-2507-mnn",
                    "MNN/Qwen3-4B-Instruct-2507-MNN",
                    "taobao-mnn/Qwen3-4B-Instruct-2507-MNN",
                    2_467_888_666L,
                    1_558_936L,
                    "cadec4b36895cc98ce3996c0694644120e41a52584b750864d968cd1bc39b6fd",
                    false,
                    null,
                    "小米 14 实测。峰值内存为进程 PSS，响应速度为模型就绪后生成一条短通知摘要的耗时，均取中位数。各后端测三次。",
                    true
            )
    );

    private static final String MODELSCOPE_2B_REVISION = "607d5f78a6f34edebf27c2e60ca726ff77341ae7";
    private static final String HF_2B_REVISION = "77cc78a9ec864f0a7067a4458c181a9c7c0f0378";

    private ModelCatalog() {}

    /**
     * Whether the graph file matches the verified Hexagon body identity of the given preset
     * (exact size first, then SHA-256). Presets without a verified whole-graph body path
     * (empty identity) always return false; their mixed-path eligibility is a separate flag.
     */
    static boolean isNpuBodyGraph(ModelSpec spec, File graph) {
        if (spec.npuGraphBytes <= 0L || spec.npuGraphSha256 == null) return false;
        if (graph.length() != spec.npuGraphBytes) return false;
        try (InputStream input = Files.newInputStream(graph.toPath())) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
            return spec.npuGraphSha256.equals(HexFormat.of().formatHex(digest.digest()));
        } catch (IOException | NoSuchAlgorithmException e) {
            return false;
        }
    }

    static File defaultModelDir(Context context) {
        for (ModelSpec preset : PRESETS) {
            if (isInstalled(context, preset)) return modelDir(context, preset);
        }
        File legacy = new File(modelsRoot(context), "qwen3-1.7b-mnn");
        return isModelDirValid(legacy) ? legacy : modelDir(context, RECOMMENDED);
    }

    static ModelSpec findById(String id) {
        if (id == null) return null;
        for (ModelSpec spec : PRESETS) {
            if (spec.id.equals(id)) return spec;
        }
        return null;
    }

    static ModelSpec findByPath(Context context, String path) {
        if (path == null || path.trim().isEmpty()) return null;
        File target = new File(path.trim());
        String targetCanonical = canonicalOrAbsolute(target);
        for (ModelSpec spec : PRESETS) {
            File presetDir = modelDir(context, spec);
            if (canonicalOrAbsolute(presetDir).equals(targetCanonical)) {
                return spec;
            }
        }
        return null;
    }

    static int presetOrder(Context context, File dir) {
        if (dir == null) return PRESETS.size();
        String targetCanonical = canonicalOrAbsolute(dir);
        for (int i = 0; i < PRESETS.size(); i++) {
            if (canonicalOrAbsolute(modelDir(context, PRESETS.get(i))).equals(targetCanonical)) {
                return i;
            }
        }
        return PRESETS.size();
    }

    static File modelsRoot(Context context) {
        return new File(context.getFilesDir(), "models");
    }

    static File modelDir(Context context, ModelSpec spec) {
        return new File(modelsRoot(context), spec.dirName);
    }

    static File stagingDir(Context context, ModelSpec spec) {
        return new File(modelsRoot(context), "." + spec.dirName + ".downloading");
    }

    static boolean isInstalled(Context context, ModelSpec spec) {
        return isModelDirValid(modelDir(context, spec));
    }

    static boolean hasPartialStaging(Context context, ModelSpec spec) {
        File dir = stagingDir(context, spec);
        if (!dir.isDirectory()) return false;
        File[] children = dir.listFiles();
        return children != null && children.length > 0;
    }

    /**
     * Checks whether a model directory contains an intact MNN-LLM layout
     * (config.json + at least one non-empty .mnn graph, without an incomplete marker).
     */
    static boolean isModelDirValid(File dir) {
        if (dir == null || !dir.isDirectory()) return false;
        if (new File(dir, MARKER_INCOMPLETE).exists()) return false;
        File config = new File(dir, "config.json");
        if (!config.isFile() || config.length() <= 16L) return false;
        return hasNonEmptyFileWithSuffix(dir, ".mnn", 1024L);
    }

    private static boolean hasNonEmptyFileWithSuffix(File dir, String suffix, long minBytes) {
        File[] files = dir.listFiles();
        if (files == null) return false;
        for (File f : files) {
            if (f.isFile() && f.getName().endsWith(suffix) && f.length() >= minBytes) {
                return true;
            }
            if (f.isDirectory() && hasNonEmptyFileWithSuffix(f, suffix, minBytes)) {
                return true;
            }
        }
        return false;
    }

    static long directorySizeBytes(File dir) {
        if (dir == null || !dir.exists()) return 0L;
        if (dir.isFile()) return dir.length();
        long sum = 0L;
        File[] children = dir.listFiles();
        if (children == null) return 0L;
        for (File child : children) {
            sum += directorySizeBytes(child);
        }
        return sum;
    }

    record ActiveSize(String path, long bytes) {
        static ActiveSize read(android.os.Bundle config) {
            if (config == null || !config.getBoolean(Config.KEY_MODEL_READY)
                    || Config.INFERENCE_BACKEND_MIMO.equals(config.getString(Config.KEY_INFERENCE_BACKEND))) return null;
            String path = config.getString(Config.KEY_MODEL_PATH, Config.DEFAULT_MODEL_PATH);
            if (path == null || Config.INFERENCE_BACKEND_MIMO.equals(path)) return null;
            return new ActiveSize(path, directorySizeBytes(new File(path)));
        }
    }

    static boolean deleteRecursively(File file) {
        if (file != null && java.nio.file.Files.isSymbolicLink(file.toPath())) return file.delete();
        if (file == null || !file.exists()) return true;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        return file.delete();
    }

    static long availableStorageBytes(Context context) {
        try {
            File base = context.getFilesDir();
            if (!base.exists()) base.mkdirs();
            StatFs stat = new StatFs(base.getAbsolutePath());
            return stat.getAvailableBytes();
        } catch (Throwable t) {
            return -1L;
        }
    }

    static boolean shouldDownloadFile(String relPath) {
        if (relPath == null || relPath.isEmpty()) return false;
        if (relPath.startsWith("/") || relPath.contains("\\") || relPath.contains("..")) return false;
        String lower = relPath.toLowerCase(Locale.ROOT);
        int slash = lower.lastIndexOf('/');
        String fileName = slash >= 0 ? lower.substring(slash + 1) : lower;
        if (fileName.isEmpty() || fileName.startsWith(".")) return false;
        if (fileName.equals("readme.md") || fileName.equals("license") || fileName.equals("license.txt")
                || fileName.equals("notice") || fileName.equals("configuration.json")) {
            return false;
        }
        if (fileName.endsWith(".md") || fileName.endsWith(".png") || fileName.endsWith(".jpg")
                || fileName.endsWith(".jpeg") || fileName.endsWith(".gif")
                || fileName.endsWith(".webp") || fileName.endsWith(".svg")) {
            return false;
        }
        return true;
    }

    static String sourceDisplayName(String source) {
        if (Config.DOWNLOAD_SOURCE_HF_MIRROR.equals(source)) {
            return "HF-Mirror";
        }
        if (Config.DOWNLOAD_SOURCE_HUGGINGFACE.equals(source)) {
            return "Hugging Face";
        }
        return "魔搭社区";
    }

    static String sourceDisplaySubtitle(String source) {
        if (Config.DOWNLOAD_SOURCE_HF_MIRROR.equals(source)) {
            return "Hugging Face 国内镜像节点";
        }
        if (Config.DOWNLOAD_SOURCE_HUGGINGFACE.equals(source)) {
            return "Hugging Face 官方直连（需良好国际网络）";
        }
        return "ModelScope 国内高速直连（推荐）";
    }

    static String modelScopeTreeUrl(ModelSpec spec) {
        return "https://www.modelscope.cn/api/v1/models/" + spec.modelScopeRepo
                + "/repo/files?Revision=" + (spec == RECOMMENDED ? MODELSCOPE_2B_REVISION : "master") + "&Recursive=true";
    }

    static String modelScopeFileUrl(ModelSpec spec, String relPath) {
        return "https://www.modelscope.cn/api/v1/models/" + spec.modelScopeRepo
                + "/repo?FilePath=" + urlEncodeQuery(relPath) + "&Revision=" + (spec == RECOMMENDED ? MODELSCOPE_2B_REVISION : "master");
    }

    static String huggingFaceTreeUrl(String source, ModelSpec spec, String subDir) {
        String host = Config.DOWNLOAD_SOURCE_HF_MIRROR.equals(source)
                ? "hf-mirror.com"
                : "huggingface.co";
        String base = "https://" + host + "/api/models/" + spec.huggingFaceRepo + "/tree/" + (spec == RECOMMENDED ? HF_2B_REVISION : "main");
        if (subDir == null || subDir.isEmpty()) {
            return base;
        }
        return base + "/" + encodePathSegments(subDir);
    }

    static String huggingFaceFileUrl(String source, ModelSpec spec, String relPath) {
        String host = Config.DOWNLOAD_SOURCE_HF_MIRROR.equals(source)
                ? "hf-mirror.com"
                : "huggingface.co";
        return "https://" + host + "/" + spec.huggingFaceRepo
                + "/resolve/" + (spec == RECOMMENDED ? HF_2B_REVISION : "main") + "/" + encodePathSegments(relPath);
    }

    static String formatBytes(long bytes) {
        if (bytes < 0L) return "未知";
        if (bytes < 1024L) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024.0) {
            return mb >= 100.0
                    ? String.format(Locale.US, "%.0f MB", mb)
                    : String.format(Locale.US, "%.1f MB", mb);
        }
        double gb = mb / 1024.0;
        return String.format(Locale.US, "%.2f GB", gb);
    }

    static String formatSpeed(long bytesPerSec) {
        if (bytesPerSec <= 0L) return "";
        if (bytesPerSec < 1024L * 1024L) {
            return String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0);
        }
        return String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0));
    }

    static String canonicalOrAbsolute(File file) {
        try {
            return file.getCanonicalPath();
        } catch (Throwable ignored) {
            return file.getAbsolutePath();
        }
    }

    private static String urlEncodeQuery(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            return value;
        }
    }

    private static String encodePathSegments(String path) {
        String[] parts = path.split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            sb.append(urlEncodeQuery(parts[i]));
        }
        return sb.toString();
    }
}
