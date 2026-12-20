package io.github.internetbugs.localainotif;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.provider.Settings;
import android.system.Os;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Thin Java face of jni/localai_llm_jni.cpp (MNN-LLM).
 *
 * All JNI calls execute on a dedicated single thread with bounded timeouts so a hung FastRPC
 * cDSP call or GPU driver ioctl never blocks Binder threads forever. Verified Hexagon NPUs
 * share timeout recovery in automatic and manual mode. Auto mode also retries transient
 * load/generate failures in place before falling back.
 */
public final class LlmEngine implements AutoCloseable, TextGenerator {
    private static final String TAG = "LocalAiNotif";

    /**
     * Minimum Hexagon architecture enabled automatically in "auto" mode.
     * v75 is also eligible through its HVX compatibility build.
     */
    static final int MIN_AUTO_HEXAGON_ARCH = Config.MIN_AUTO_HEXAGON_ARCH;

    static final long LOAD_TIMEOUT_MS = 45_000L;
    private static final long LOAD_WAIT_SLICE_MS = 1_000L;
    static final long GENERATE_TIMEOUT_MS = 25_000L;
    private static final long DESTROY_TIMEOUT_MS = 5_000L;

    private static final int MAX_HEXAGON_LOAD_ATTEMPTS = 3;
    private static final long[] HEXAGON_LOAD_RETRY_BACKOFF_MS = {250L, 600L};
    private static final long HEXAGON_REGEN_RETRY_DELAY_MS = 200L;

    private static final int MAX_ZERO_ARCH_PROBES = 4;
    private static final long ZERO_ARCH_PROBE_MIN_GAP_MS = 2_000L;
    private static final long ZERO_ARCH_THROTTLE_MS = 1_000L;

    private static final String PREF_TRIPPED_PREFIX = "tripped_backend_ver_";
    private static final String PREF_TRIPPED_REASON_PREFIX = "tripped_backend_reason_";
    private static final String PREF_HEXAGON_INVALID_OUTPUT_APK = "hexagon_invalid_output_apk";
    private static final String TRIPPED_REASON_INVALID_OUTPUT = "invalid_output";
    private static final String PREF_PROBE_CRASH_PREFIX = "probe_crash_";
    private static final String PREF_PROBE_OK_PREFIX = "probe_ok_";
    private static final String PREF_PROBE_TIMEOUT_PREFIX = "probe_timeout_";
    private static final String PREF_GEN_TIMEOUT_PREFIX = "gen_timeout_count_";
    private static final String PREF_HEXAGON_EVER_OK = "hexagon_ever_ok_ver";
    private static final String PREF_AUTO_NPU_COOLDOWN_UNTIL = "auto_npu_cooldown_until";
    private static final String PREF_AUTO_NPU_COOLDOWN_BOOT = "auto_npu_cooldown_boot";
    private static final String PREF_AUTO_NPU_RECOVERY_CYCLES = "auto_npu_recovery_cycles";
    private static final String PREF_AUTO_NPU_EXHAUSTED_BOOT = "auto_npu_exhausted_boot";
    private static final int MAX_PROBE_CRASHES = 2;
    private static final int MAX_CONSECUTIVE_GEN_TIMEOUTS = 2;
    private static final int MAX_AUTO_NPU_RECOVERY_CYCLES = 3;
    private static final long[] AUTO_NPU_COOLDOWN_MS = {60_000L, 180_000L, 600_000L, 900_000L};

    private static final ExecutorService NATIVE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "LocalAiNotif-mnn-native");
        t.setDaemon(true);
        return t;
    });

    private static volatile boolean sNativesLoaded;
    private static int sHexagonArch = -1;
    private static boolean sHtpOpsLoadFailed;
    private static boolean sHexagonArchSettledZero;
    private static int sZeroArchProbeCount;
    private static long sLastZeroArchProbeMs;
    private static long sLastCountedZeroArchProbeMs;
    private static volatile boolean sNativeWedged;
    private static volatile String sWedgedBackend = "";

    private final Context mContext;
    private final String mModelKey;
    private final byte[] mConfigPath;
    private final String[] mMnnBackends;
    private final String mConfiguredFromFile;
    private final File mCacheDir;
    private final boolean mNpuBody;
    private final boolean mAutoMode;
    private final boolean mTargetsHexagon;
    private volatile long mPtr;
    private volatile String mActiveBackend = "";
    private volatile boolean mDemotedFromHexagon;
    private boolean mHadPriorGenTimeout;
    private int mNextBackend;

    private LlmEngine(
            Context context,
            String modelKey,
            byte[] configPath,
            String[] backends,
            String configuredFromFile,
            File cacheDir,
            boolean npuBody,
            boolean autoMode,
            boolean targetsHexagon) {
        mContext = context != null ? context.getApplicationContext() : null;
        mModelKey = modelKey;
        mConfigPath = configPath;
        mMnnBackends = backends;
        mConfiguredFromFile = configuredFromFile;
        mCacheDir = cacheDir;
        mNpuBody = npuBody;
        mAutoMode = autoMode;
        mTargetsHexagon = targetsHexagon;
    }

    static LlmEngine create(Context context, String configPath) {
        return create(context, configPath, Config.BACKEND_AUTO);
    }

    /** Loads the model at configPath (MNN llm config.json). Returns null on failure. */
    static LlmEngine create(Context context, String configPath, String preferredBackend) {
        if (sNativeWedged) {
            DiagnosticLog.w(TAG, "Cannot create LlmEngine: native worker wedged on " + sWedgedBackend);
            return null;
        }
        File config = new File(configPath);
        loadNativeBridge();
        ModelCatalog.ModelSpec preset = context == null ? null : ModelCatalog.findByPath(context, config.getParent());
        String pref = Config.sanitizeMnnBackend(preferredBackend);
        boolean autoMode = Config.BACKEND_AUTO.equals(pref);
        boolean mayUseHexagon = isHexagonPreference(pref);
        String configuredFromFile = "auto";
        boolean npuBody = false;
        try {
            JSONObject settings = new JSONObject(new String(Files.readAllBytes(config.toPath()), StandardCharsets.UTF_8));
            configuredFromFile = settings.optString("backend_type", "auto");
            // Only probe graph identity for presets that carry a verified NPU graph identity;
            // isNpuBodyGraph() returns false for an empty identity, so skipping the probe for
            // npuGraphBytes <= 0 presets (0.8B) is data-driven and opens them automatically
            // once ModelCatalog records a verified graph.
            if (mayUseHexagon && (preset == null || preset.npuGraphBytes > 0L)
                    && !settings.has("base_dir") && "llm.mnn".equals(settings.optString("llm_model", "llm.mnn"))) {
                npuBody = ModelCatalog.isNpuBodyGraph(
                        preset == null ? ModelCatalog.RECOMMENDED : preset,
                        new File(config.getParentFile(), "llm.mnn"));
            }
        } catch (Exception e) {
            DiagnosticLog.w(TAG, "Cannot read model backend", e);
        }
        String effective;
        if (!autoMode) {
            effective = pref;
        } else if ((preset != null || npuBody) && "cpu".equals(configuredFromFile)) {
            // Upstream MNN preset configs ship "cpu" by default; auto mode upgrades them.
            effective = Config.BACKEND_AUTO;
        } else {
            effective = configuredFromFile;
        }

        boolean targetsHexagon = isHexagonPreference(effective);
        if (targetsHexagon && preset != null && !npuBody && !hasVerifiedMixedNpuPath(preset)) {
            // A mismatched graph must also stay out of subsequent NPU recovery attempts.
            DiagnosticLog.w(TAG, preset.npuGraphBytes > 0L
                    ? "Unrecognized NPU graph for " + preset.id + ", skipping the Hexagon body path"
                    : "该模型预设尚无已真机验证的 Hexagon NPU 图，跳过 Hexagon");
            targetsHexagon = false;
        }
        String[] backends = resolveBackendChain(context, effective, targetsHexagon, autoMode, preset);
        String absConfig = config.getAbsolutePath();
        String modelKey = Integer.toHexString(absConfig.hashCode());
        File cacheDir = context == null ? null : new File(context.getCacheDir(), "mnn/" + modelKey);
        LlmEngine engine = new LlmEngine(
                context, modelKey, utf8(configPath), backends, configuredFromFile, cacheDir, npuBody,
                autoMode, targetsHexagon);
        return engine.loadNextBackend() ? engine : null;
    }

    /**
     * Whether the preset has an on-device-verified Hexagon <em>mixed</em> inference path
     * (body graphs on the DSP with the remaining operators falling back to CPU per op), e.g. 0.8B.
     * Presets that carry a whole-graph body identity (2B) opt out here: their Hexagon eligibility
     * is decided solely by a matching npuBody graph probe.
     */
    private static boolean hasVerifiedMixedNpuPath(ModelCatalog.ModelSpec preset) {
        return preset.npuMixedVerified && preset.npuGraphBytes <= 0L;
    }

    static boolean isHexagonPreference(String backend) {
        return Config.BACKEND_AUTO.equals(backend) || Config.BACKEND_HEXAGON.equals(backend);
    }

    private static String[] resolveBackendChain(Context context, String effective,
            boolean targetsHexagon, boolean autoMode, ModelCatalog.ModelSpec preset) {
        boolean npuPreference = isHexagonPreference(effective);
        if (npuPreference) {
            int arch = detectHexagonArch(context, true);
            if (targetsHexagon && shouldAttemptHexagon(context, !autoMode, arch)
                    && prepareHexagonEnv(context)) {
                return new String[]{Config.BACKEND_HEXAGON, Config.BACKEND_CPU};
            }
            // Vulkan inference can starve SystemUI and SurfaceFlinger of GPU time. Use the
            // same CPU fallback while the NPU is cooling down or its driver is still starting.
            if (!autoMode || (isHexagonAutoVerified(arch) && hasHexagonSkel(context, arch))
                    || (arch == 0 && hasUsedHexagon(context))) {
                return new String[]{Config.BACKEND_CPU};
            }
        }
        if (Config.BACKEND_CPU.equals(effective) || (autoMode && preset != null && preset.preferCpu)) {
            return new String[]{Config.BACKEND_CPU};
        }
        if (npuPreference || Config.BACKEND_VULKAN.equals(effective) || "opencl".equals(effective)) {
            return isBackendTripped(context, Config.BACKEND_VULKAN)
                    ? new String[]{Config.BACKEND_CPU}
                    : new String[]{Config.BACKEND_VULKAN, Config.BACKEND_CPU};
        }
        return new String[]{"configured", Config.BACKEND_CPU};
    }

    private static boolean hasUsedHexagon(Context context) {
        return context != null && context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE)
                .getInt(PREF_HEXAGON_EVER_OK, 0) == Config.MODULE_VERSION_CODE;
    }

    private static boolean shouldAttemptHexagon(Context context, boolean forceHexagon, int arch) {
        if (!hasHexagonSkel(context, arch)) {
            return false;
        }
        if (!forceHexagon && !isHexagonAutoVerified(arch)) {
            DiagnosticLog.i(TAG, String.format(Locale.ROOT,
                    "Skipping unverified Hexagon v%02x in auto mode; select Hexagon NPU explicitly to test",
                    arch));
            return false;
        }
        long cooldownMs = hexagonCooldownMs(context, arch);
        if (cooldownMs != 0L) {
            if (cooldownMs > 0L) {
                DiagnosticLog.w(TAG, String.format(Locale.ROOT,
                        "Deferring Hexagon v%02x for %ds cooldown (%s); will auto-retry NPU",
                        arch, Math.max(1L, (cooldownMs + 999L) / 1000L),
                        getTrippedReason(context, Config.BACKEND_HEXAGON)));
            } else {
                DiagnosticLog.w(TAG, String.format(Locale.ROOT,
                        "Skipping Hexagon v%02x: circuit breaker tripped (%s)",
                        arch, getTrippedReason(context, Config.BACKEND_HEXAGON)));
            }
            return false;
        }
        return true;
    }

    static boolean canAttemptAutoHexagonNow(Context context) {
        if (context == null || sNativeWedged) return false;
        int arch = detectHexagonArch(context, true);
        if (!hasHexagonSkel(context, arch) || !isHexagonAutoVerified(arch)) {
            return false;
        }
        if (remainingAutoNpuCooldownMs(context) != 0L) {
            return false;
        }
        return prepareHexagonEnv(context);
    }

    static boolean hasQualifyingAutoNpu(Context context) {
        if (context == null) return false;
        int arch = detectHexagonArch(context);
        return hasHexagonSkel(context, arch) && isHexagonAutoVerified(arch);
    }

    static synchronized boolean isHexagonArchPending(Context context) {
        return context != null && !sHtpOpsLoadFailed && !sHexagonArchSettledZero && sHexagonArch <= 0;
    }

    boolean targetsHexagon() {
        return mTargetsHexagon;
    }

    boolean needsAutoNpuUpgrade(Context context) {
        if (!mTargetsHexagon || sNativeWedged) return false;
        String active = activeBackend();
        if (active.isEmpty() || Config.BACKEND_HEXAGON.equals(active)) {
            return false;
        }
        if (context == null) return false;
        int arch = detectHexagonArch(context);
        if (arch <= 0) {
            return isHexagonArchPending(context);
        }
        if (!hasHexagonSkel(context, arch) || !isHexagonAutoVerified(arch)) {
            return false;
        }
        return remainingAutoNpuCooldownMs(context) >= 0L;
    }

    boolean consumeDemotedFromHexagon() {
        if (!mDemotedFromHexagon) return false;
        mDemotedFromHexagon = false;
        return true;
    }

    private boolean shouldRetryHexagonLoadInPlace(String backend) {
        if (!Config.BACKEND_HEXAGON.equals(backend) || mContext == null) return false;
        int arch = detectHexagonArch(mContext);
        return mAutoMode && hasHexagonSkel(mContext, arch) && isHexagonAutoVerified(arch);
    }

    private boolean loadNextBackend() {
        while (mNextBackend < mMnnBackends.length && !sNativeWedged) {
            String backend = mMnnBackends[mNextBackend++];
            boolean isHexagon = Config.BACKEND_HEXAGON.equals(backend);
            boolean hardwareAccel = isHexagon || Config.BACKEND_VULKAN.equals(backend);
            boolean npuBody = mNpuBody && isHexagon;
            String probeKey = npuBody ? mModelKey + "_body" : mModelKey;
            int hexagonArch = isHexagon && mContext != null ? detectHexagonArch(mContext) : 0;
            boolean verifyProbeOutput = hexagonArch == Config.HEXAGON_ARCH_V75
                    || (npuBody && mContext != null && !isHexagonAutoVerified(hexagonArch));
            if (verifyProbeOutput) {
                // A same-version APK may contain a different DSP kernel.
                probeKey += "_output_v3_" + Integer.toHexString(mContext.getApplicationInfo().sourceDir.hashCode());
            }
            int maxAttempts = shouldRetryHexagonLoadInPlace(backend) ? MAX_HEXAGON_LOAD_ATTEMPTS : 1;

            for (int attempt = 0; attempt < maxAttempts && !sNativeWedged; attempt++) {
                if (hardwareAccel && mContext != null) {
                    boolean blocked = isHexagon
                            ? hexagonCooldownMs(mContext, hexagonArch) != 0L
                            : isBackendTripped(mContext, backend);
                    if (blocked) {
                        break;
                    }
                }
                if (attempt > 0) {
                    long delayMs = HEXAGON_LOAD_RETRY_BACKOFF_MS[
                            Math.min(attempt - 1, HEXAGON_LOAD_RETRY_BACKOFF_MS.length - 1)];
                    if (!sleepQuietly(delayMs)) {
                        return false;
                    }
                    if (isHexagon && mContext != null) {
                        prepareHexagonEnv(mContext);
                    }
                }
                boolean needsSmokeProbe = hardwareAccel
                        && (mContext == null || !hasPassedSmokeProbe(mContext, backend, probeKey));
                if (needsSmokeProbe && mContext != null && !beginProbeGuard(mContext, backend, probeKey)) {
                    DiagnosticLog.w(TAG, "Skipping MNN backend=" + backend + " after repeated native probe crashes");
                    break;
                }
                try {
                    JSONObject options = new JSONObject();
                    if (!"configured".equals(backend)) options.put("backend_type", backend);
                    if (npuBody) options.put("llm_model", "llm.mnn");
                    if (hardwareAccel) {
                        options.put("precision", "low").put("thread_num", 1);
                        if (mCacheDir != null) {
                            File dir = new File(mCacheDir, npuBody ? "hexagon-body" : backend);
                            if (dir.isDirectory() || dir.mkdirs()) {
                                options.put("tmp_path", dir.getAbsolutePath());
                            }
                        }
                    }
                    byte[] backendBytes = utf8(backend);
                    byte[] optionsBytes = utf8(options.toString());
                    long createStarted = SystemClock.elapsedRealtime();
                    long ptr = runNativeTimed(
                            () -> nativeCreate(mConfigPath, backendBytes, optionsBytes, npuBody),
                            LOAD_TIMEOUT_MS,
                            backend,
                            "create");
                    long createMs = SystemClock.elapsedRealtime() - createStarted;
                    if (ptr == 0L) {
                        if (needsSmokeProbe && mContext != null) {
                            clearProbeCrashCount(mContext, backend, probeKey);
                        }
                        if (attempt + 1 < maxAttempts) {
                            DiagnosticLog.w(TAG, "Hexagon NPU load failed (attempt " + (attempt + 1) + "/"
                                    + maxAttempts + "), retrying NPU");
                        } else {
                            DiagnosticLog.w(TAG, "Cannot load MNN backend=" + backend);
                        }
                        continue;
                    }
                    String probeTime = "skipped";
                    if (needsSmokeProbe) {
                        byte[] probePrompt = utf8(verifyProbeOutput
                                ? "What is 2 plus 3? Reply with just the digit 5.\n/no_think"
                                : "1\n/no_think");
                        int probeTokens = npuBody ? 2 : 1;
                        int maxTokens = verifyProbeOutput ? 12 : probeTokens;
                        long probeStarted = SystemClock.elapsedRealtime();
                        // First-ever probe of this backend+model: a cold Vulkan driver on a large
                        // model (4B) can exceed the steady-state 15s budget with shader compilation
                        // plus the probe token, and one miss used to trip the backend for all
                        // models. Give the initial probe the full load budget instead.
                        byte[] probeOut = runNativeTimed(
                                () -> nativeGenerate(ptr, utf8(""), probePrompt, maxTokens, 0),
                                LOAD_TIMEOUT_MS,
                                backend,
                                "smoke_probe",
                                probeKey);
                        probeTime = (SystemClock.elapsedRealtime() - probeStarted) + "ms";
                        boolean emptyProbe = probeOut == null || probeOut.length == 0;
                        boolean invalidOutput = verifyProbeOutput && !emptyProbe
                                && !"5".equals(new String(probeOut, StandardCharsets.UTF_8).strip());
                        if (emptyProbe || invalidOutput) {
                            if (mContext != null) {
                                clearProbeCrashCount(mContext, backend, probeKey);
                            }
                            destroyPtrQuietly(ptr, backend);
                            if (invalidOutput) {
                                tripBackend(mContext, backend, TRIPPED_REASON_INVALID_OUTPUT);
                                DiagnosticLog.w(TAG, "Hexagon NPU output check failed (" + probeTime
                                        + "); falling back");
                                break;
                            }
                            if (attempt + 1 < maxAttempts) {
                                DiagnosticLog.w(TAG, "Hexagon NPU smoke probe failed (attempt " + (attempt + 1) + "/"
                                        + maxAttempts + "), retrying NPU");
                            } else {
                                DiagnosticLog.w(TAG, "MNN smoke probe failed on backend=" + backend + ", falling back");
                            }
                            continue;
                        }
                        if (mContext != null) {
                            markSmokeProbePassed(mContext, backend, probeKey);
                        }
                    }
                    mPtr = ptr;
                    mActiveBackend = "configured".equals(backend) ? mConfiguredFromFile : backend;
                    // A successful reload does not prove that the timed-out generation works.
                    // Keep NPU strikes and recovery cycles until a real request succeeds.
                    mHadPriorGenTimeout = !isHexagon && getGenTimeoutCount(mContext, mActiveBackend) > 0;
                    String route = isHexagon ? (npuBody ? ", body=NPU" : ", body=hybrid") : "";
                    String retryNote = attempt > 0 ? " (recovered on attempt " + (attempt + 1) + ")" : "";
                    DiagnosticLog.i(TAG, "MNN backend=" + mActiveBackend + route + ", model loaded" + retryNote
                            + " (create=" + createMs + "ms, smoke_probe=" + probeTime + ")");
                    return true;
                } catch (NativeWedgedException wedged) {
                    return false;
                } catch (Exception | LinkageError | OutOfMemoryError e) {
                    if (needsSmokeProbe && mContext != null) {
                        clearProbeCrashCount(mContext, backend, probeKey);
                    }
                    if (attempt + 1 < maxAttempts) {
                        DiagnosticLog.w(TAG, "Hexagon NPU load threw (attempt " + (attempt + 1) + "/"
                                + maxAttempts + "), retrying NPU", e);
                    } else {
                        DiagnosticLog.w(TAG, "Cannot load MNN backend=" + backend, e);
                    }
                }
            }
        }
        return false;
    }

    private static boolean sleepQuietly(long delayMs) {
        if (delayMs <= 0L) return true;
        try {
            Thread.sleep(delayMs);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static synchronized void loadNativeBridge() {
        if (sNativesLoaded) return;
        System.loadLibrary("MNN");
        System.loadLibrary("localai_llm");
        sNativesLoaded = true;
    }

    static int detectHexagonArch(Context context) {
        return detectHexagonArch(context, false);
    }

    static synchronized int detectHexagonArch(Context context, boolean forceProbe) {
        if (sHexagonArch > 0) return sHexagonArch;
        if (context == null || sHtpOpsLoadFailed || sHexagonArchSettledZero) return 0;
        long now = SystemClock.elapsedRealtime();
        if (!forceProbe && sLastZeroArchProbeMs > 0L && (now - sLastZeroArchProbeMs) < ZERO_ARCH_THROTTLE_MS) {
            return 0;
        }
        try {
            loadNativeBridge();
            System.loadLibrary("MNN_htpops");
        } catch (UnsatisfiedLinkError | RuntimeException e) {
            DiagnosticLog.i(TAG, "Hexagon unavailable: " + e.getMessage());
            sHtpOpsLoadFailed = true;
            sHexagonArch = 0;
            return 0;
        }
        try {
            int arch = nativeHexagonArch();
            if (arch > 0) {
                sHexagonArch = arch;
                return arch;
            }
            sLastZeroArchProbeMs = now;
            if (sLastCountedZeroArchProbeMs == 0L
                    || (now - sLastCountedZeroArchProbeMs) >= ZERO_ARCH_PROBE_MIN_GAP_MS) {
                sLastCountedZeroArchProbeMs = now;
                sZeroArchProbeCount++;
                if (sZeroArchProbeCount >= MAX_ZERO_ARCH_PROBES) {
                    sHexagonArchSettledZero = true;
                    sHexagonArch = 0;
                }
            }
            return 0;
        } catch (UnsatisfiedLinkError | RuntimeException e) {
            DiagnosticLog.i(TAG, "Hexagon arch query failed: " + e.getMessage());
            sHexagonArchSettledZero = true;
            sHexagonArch = 0;
            return 0;
        }
    }

    static boolean hasHexagonSkel(Context context, int arch) {
        if (context == null || arch <= 0) return false;
        File dir = new File(context.getApplicationInfo().nativeLibraryDir);
        String skel = String.format(Locale.ROOT, "libMNN_htpops_skelV%02X.so", arch);
        return new File(dir, skel).isFile();
    }

    static boolean isHexagonAutoVerified(int arch) {
        return Config.isHexagonAutoVerified(arch);
    }

    private static synchronized boolean prepareHexagonEnv(Context context) {
        File dir = new File(context.getApplicationInfo().nativeLibraryDir);
        try {
            String path = dir.getAbsolutePath();
            for (String variable : new String[]{"DSP_LIBRARY_PATH", "ADSP_LIBRARY_PATH"}) {
                String previous = Os.getenv(variable);
                if (previous == null || previous.isEmpty()) {
                    previous = "/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp";
                }
                if (!previous.startsWith(path + ";") && !previous.equals(path)) {
                    Os.setenv(variable, path + ";" + previous, true);
                }
            }
            return true;
        } catch (android.system.ErrnoException e) {
            DiagnosticLog.i(TAG, "Hexagon env setup failed: " + e.getMessage());
            return false;
        }
    }

    private static int currentBootId(Context context) {
        if (context != null) {
            try {
                int bootCount = Settings.Global.getInt(
                        context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
                if (bootCount >= 0) return bootCount;
            } catch (Throwable ignored) {
            }
        }
        return (int) ((System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 10_000L);
    }

    private static boolean isAutoBackendConfigured(Context context) {
        if (context == null) return true;
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        String raw = prefs.getString(Config.KEY_MNN_BACKEND, Config.DEFAULT_MNN_BACKEND);
        return Config.BACKEND_AUTO.equals(Config.sanitizeMnnBackend(raw));
    }

    /**
     * Refreshes timed Hexagon cooldown state for qualified NPUs in either selection mode.
     * Returns {@code 0L} when Hexagon is ready to retry immediately, {@code > 0L} for remaining
     * cooldown milliseconds, or {@code -1L} after a failed output check or exhausted boot retries.
     */
    static long remainingAutoNpuCooldownMs(Context context) {
        if (context == null) return 0L;
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        if (prefs.getInt(PREF_TRIPPED_PREFIX + Config.BACKEND_HEXAGON, 0) != Config.MODULE_VERSION_CODE) {
            return 0L;
        }
        String reason = getTrippedReason(context, Config.BACKEND_HEXAGON);
        if (TRIPPED_REASON_INVALID_OUTPUT.equals(reason)) {
            return isBackendTripped(context, Config.BACKEND_HEXAGON) ? -1L : 0L;
        }
        int savedBoot = prefs.getInt(PREF_AUTO_NPU_COOLDOWN_BOOT, Integer.MIN_VALUE);
        // Older versions permanently tripped a manually selected NPU on its first create
        // timeout. Allow that legacy record to retry once, preserving hard crash bans.
        if (savedBoot == Integer.MIN_VALUE && (!"timeout".equals(reason) || !hasQualifyingAutoNpu(context))) {
            return -1L;
        }
        int bootId = currentBootId(context);
        if (savedBoot != bootId) {
            clearBackendTripAndStrikes(prefs, Config.BACKEND_HEXAGON, true);
            return 0L;
        }
        if (prefs.getInt(PREF_AUTO_NPU_EXHAUSTED_BOOT, Integer.MIN_VALUE) == bootId) {
            return -1L;
        }
        long until = prefs.getLong(PREF_AUTO_NPU_COOLDOWN_UNTIL, 0L);
        long now = SystemClock.elapsedRealtime();
        long maxCooldown = AUTO_NPU_COOLDOWN_MS[AUTO_NPU_COOLDOWN_MS.length - 1] + 5_000L;
        if (until <= 0L || now >= until || (until - now) > maxCooldown) {
            clearBackendTripAndStrikes(prefs, Config.BACKEND_HEXAGON, false);
            DiagnosticLog.i(TAG, "Hexagon NPU cooldown expired; re-enabling NPU for retry");
            return 0L;
        }
        return until - now;
    }

    private static long hexagonCooldownMs(Context context, int arch) {
        if (isHexagonAutoVerified(arch)) {
            return remainingAutoNpuCooldownMs(context);
        }
        return isBackendTripped(context, Config.BACKEND_HEXAGON) ? -1L : 0L;
    }

    static boolean isBackendTripped(Context context, String backend) {
        if (context == null || (!Config.BACKEND_HEXAGON.equals(backend)
                && !Config.BACKEND_VULKAN.equals(backend))) {
            return false;
        }
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        if (prefs.getInt(PREF_TRIPPED_PREFIX + backend, 0) != Config.MODULE_VERSION_CODE) {
            return false;
        }
        if (Config.BACKEND_HEXAGON.equals(backend)
                && TRIPPED_REASON_INVALID_OUTPUT.equals(prefs.getString(PREF_TRIPPED_REASON_PREFIX + backend, ""))) {
            return context.getApplicationInfo().sourceDir.equals(
                    prefs.getString(PREF_HEXAGON_INVALID_OUTPUT_APK, ""));
        }
        return true;
    }

    static boolean isBackendTrippedForPreference(Context context, String preferredBackend) {
        if (context == null) return false;
        String sanitized = Config.sanitizeMnnBackend(preferredBackend);
        if (Config.BACKEND_AUTO.equals(sanitized)) {
            return isBackendTripped(context, Config.BACKEND_HEXAGON)
                    || isBackendTripped(context, Config.BACKEND_VULKAN);
        }
        return isBackendTripped(context, sanitized);
    }

    private static String getTrippedReason(Context context, String backend) {
        if (context == null) return "";
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        return prefs.getString(PREF_TRIPPED_REASON_PREFIX + backend, "timeout");
    }

    static void tripBackend(Context context, String backend, String reason) {
        if (context == null || (!Config.BACKEND_HEXAGON.equals(backend)
                && !Config.BACKEND_VULKAN.equals(backend))) {
            return;
        }
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = prefs.edit()
                .putInt(PREF_TRIPPED_PREFIX + backend, Config.MODULE_VERSION_CODE)
                .putString(PREF_TRIPPED_REASON_PREFIX + backend, reason != null ? reason : "timeout");
        if (Config.BACKEND_HEXAGON.equals(backend)) {
            clearNpuCooldown(editor);
            if (TRIPPED_REASON_INVALID_OUTPUT.equals(reason)) {
                editor.putString(PREF_HEXAGON_INVALID_OUTPUT_APK, context.getApplicationInfo().sourceDir);
            }
        }
        editor.commit();
    }

    private static void tripAutoQualifyingHexagon(Context context, String reason) {
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        int bootId = currentBootId(context);
        int savedBoot = prefs.getInt(PREF_AUTO_NPU_COOLDOWN_BOOT, Integer.MIN_VALUE);
        int prevCycles = savedBoot == bootId ? prefs.getInt(PREF_AUTO_NPU_RECOVERY_CYCLES, 0) : 0;
        int nextCycle = prevCycles + 1;
        boolean everOk = hasUsedHexagon(context);
        String safeReason = reason != null ? reason : "timeout";

        SharedPreferences.Editor editor = prefs.edit();
        removeBackendStrikeKeys(prefs, editor, Config.BACKEND_HEXAGON);
        editor.putInt(PREF_TRIPPED_PREFIX + Config.BACKEND_HEXAGON, Config.MODULE_VERSION_CODE);
        editor.putString(PREF_TRIPPED_REASON_PREFIX + Config.BACKEND_HEXAGON, safeReason);
        editor.putInt(PREF_AUTO_NPU_COOLDOWN_BOOT, bootId);
        editor.putInt(PREF_AUTO_NPU_RECOVERY_CYCLES, nextCycle);

        int maxCycles = everOk ? AUTO_NPU_COOLDOWN_MS.length : MAX_AUTO_NPU_RECOVERY_CYCLES;
        if (nextCycle > maxCycles) {
            editor.putInt(PREF_AUTO_NPU_EXHAUSTED_BOOT, bootId);
            editor.remove(PREF_AUTO_NPU_COOLDOWN_UNTIL);
            editor.commit();
            DiagnosticLog.e(TAG, "Hexagon NPU failed across " + maxCycles
                    + " recovery cycles; pausing NPU until reboot or manual reset");
            return;
        }

        long cooldownMs = AUTO_NPU_COOLDOWN_MS[Math.min(nextCycle - 1, AUTO_NPU_COOLDOWN_MS.length - 1)];
        long until = SystemClock.elapsedRealtime() + cooldownMs;
        editor.putLong(PREF_AUTO_NPU_COOLDOWN_UNTIL, until);
        editor.remove(PREF_AUTO_NPU_EXHAUSTED_BOOT);
        editor.commit();
        DiagnosticLog.w(TAG, "Hexagon NPU entering temporary " + (cooldownMs / 1000L)
                + "s cooldown (cycle " + nextCycle + ", reason=" + safeReason
                + "); will auto-retry NPU");
    }

    private static void markHexagonHealthy(Context context) {
        if (context == null) return;
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        boolean dirty = prefs.getInt(PREF_HEXAGON_EVER_OK, 0) != Config.MODULE_VERSION_CODE
                || prefs.contains(PREF_TRIPPED_PREFIX + Config.BACKEND_HEXAGON)
                || prefs.contains(PREF_AUTO_NPU_COOLDOWN_UNTIL)
                || prefs.contains(PREF_AUTO_NPU_RECOVERY_CYCLES)
                || prefs.contains(PREF_AUTO_NPU_EXHAUSTED_BOOT)
                || prefs.contains(genTimeoutKey(Config.BACKEND_HEXAGON));
        if (!dirty) return;
        SharedPreferences.Editor editor = prefs.edit();
        editor.putInt(PREF_HEXAGON_EVER_OK, Config.MODULE_VERSION_CODE);
        editor.remove(PREF_TRIPPED_PREFIX + Config.BACKEND_HEXAGON);
        editor.remove(PREF_TRIPPED_REASON_PREFIX + Config.BACKEND_HEXAGON);
        editor.remove(PREF_HEXAGON_INVALID_OUTPUT_APK);
        clearNpuCooldown(editor);
        removeBackendStrikeKeys(prefs, editor, Config.BACKEND_HEXAGON);
        editor.commit();
    }

    private static void clearNpuCooldown(SharedPreferences.Editor editor) {
        editor.remove(PREF_AUTO_NPU_COOLDOWN_UNTIL);
        editor.remove(PREF_AUTO_NPU_COOLDOWN_BOOT);
        editor.remove(PREF_AUTO_NPU_RECOVERY_CYCLES);
        editor.remove(PREF_AUTO_NPU_EXHAUSTED_BOOT);
    }

    private static void clearBackendTripAndStrikes(
            SharedPreferences prefs, String backend, boolean resetAutoCycles) {
        SharedPreferences.Editor editor = prefs.edit();
        editor.remove(PREF_TRIPPED_PREFIX + backend);
        editor.remove(PREF_TRIPPED_REASON_PREFIX + backend);
        if (Config.BACKEND_HEXAGON.equals(backend)) {
            editor.remove(PREF_AUTO_NPU_COOLDOWN_UNTIL);
            editor.remove(PREF_AUTO_NPU_EXHAUSTED_BOOT);
            if (resetAutoCycles) {
                editor.remove(PREF_AUTO_NPU_COOLDOWN_BOOT);
                editor.remove(PREF_AUTO_NPU_RECOVERY_CYCLES);
            }
        }
        removeBackendStrikeKeys(prefs, editor, backend);
        editor.commit();
    }

    private static void removeBackendStrikeKeys(
            SharedPreferences prefs, SharedPreferences.Editor editor, String backend) {
        String genTimeoutPrefix = PREF_GEN_TIMEOUT_PREFIX + backend + "_";
        String crashPrefix = PREF_PROBE_CRASH_PREFIX + backend + "_";
        for (String key : prefs.getAll().keySet()) {
            if (key.startsWith(genTimeoutPrefix) || key.startsWith(crashPrefix)) {
                editor.remove(key);
            }
        }
    }

    static void onBackendPreferenceChanged(Context context, String newBackend) {
        if (context == null) return;
        String sanitized = Config.sanitizeMnnBackend(newBackend);
        String[] targets;
        if (Config.BACKEND_AUTO.equals(sanitized)) {
            targets = new String[]{Config.BACKEND_HEXAGON, Config.BACKEND_VULKAN};
        } else if (Config.BACKEND_HEXAGON.equals(sanitized) || Config.BACKEND_VULKAN.equals(sanitized)) {
            targets = new String[]{sanitized};
        } else {
            return;
        }
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = prefs.edit();
        for (String target : targets) {
            editor.remove(PREF_TRIPPED_PREFIX + target);
            editor.remove(PREF_TRIPPED_REASON_PREFIX + target);
            if (Config.BACKEND_HEXAGON.equals(target)) {
                clearNpuCooldown(editor);
            }
            String genTimeoutPrefix = PREF_GEN_TIMEOUT_PREFIX + target + "_";
            String crashPrefix = PREF_PROBE_CRASH_PREFIX + target + "_";
            String okPrefix = PREF_PROBE_OK_PREFIX + target + "_";
            for (String key : prefs.getAll().keySet()) {
                if (key.startsWith(genTimeoutPrefix)
                        || key.startsWith(crashPrefix)
                        || (!Config.BACKEND_AUTO.equals(sanitized) && key.startsWith(okPrefix))) {
                    editor.remove(key);
                }
            }
        }
        editor.commit();
    }

    static void clearAllTrippedBackends(Context context) {
        if (context == null) return;
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = prefs.edit();
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            String key = entry.getKey();
            if (key.startsWith(PREF_TRIPPED_PREFIX)
                    || key.startsWith(PREF_TRIPPED_REASON_PREFIX)
                    || key.startsWith(PREF_GEN_TIMEOUT_PREFIX)
                    || key.startsWith(PREF_PROBE_CRASH_PREFIX)
                    || key.startsWith(PREF_PROBE_OK_PREFIX)
                    || PREF_AUTO_NPU_COOLDOWN_UNTIL.equals(key)
                    || PREF_AUTO_NPU_COOLDOWN_BOOT.equals(key)
                    || PREF_AUTO_NPU_RECOVERY_CYCLES.equals(key)
                    || PREF_AUTO_NPU_EXHAUSTED_BOOT.equals(key)) {
                editor.remove(key);
            }
        }
        editor.commit();
    }

    static String resolveFallbackReason(Context context, String preferredBackend, String activeBackend) {
        return resolveFallbackReason(context, preferredBackend, activeBackend, true);
    }

    static String resolveFallbackReason(
            Context context, String preferredBackend, String activeBackend, boolean targetsHexagon) {
        if (context == null) return "";
        String pref = Config.sanitizeMnnBackend(preferredBackend);
        if (Config.BACKEND_CPU.equals(pref)) return "";

        boolean hasActive = activeBackend != null && !activeBackend.isEmpty();
        if (isHexagonPreference(pref) && !Config.BACKEND_HEXAGON.equals(activeBackend)) {
            int arch = detectHexagonArch(context);
            boolean hasSkel = hasHexagonSkel(context, arch);
            boolean autoVerified = hasSkel && isHexagonAutoVerified(arch);
            String archTag = arch > 0
                    ? String.format(Locale.ROOT, "Hexagon v%02x", arch)
                    : "Hexagon NPU";
            if (Config.BACKEND_HEXAGON.equals(pref) && !hasSkel) {
                return "当前设备不支持 Hexagon NPU";
            }
            if (isBackendTripped(context, Config.BACKEND_HEXAGON)
                    && TRIPPED_REASON_INVALID_OUTPUT.equals(getTrippedReason(context, Config.BACKEND_HEXAGON))) {
                return archTag + " 输出校验失败，已回退";
            }
            if (autoVerified && targetsHexagon) {
                long cooldownMs = remainingAutoNpuCooldownMs(context);
                if (cooldownMs < 0L) {
                    String why = getTrippedReason(context, Config.BACKEND_HEXAGON);
                    return "crash".equals(why) ? archTag + " 异常已熔断" : archTag + " 超时已熔断";
                }
                if (cooldownMs > 0L) {
                    return hasActive
                            ? archTag + " 暂不可用，自动重试中"
                            : archTag + " 临时冷却（稍后自动重试）";
                }
                if (hasActive) {
                    return archTag + " 暂不可用，自动重试中";
                }
            } else if (isBackendTripped(context, Config.BACKEND_HEXAGON)) {
                String why = getTrippedReason(context, Config.BACKEND_HEXAGON);
                return "crash".equals(why) ? archTag + " 异常已熔断" : archTag + " 超时已熔断";
            }
            if (Config.BACKEND_AUTO.equals(pref) && hasSkel && !isHexagonAutoVerified(arch)) {
                return archTag + " 未验证已跳过";
            }
            if (Config.BACKEND_HEXAGON.equals(pref) && hasActive) {
                return archTag + " 不可用";
            }
        }

        if (!Config.BACKEND_VULKAN.equals(activeBackend)
                && !Config.BACKEND_HEXAGON.equals(activeBackend)) {
            if (isBackendTripped(context, Config.BACKEND_VULKAN)) {
                String why = getTrippedReason(context, Config.BACKEND_VULKAN);
                return "crash".equals(why) ? "Vulkan GPU 异常已熔断" : "Vulkan GPU 超时已熔断";
            }
            if (Config.BACKEND_VULKAN.equals(pref) && Config.BACKEND_CPU.equals(activeBackend)) {
                return "Vulkan GPU 不可用";
            }
        }
        return "";
    }

    private static boolean hasPassedSmokeProbe(Context context, String backend, String modelKey) {
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        return prefs.getInt(PREF_PROBE_OK_PREFIX + backend + "_" + modelKey, 0)
                == Config.MODULE_VERSION_CODE;
    }

    private static boolean beginProbeGuard(Context context, String backend, String modelKey) {
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        String crashKey = PREF_PROBE_CRASH_PREFIX + backend + "_" + Config.MODULE_VERSION_CODE + "_" + modelKey;
        int prevCrashes = prefs.getInt(crashKey, 0);
        if (prevCrashes >= MAX_PROBE_CRASHES) {
            if (Config.BACKEND_HEXAGON.equals(backend)
                    && isAutoBackendConfigured(context)
                    && hasQualifyingAutoNpu(context)) {
                tripAutoQualifyingHexagon(context, "crash");
            } else {
                tripBackend(context, backend, "crash");
            }
            return false;
        }
        prefs.edit().putInt(crashKey, prevCrashes + 1).commit();
        return true;
    }

    private static void clearProbeCrashCount(Context context, String backend, String modelKey) {
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        String crashKey = PREF_PROBE_CRASH_PREFIX + backend + "_" + Config.MODULE_VERSION_CODE + "_" + modelKey;
        prefs.edit().remove(crashKey).commit();
    }

    private static void markSmokeProbePassed(Context context, String backend, String modelKey) {
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        String crashKey = PREF_PROBE_CRASH_PREFIX + backend + "_" + Config.MODULE_VERSION_CODE + "_" + modelKey;
        SharedPreferences.Editor editor = prefs.edit()
                .remove(crashKey)
                .remove(probeTimeoutKey(backend, modelKey))
                .putInt(PREF_PROBE_OK_PREFIX + backend + "_" + modelKey, Config.MODULE_VERSION_CODE);
        if (Config.BACKEND_HEXAGON.equals(backend)) {
            editor.putInt(PREF_HEXAGON_EVER_OK, Config.MODULE_VERSION_CODE);
        }
        editor.commit();
    }

    private static String genTimeoutKey(String backend) {
        return PREF_GEN_TIMEOUT_PREFIX + backend + "_" + Config.MODULE_VERSION_CODE;
    }

    static int getGenTimeoutCount(Context context, String backend) {
        if (context == null || backend == null || backend.isEmpty()) return 0;
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        return prefs.getInt(genTimeoutKey(backend), 0);
    }

    private static int incrementGenTimeoutCount(Context context, String backend) {
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        String key = genTimeoutKey(backend);
        int next = prefs.getInt(key, 0) + 1;
        prefs.edit().putInt(key, next).commit();
        return next;
    }

    private static String probeTimeoutKey(String backend, String modelKey) {
        return PREF_PROBE_TIMEOUT_PREFIX + backend + "_" + Config.MODULE_VERSION_CODE + "_" + modelKey;
    }

    private static int incrementProbeTimeoutCount(Context context, String backend, String modelKey) {
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        String key = probeTimeoutKey(backend, modelKey);
        int next = prefs.getInt(key, 0) + 1;
        prefs.edit().putInt(key, next).commit();
        return next;
    }

    static void clearGenTimeoutCount(Context context, String backend) {
        if (context == null || backend == null || backend.isEmpty()) return;
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit().remove(genTimeoutKey(backend)).commit();
    }

    static void recordNativeTimeout(Context context, String backend, String stage, String probeKey) {
        if (context == null || (!Config.BACKEND_HEXAGON.equals(backend)
                && !Config.BACKEND_VULKAN.equals(backend))) {
            // CPU is never blacklisted: restarting :inference reclaims the stuck thread and
            // subsequent inferences keep running on CPU normally.
            return;
        }
        if (Config.BACKEND_HEXAGON.equals(backend) && hasQualifyingAutoNpu(context)) {
            int strikes = incrementGenTimeoutCount(context, backend);
            if (strikes < MAX_CONSECUTIVE_GEN_TIMEOUTS) {
                DiagnosticLog.w(TAG, "Transient " + stage + " timeout (" + strikes + "/" + MAX_CONSECUTIVE_GEN_TIMEOUTS
                        + ") on hexagon; restarting to retry Hexagon NPU");
                return;
            }
            tripAutoQualifyingHexagon(context, "timeout");
            return;
        }
        if ("generate".equals(stage)) {
            int strikes = incrementGenTimeoutCount(context, backend);
            if (strikes < MAX_CONSECUTIVE_GEN_TIMEOUTS) {
                DiagnosticLog.w(TAG, "Transient generate timeout (" + strikes + "/" + MAX_CONSECUTIVE_GEN_TIMEOUTS
                        + ") on " + backend + "; restarting to retry before tripping circuit breaker");
                return;
            }
            DiagnosticLog.e(TAG, "Repeated generate timeouts (" + strikes + ") on " + backend
                    + "; tripping circuit breaker to fall back");
        }
        if ("smoke_probe".equals(stage) && probeKey != null) {
            // Per backend+model strikes, same policy as generate: one cold-driver miss must not
            // trip the backend for every model; only the second consecutive one falls back.
            int strikes = incrementProbeTimeoutCount(context, backend, probeKey);
            if (strikes < MAX_CONSECUTIVE_GEN_TIMEOUTS) {
                DiagnosticLog.w(TAG, "First smoke probe timeout (" + strikes + "/"
                        + MAX_CONSECUTIVE_GEN_TIMEOUTS + ") on " + backend + " for model " + probeKey
                        + "; restarting to retry this model before tripping the backend");
                return;
            }
            DiagnosticLog.e(TAG, "Repeated smoke probe timeouts (" + strikes + ") on " + backend
                    + " for model " + probeKey + "; tripping circuit breaker to fall back");
        }
        tripBackend(context, backend, "timeout");
    }

    static String buildDiagnosticsSummary(Context context) {
        StringBuilder sb = new StringBuilder();
        sb.append("native_wedged=").append(sNativeWedged);
        if (sNativeWedged && sWedgedBackend != null && !sWedgedBackend.isEmpty()) {
            sb.append(" (").append(sWedgedBackend).append(')');
        }
        sb.append('\n');
        int arch = context != null ? detectHexagonArch(context) : Math.max(0, sHexagonArch);
        boolean hasSkel = context != null && hasHexagonSkel(context, arch);
        sb.append("hexagon_arch=")
                .append(arch > 0 ? String.format(Locale.ROOT, "v%02x", arch) : "none")
                .append(", skel_present=").append(hasSkel)
                .append(", auto_verified=").append(isHexagonAutoVerified(arch))
                .append(", htp_ops_load_failed=").append(sHtpOpsLoadFailed)
                .append('\n');
        if (context != null) {
            try {
                SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
                boolean everOk = prefs.getInt(PREF_HEXAGON_EVER_OK, 0) == Config.MODULE_VERSION_CODE;
                boolean hexTripped = isBackendTripped(context, Config.BACKEND_HEXAGON);
                String hexTripReason = hexTripped ? getTrippedReason(context, Config.BACKEND_HEXAGON) : "";
                boolean vkTripped = isBackendTripped(context, Config.BACKEND_VULKAN);
                long cooldownMs = remainingAutoNpuCooldownMs(context);
                int cycles = prefs.getInt(PREF_AUTO_NPU_RECOVERY_CYCLES, 0);
                sb.append("hexagon_ever_ok=").append(everOk)
                        .append(", hexagon_tripped=").append(hexTripped);
                if (hexTripped) {
                    sb.append(" (reason=").append(hexTripReason).append(')');
                }
                sb.append(", auto_npu_cooldown=");
                if (cooldownMs < 0L) {
                    sb.append(TRIPPED_REASON_INVALID_OUTPUT.equals(hexTripReason)
                            ? "blocked_invalid_output" : "exhausted_this_boot");
                } else if (cooldownMs > 0L) {
                    sb.append((cooldownMs + 999L) / 1000L).append('s');
                } else {
                    sb.append("none");
                }
                sb.append(", recovery_cycles=").append(cycles)
                        .append(", gen_timeouts=").append(getGenTimeoutCount(context, Config.BACKEND_HEXAGON))
                        .append('\n');
                sb.append("vulkan_tripped=").append(vkTripped);
                if (vkTripped) {
                    sb.append(" (reason=").append(getTrippedReason(context, Config.BACKEND_VULKAN)).append(')');
                }
                sb.append(", gen_timeouts=").append(getGenTimeoutCount(context, Config.BACKEND_VULKAN))
                        .append('\n');
                StringBuilder crashes = new StringBuilder();
                String crashVerTag = "_" + Config.MODULE_VERSION_CODE + "_";
                for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
                    String key = entry.getKey();
                    if (key.startsWith(PREF_PROBE_CRASH_PREFIX) && key.contains(crashVerTag)) {
                        if (crashes.length() > 0) crashes.append(", ");
                        crashes.append(key).append('=').append(entry.getValue());
                    }
                }
                if (crashes.length() > 0) {
                    sb.append("probe_crashes=").append(crashes).append('\n');
                }
            } catch (Throwable t) {
                sb.append("backend_prefs_error=").append(t.getMessage()).append('\n');
            }
        }
        return sb.toString().trim();
    }

    static boolean isNativeWedged() {
        return sNativeWedged;
    }

    static String wedgedBackend() {
        return sWedgedBackend;
    }

    String activeBackend() {
        return mPtr != 0 && !sNativeWedged ? mActiveBackend : "";
    }

    public boolean isOpen() {
        return mPtr != 0 && !sNativeWedged;
    }

    /** Blocking generation. Returns "" on any internal failure (caller decides fallback). */
    @Override
    public synchronized String generate(String systemPrompt, String userPrompt, int maxNewTokens) {
        return generateJsonItems(systemPrompt, userPrompt, maxNewTokens, 0);
    }

    /**
     * Blocking generation for structured JSON item arrays ({@code {"items":[...]}}).
     * When {@code expectedJsonItems > 0}, native decoding halts immediately once the root JSON
     * object closes or {@code expectedJsonItems} item objects have finished and a trailing comma
     * starts an extra hallucinated item.
     */
    @Override
    public synchronized String generateJsonItems(String systemPrompt, String userPrompt, int maxNewTokens,
            int expectedJsonItems) {
        if (mPtr == 0 || sNativeWedged) return "";
        byte[] system = utf8(systemPrompt);
        byte[] user = utf8(userPrompt);
        boolean retriedHexagonInPlace = false;
        boolean startedOnHexagon = Config.BACKEND_HEXAGON.equals(mActiveBackend);
        do {
            long ptr = mPtr;
            String currentBackend = mActiveBackend;
            try {
                byte[] output = runNativeTimed(
                        () -> nativeGenerate(ptr, system, user, maxNewTokens, expectedJsonItems),
                        GENERATE_TIMEOUT_MS,
                        currentBackend,
                        "generate");
                if (output != null && output.length > 0) {
                    if (Config.BACKEND_HEXAGON.equals(currentBackend) && mContext != null) {
                        markHexagonHealthy(mContext);
                        mHadPriorGenTimeout = false;
                    } else if (mHadPriorGenTimeout && mContext != null) {
                        clearGenTimeoutCount(mContext, currentBackend);
                        mHadPriorGenTimeout = false;
                    }
                    if (startedOnHexagon && !Config.BACKEND_HEXAGON.equals(currentBackend)) {
                        mDemotedFromHexagon = true;
                    }
                    return new String(output, StandardCharsets.UTF_8);
                }
            } catch (NativeWedgedException wedged) {
                mPtr = 0;
                mActiveBackend = "";
                return "";
            } catch (Exception | LinkageError | OutOfMemoryError e) {
                DiagnosticLog.w(TAG, "MNN generation failed on " + currentBackend, e);
            }
            if (sNativeWedged) break;
            if (Config.BACKEND_HEXAGON.equals(currentBackend)
                    && !retriedHexagonInPlace
                    && mAutoMode
                    && mMnnBackends.length > 0
                    && Config.BACKEND_HEXAGON.equals(mMnnBackends[0])
                    && (mContext == null || shouldAttemptHexagon(mContext, false, detectHexagonArch(mContext)))) {
                retriedHexagonInPlace = true;
                DiagnosticLog.w(TAG, "Generation failed on hexagon; reloading Hexagon NPU to retry before falling back");
                close();
                if (!sleepQuietly(HEXAGON_REGEN_RETRY_DELAY_MS)) break;
                mNextBackend = 0;
                continue;
            }
            if (mNextBackend >= mMnnBackends.length) break;
            DiagnosticLog.w(TAG, "Generation failed on " + currentBackend + ", retrying next backend");
            close();
        } while (loadNextBackend());
        if (startedOnHexagon && mPtr != 0 && !Config.BACKEND_HEXAGON.equals(mActiveBackend)) {
            mDemotedFromHexagon = true;
        }
        return "";
    }

    @Override
    public synchronized void close() {
        long ptr = mPtr;
        String backend = mActiveBackend;
        mPtr = 0;
        mActiveBackend = "";
        if (ptr != 0 && !sNativeWedged) {
            destroyPtrQuietly(ptr, backend);
        }
    }

    private void destroyPtrQuietly(long ptr, String backend) {
        if (ptr == 0 || sNativeWedged) return;
        try {
            runNativeTimed(() -> {
                nativeDestroy(ptr);
                return Boolean.TRUE;
            }, DESTROY_TIMEOUT_MS, backend, "destroy");
        } catch (Throwable ignored) {
        }
    }

    private <T> T runNativeTimed(Callable<T> task, long timeoutMs, String backend, String stage)
            throws Exception {
        return runNativeTimed(task, timeoutMs, backend, stage, null);
    }

    private <T> T runNativeTimed(Callable<T> task, long timeoutMs, String backend, String stage,
            String probeKey) throws Exception {
        if (sNativeWedged) {
            throw new NativeWedgedException(sWedgedBackend);
        }
        Future<T> future = NATIVE_EXECUTOR.submit(task);
        try {
            if ("create".equals(stage) || "smoke_probe".equals(stage)) {
                return awaitNativeLoad(future, timeoutMs, backend, stage);
            }
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            sWedgedBackend = backend != null ? backend : "";
            sNativeWedged = true;
            future.cancel(true);
            DiagnosticLog.e(TAG, "MNN native " + stage + " timed out after " + timeoutMs
                    + "ms on backend=" + backend + "; marking native thread wedged");
            recordNativeTimeout(mContext, backend, stage, probeKey);
            throw new NativeWedgedException(backend);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException exec) {
            Throwable cause = exec.getCause();
            if (cause instanceof Exception ex) throw ex;
            if (cause instanceof Error err) throw err;
            throw new RuntimeException(cause);
        }
    }

    // HyperOS can freeze the entire process during preload. A single timed get then
    // expires on thaw, before the JNI worker has a chance to finish. Charge at most
    // one slice per wait, and keep waiting on the same task with a finite budget.
    private static <T> T awaitNativeLoad(Future<T> future, long timeoutMs, String backend, String stage)
            throws InterruptedException, ExecutionException, TimeoutException {
        long remainingMs = timeoutMs;
        while (remainingMs > LOAD_WAIT_SLICE_MS) {
            long startNs = System.nanoTime();
            try {
                return future.get(LOAD_WAIT_SLICE_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException elapsed) {
                remainingMs -= LOAD_WAIT_SLICE_MS;
                long gapMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs) - LOAD_WAIT_SLICE_MS;
                if (gapMs >= LOAD_WAIT_SLICE_MS) {
                    DiagnosticLog.i(TAG, "MNN " + stage + " watchdog resumed after " + gapMs
                            + "ms scheduling gap on backend=" + backend + ", remaining=" + remainingMs + "ms");
                }
            }
        }
        return future.get(remainingMs, TimeUnit.MILLISECONDS);
    }

    private static final class NativeWedgedException extends Exception {
        NativeWedgedException(String backend) {
            super("Native MNN worker wedged on " + backend);
        }
    }

    private static byte[] utf8(String text) {
        return (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
    }

    static String clip(String text, int limit) {
        if (text.length() <= limit) return text;
        int end = Math.max(0, limit);
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))
                && Character.isLowSurrogate(text.charAt(end))) end--;
        return text.substring(0, end);
    }

    private static native int nativeHexagonArch();

    private static native long nativeCreate(byte[] configPath, byte[] backend, byte[] options, boolean npuBody);

    private static native byte[] nativeGenerate(long ptr, byte[] systemPrompt, byte[] userPrompt,
            int maxNewTokens, int expectedJsonItems);

    private static native void nativeDestroy(long ptr);
}
