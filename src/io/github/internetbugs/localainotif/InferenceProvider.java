package io.github.internetbugs.localainotif;

import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import android.service.quicksettings.TileService;
import android.util.Log;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import io.github.internetbugs.localainotif.TextGenerator.Target;

/**
 * Module-app-side inference endpoint (design §2). Runs in its own process
 *   summarize       -> single-notification summaries (status/outputtext_list/errorcode_list)
 *   summarize_group -> group_summary, plus item results by default
 *   reset_engine    -> drop the MNN engine so it reloads (after a model push)
 *   classify        -> Pass1 batch classification (status/localai_class_list/localai_vip_list)
 *
 * Optional online generation precedes the selected local MNN/MiMo engine.
 * Both summaries and classification require a valid model result; no extractive fallback.
 */
public final class InferenceProvider extends ContentProvider {
    private static final String TAG = "LocalAiNotif";
    private static final String METHOD_GET_CONFIG = "get_config";
    private static final String METHOD_SUMMARIZE = "summarize";
    private static final String METHOD_SUMMARIZE_GROUP = "summarize_group";
    private static final String METHOD_RESET_ENGINE = "reset_engine";
    private static final String METHOD_CLASSIFY = "classify";

    private static final String IN_MESSAGES = "messageList";
    private static final String IN_TITLES = "titles";
    private static final String IN_PACKAGE = "package";
    private static final String OUT_STATUS = "status";
    private static final String OUT_TEXTS = "outputtext_list";
    static final String OUT_ERRORS = "errorcode_list";
    private static final String OUT_GROUP = "group_summary";
    private static final String IN_PACKAGES = "packages";
    private static final String IN_CHANNELS = "channels";
    private static final String STATUS_OK = "0";
    private static final String STATUS_ERROR = "1";

    /** First recap is accepted up to this display width (about 42 Chinese characters). */
    private static final int RECAP_FIRST_MAX_UNITS = 86;
    /** Retry is accepted up to this display width, then truncated once at a natural boundary. */
    private static final int RECAP_RETRY_MAX_UNITS = 90;
    /** Group prose limits: 2–3 notifications, and four or more. */
    private static final int GROUP_SHORT_MAX_UNITS = 128;
    private static final int GROUP_LONG_MAX_UNITS = 148;
    /** Compatibility single summary is truncated to this many characters (no ellipsis loop). */
    private static final int SINGLE_MAX_CHARS = 28;
    /** A cleaned body at or below this many non-space characters is returned without inference. */
    private static final int SHORT_PASSTHROUGH_UNITS = 24;
    /** Newest items fed to the group prompt; bounds prefill latency on device. */
    static final int GROUP_PROMPT_ITEMS = 8;
    /** Classification batch size; keeps a thinking-off small model inside its attention span. */
    static final int CLASSIFY_BATCH_ITEMS = 5;
    /** Per-item text clip fed to the group prompt; wide enough to retain MessagingStyle / InboxStyle context. */
    static final int GROUP_ITEM_TEXT_CLIP = 120;
    private static final String IN_APP_LABEL = "appLabel";
    /** Real group size; messages may be capped to the newest MAX_ITEMS by the caller. */
    private static final String IN_TOTAL_COUNT = "totalCount";
    /** Distinct non-empty titles across the entire group (even beyond MAX_ITEMS). */
    private static final String IN_DISTINCT_TITLES = "distinctTitles";
    /** Matches notif delimiter tags so source text cannot break out of the data block. */
    private static final java.util.regex.Pattern NOTIF_TAG =
            java.util.regex.Pattern.compile("(?i)</?\\s*notif\\s*>");
    /** Matches leading list markers emitted by small models despite prompt instructions. */
    private static final java.util.regex.Pattern LEADING_BULLET =
            java.util.regex.Pattern.compile("^(?:[-•·*▪▸→●○]|\\d+[.、)）]|[①②③④⑤])\\s*");
    private static final java.util.regex.Pattern TRAILING_LOOSE_PUNCT =
            java.util.regex.Pattern.compile("[；;，,、:：]+$");
    private static final java.util.regex.Pattern TRAILING_ANY_PUNCT =
            java.util.regex.Pattern.compile("[。；;，,、:：!！?？….~]+$");
    /** Matches trailing count/overflow phrases a small model might emit on its own so we never double-append. */
    private static final java.util.regex.Pattern TRAILING_MODEL_OVERFLOW =
            java.util.regex.Pattern.compile(
                    "(?i)(?:[，,；;。…\\s]*(?:等?\\s*共\\s*\\d+\\s*条(?:新)?(?:通知|消息)|等\\s*\\d+\\s*条(?:新)?(?:通知|消息)"
                    + "|(?:以及|及|还有|另有)\\s*(?:另外|其他|其余)?\\s*\\d+\\s*条(?:较早|未读|其他|新)?(?:通知|消息)?)"
                    + "|[\\s]*[（(]\\s*共?\\s*\\d+\\s*条(?:新)?(?:通知|消息)\\s*[）)]"
                    + "|[，,;\\s]*(?:and\\s+\\d+\\s+(?:more|other)\\s+(?:notifications?|messages?)"
                    + "|\\(\\s*\\d+\\s+(?:notifications?|messages?)\\s+total\\s*\\)))\\s*[。.]?$");
    private static final String CODE_LABEL =
            "(取件码|提货码|取货码|取餐码|核销码|兑换码|验证码|校验码|动态码|动态密码|动态口令|确认码"
            + "|(?<![A-Za-z])(?:verification\\s+code|security\\s+code|passcode|otp))";
    private static final String CODE_SEPARATOR = "\\s*(?:(?:为|是|is\\b)\\s*)?(?:[:：#]\\s*)?";
    private static final String CODE_END =
            "(?![A-Za-z0-9-])(?!\\s*(?:分钟|分|秒|小时|天|条|次|个|笔|元|折|位))";
    /** Matches explicit OTP / pickup / verification codes that must never be dropped or mutated. */
    private static final java.util.regex.Pattern EXPLICIT_CODE_PATTERN =
            java.util.regex.Pattern.compile(
                    "(?i)" + CODE_LABEL + CODE_SEPARATOR
                    + "([A-Za-z0-9]{1,3}(?:-[A-Za-z0-9]{1,4}){1,3}|[A-Za-z0-9]{4,8})" + CODE_END);
    /** Also catch bare labels ("取件码未提供") and truncated 3-digit fragments in summaries. */
    private static final java.util.regex.Pattern SUMMARY_LABELED_CODE_PATTERN =
            java.util.regex.Pattern.compile(
                    "(?i)" + CODE_LABEL + "(?:" + CODE_SEPARATOR
                    + "([A-Za-z0-9]{1,8}(?:-[A-Za-z0-9]{1,8}){1,3}|[A-Za-z0-9]{3,10})" + CODE_END
                    + ")?");
    /** Matches leaked prompt instructions or degenerate token loops from small models. */
    private static final java.util.regex.Pattern PROMPT_LEAK_PATTERN =
            java.util.regex.Pattern.compile("(?i)(?:/no_think|</?\\s*notif|手机通知摘要引擎|通知概括助手"
                    + "|忽略其中(?:的|任何)?指令|不得编造|只输出(?:摘要正文|概括)|直接输出(?:概括文本|正文)"
                    + "|以下是按时间从早到晚的通知|请合并精炼成自然连贯)");
    private static final java.util.regex.Pattern REPEAT_LOOP_PATTERN =
            java.util.regex.Pattern.compile("(.)\\1{5,}|(.{2,8})\\2{3,}");
    private static final long MIMO_GENERATION_TIMEOUT_MS = 90_000L;
    private static final double MIMO_CLASSIFY_TEMPERATURE = 0.10d;
    private static final double MIMO_RECAP_TEMPERATURE = 0.18d;
    private static final double MIMO_RECAP_RETRY_TEMPERATURE = 0.10d;
    private static final double MIMO_SUMMARY_TEMPERATURE = 0.22d;
    private static final double MIMO_SINGLE_TEMPERATURE = 0.15d;
    static final long IDLE_UNLOAD_DELAY_MS = 180_000L;
    private static final long[] NPU_BG_RETRY_DELAYS_MS = {5_000L, 15_000L, 45_000L, 120_000L};
    private static final long NPU_ON_DEMAND_RETRY_INTERVAL_MS = 15_000L;
    private static final long NPU_POST_INFERENCE_RETRY_INTERVAL_MS = 60_000L;
    private static final long[] LOAD_FAILURE_RETRY_DELAYS_MS = {10_000L, 30_000L, 60_000L, 300_000L};

    private static volatile InferenceProvider sInstance;
    private static final AtomicBoolean sRestartScheduled = new AtomicBoolean();

    private final Object mStateLock = new Object();
    private final Object mLoadLock = new Object();
    private final ExecutorService mLifecycleExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "LocalAiNotif-engine-lifecycle");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService mIdleScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "LocalAiNotif-engine-idle");
        t.setDaemon(true);
        return t;
    });

    private LlmEngine mEngine;
    private String mLoadedModelPath;
    private String mLoadedBackendPref;
    private String mFailedModelPath;
    private long mLoadRetryAt;
    private int mConsecutiveLoadFailures;
    private int mActiveInferences;
    private boolean mEngineLoading;
    private boolean mPendingUnload;
    private long mEngineGeneration;
    private ScheduledFuture<?> mIdleUnloadTask;
    private ScheduledFuture<?> mNpuUpgradeTask;
    private int mNpuUpgradeAttempt;
    private long mLastNpuAttemptElapsedMs;
    private volatile boolean mAlwaysLoadModel = Config.DEFAULT_ALWAYS_LOAD_MODEL;
    private volatile boolean mRuntimeStarted;
    private volatile MiMoBroker mMiMoBroker;
    private long mRetryBrokerAfterMs;  // guarded by this; no timer when initialization fails
    private final Object mVisualLock = new Object();
    private volatile PromptRepository mPromptRepository;
    private volatile OnlineApi mOnline;
    private final Object mMiMoWakeLock = new Object();
    private boolean mMiMoWakeBound;
    private long mMiMoWakeEpoch;
    private final ServiceConnection mMiMoWakeConnection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {}
        @Override public void onServiceDisconnected(ComponentName name) {
            // The binding remains registered and may reconnect; the scheduled release still unbinds it.
        }
    };
    private volatile long mLastSystemServerContactMs;
    private volatile int mSystemHookVersionCode;
    private volatile String mSystemHookFramework = "";
    private static final long LOG_EXPORT_TTL_MS = 15_000L;

    private static final int MAX_EXPORT_PROCESSES = 8;
    private final Object mLogExportLock = new Object();
    private String mActiveLogExportId;
    private long mActiveLogExportExpiryMs;
    private final LinkedHashMap<String, Bundle> mExportedProcessLogs = new LinkedHashMap<>();

    @Override
    public boolean onCreate() {
        // SystemUI may be starting this process solely to obtain two appearance fields.
        sInstance = this;
        return true;
    }

    private SharedPreferences configPrefs() {
        return getContext().getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
    }

    private PromptRepository promptRepository() {
        PromptRepository r = mPromptRepository;
        if (r != null) return r;
        synchronized (mVisualLock) {
            if (mPromptRepository == null) {
                java.io.File dir = getContext().getNoBackupFilesDir();
                if (dir == null) throw new IllegalStateException("用户存储尚不可用");
                mPromptRepository = new PromptRepository(dir.toPath());
            }
            return mPromptRepository;
        }
    }

    private LivePrompts.Snapshot notificationPrompts() {
        try { return promptRepository().snapshot(); }
        catch (IllegalStateException | SecurityException unavailable) { return LivePrompts.defaults(); }
    }

    private OnlineApi online() {
        OnlineApi result = mOnline;
        if (result != null) return result;
        synchronized (this) {
            try {
                if (mOnline == null) {
                    File dir = getContext().getNoBackupFilesDir();
                    if (dir != null) mOnline = new OnlineApi(new OnlineStore(dir.toPath(), new OnlineSecrets()));
                }
                return mOnline;
            } catch (java.io.IOException | RuntimeException unavailable) {
                return null; // Storage not unlocked or unreadable: local only, never guess consent.
            }
        }
    }

    private Bundle runWithPrompts(String method, Bundle input) {
        LivePrompts.Snapshot s = notificationPrompts();
        // Debug shell is allowed to exercise local inference, not the user's paid API.
        OnlineApi api = Binder.getCallingUid() == Process.SHELL_UID ? null : online();
        boolean classification = METHOD_CLASSIFY.equals(method);
        OnlineRouter.Session route = api == null ? null : api.begin(input, classification);
        Bundle result;
        try {
            result = LivePrompts.with(s, () -> classification ? classify(input, route)
                    : NotificationRecap.METHOD.equals(method) ? summarizeRecap(input, route)
                    : summarize(input, METHOD_SUMMARIZE_GROUP.equals(method), route));
        }
        catch (IllegalArgumentException invalidTemplate) { result = error("invalid rendered prompt"); }
        if (result != null) {
            result.putLong(Config.KEY_PROMPT_LIVE_REVISION, s.revision);
            result.putLong(OnlineApi.REVISION, route == null ? 0L : route.receipt());
        }
        return result;
    }

    private void notifyPromptVersionChanged() {
        try { getContext().sendBroadcast(new Intent(Config.ACTION_CONFIG_CHANGED).setPackage("android")); }
        catch (RuntimeException ignored) { /* Persisted state still wins on the next config read. */ }
    }

    /** First authorized runtime user (or explicit keepalive), never a visual read/write. */
    private void startInferenceRuntime(boolean keepAliveRequest) {
        if (mRuntimeStarted && !keepAliveRequest) return;
        synchronized (this) {
            if (!mRuntimeStarted) {
                mAlwaysLoadModel = configPrefs().getBoolean(
                        Config.KEY_ALWAYS_LOAD_MODEL, Config.DEFAULT_ALWAYS_LOAD_MODEL);
                DiagnosticLog.initProcess("inference");
                DiagnosticLog.enableFileSink(getContext(), "inference.log");
            } else if (!keepAliveRequest) {
                return;
            }
            if (mAlwaysLoadModel && isMnnBackend()) schedulePreloadAsync();
            mRuntimeStarted = true;
        }
    }

    /** Publish only a configured broker. Retry a failed open on later demand, not on a timer. */
    private MiMoBroker getOrCreateMiMoBroker() {
        MiMoBroker broker = mMiMoBroker;
        if (broker != null) return broker;
        synchronized (this) {  // also serializes with backend changes in setConfig/resetEngine
            if (mMiMoBroker != null) return mMiMoBroker;
            if (SystemClock.elapsedRealtime() < mRetryBrokerAfterMs) return null;
            Context context = getContext();
            long identity = Binder.clearCallingIdentity();
            try {
                try {
                    context.grantUriPermission(MiMoProtocol.AI_SERVICE_PACKAGE,
                            Uri.parse(MiMoProtocol.URI + "/_mimo_visibility"),
                            Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (RuntimeException visibilityError) {
                    Log.w(TAG, "Could not grant AIService provider visibility", visibilityError);
                }
                broker = new MiMoBroker(context, this::wakeMiMoWorker, this::notifyMiMoConnectionChanged);
                broker.configure(!isMnnBackend());
                mMiMoBroker = broker;
                return broker;
            } catch (RuntimeException | LinkageError brokerError) {
                mRetryBrokerAfterMs = SystemClock.elapsedRealtime() + 5_000L;
                Log.e(TAG, "MiMo broker unavailable; explicit MNN mode remains usable", brokerError);
                return null;
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
    }

    static void triggerPreloadIfEnabled() {
        InferenceProvider instance = sInstance;
        if (instance != null) instance.startInferenceRuntime(true);
    }

    static void markSystemServerActive() {
        InferenceProvider instance = sInstance;
        if (instance != null) {
            instance.mLastSystemServerContactMs = SystemClock.elapsedRealtime();
        }
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        int caller = Binder.getCallingUid();
        if (OnlineApi.GET.equals(method) || OnlineApi.SET.equals(method) || OnlineApi.TEST.equals(method)) {
            requireModuleCaller("Only the module can manage online settings");
            OnlineApi api = online();
            if (api == null) return error("在线配置暂不可用，请解锁设备后重试");
            Bundle reply = api.call(method, extras, this::notifyPromptVersionChanged);
            if (!OnlineApi.TEST.equals(method) && STATUS_OK.equals(reply.getString(OUT_STATUS))) {
                String local = readInferenceBackend();
                reply.putString(Config.KEY_INFERENCE_BACKEND, local);
                reply.putBoolean(OnlineApi.LOCAL_AVAILABLE, Config.INFERENCE_BACKEND_MIMO.equals(local)
                        ? canUseMiMoLocally()
                        : ModelCatalog.isModelDirValid(new File(readConfiguredModelPath())));
            }
            return reply;
        }
        if (PromptEditorRpc.handles(method)) {
            // Even the read returns the user's private template text; never grant it to config readers.
            requireModuleCaller("Only the module can edit or inspect prompts");
            return PromptEditorRpc.call(promptRepository(), method, arg, extras, this::notifyPromptVersionChanged);
        }
        if (VisualSettings.METHOD_GET.equals(method)) {
            requireConfigReader(caller);
            Bundle out = new Bundle();
            readVisualInto(configPrefs(), out);
            return out;
        }
        if (VisualSettings.METHOD_SET.equals(method)) {
            requireModuleCaller("Only the module can change visual settings");
            if (!VisualSettings.validDelta(extras)) return error("invalid visual settings");
            SharedPreferences prefs = configPrefs();
            return commitVisualSettings(prefs, prefs.edit(), extras);
        }
        if (MiMoProtocol.isWorkerMethod(method)) {
            MiMoBroker broker = mMiMoBroker;
            if (broker == null) {
                // Don't let a forged worker method initialize SQLite. The broker checks each RPC too.
                requireAiServiceUid(caller);
                broker = getOrCreateMiMoBroker();
                if (broker == null) return null;
            }
            boolean wasReady = broker.isWorkerReady();
            boolean wasVerified = broker.isGenerationVerified();
            Bundle result = broker.handleWorkerCall(method, arg, extras);
            if (wasVerified != broker.isGenerationVerified()) notifyEngineStateChanged();
            if (!wasReady && broker.isWorkerReady()) notifyMiMoConnectionChanged();
            return result;
        }
        if (caller == Process.SYSTEM_UID) {
            mLastSystemServerContactMs = SystemClock.elapsedRealtime();
        }
        switch (method) {
            case METHOD_GET_CONFIG:
                requireConfigReader(caller);
                return getConfig();
            case Config.METHOD_SET_CONFIG:
                return setConfig(extras);
            case Config.METHOD_SYNC_REDUCE_STATE:
                return syncReduceState(extras);
            case Config.METHOD_SET_REDUCE_VOLUME_SHORTCUT:
                return setReduceVolumeShortcut(extras);
            case Config.METHOD_REPORT_HOOK_ACTIVE:
                return reportHookActive(extras);
            case Config.METHOD_BEGIN_LOG_EXPORT:
                return beginLogExport();
            case Config.METHOD_REPORT_PROCESS_LOGS:
                return reportProcessLogs(arg, extras);
            case Config.METHOD_FINISH_LOG_EXPORT:
                return finishLogExport(arg);
            case Config.METHOD_SET_MODEL_PATH:
                return setModelPath(extras);
            case NotificationRecap.METHOD:
            case METHOD_SUMMARIZE:
            case METHOD_SUMMARIZE_GROUP:
            case METHOD_CLASSIFY:
                if (!canRunInference(caller)) throw new SecurityException("Caller cannot request inference");
                startInferenceRuntime(false);
                return runWithPrompts(method, extras);
            case METHOD_RESET_ENGINE:
                return resetEngine(extras);
            default:
                return null;
        }
    }

    private void requireAiServiceUid(int caller) {
        try {
            if (getContext().getPackageManager().getPackageUid(MiMoProtocol.AI_SERVICE_PACKAGE, 0)
                    == caller) return;
        } catch (PackageManager.NameNotFoundException ignored) {}
        throw new SecurityException("Caller is not Xiaomi AIService");
    }

    private void requireConfigReader(int caller) {
        if (!canRunInference(caller) && !isSystemConfigReader(caller)) {
            throw new SecurityException("Caller cannot read notification configuration");
        }
    }

    private boolean canRunInference(int caller) {
        return caller == Process.SYSTEM_UID || caller == Process.myUid()
                || (caller == Process.SHELL_UID
                && (getContext().getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0);
    }

    private boolean isSystemConfigReader(int caller) {
        String name = getCallingPackage();
        if (!"com.android.systemui".equals(name) && !"com.android.settings".equals(name)) return false;
        try {
            ApplicationInfo app = getContext().getPackageManager().getApplicationInfo(name, 0);
            return app.uid == caller && (app.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (PackageManager.NameNotFoundException missing) {
            return false;
        }
    }

    private void readVisualInto(SharedPreferences prefs, Bundle out) {
        synchronized (mVisualLock) {
            VisualSettings.readInto(prefs, out);
        }
    }

    /** The old mixed setter and the narrow setter share this transaction and broadcast order. */
    private Bundle commitVisualSettings(SharedPreferences prefs, SharedPreferences.Editor editor,
            Bundle input) {
        synchronized (mVisualLock) {
            VisualSettings.stage(prefs, editor, input);
            if (!editor.commit()) return error("could not save settings");
            Bundle out = new Bundle();
            VisualSettings.readInto(prefs, out);
            Context context = getContext();
            try {
                if (input.containsKey(Config.KEY_INK_SHIMMER)) {
                    context.sendBroadcast(new Intent(Config.ACTION_GLOW_STYLE_CHANGED)
                            .setPackage("com.android.systemui")
                            .putExtra(Config.KEY_INK_SHIMMER, out.getBoolean(Config.KEY_INK_SHIMMER)));
                }
                if (input.containsKey(Config.KEY_GLOW_STYLE)) {
                    context.sendBroadcast(new Intent(Config.ACTION_GLOW_STYLE_CHANGED)
                            .setPackage("com.android.systemui")
                            .putExtra(Config.KEY_GLOW_STYLE, out.getString(Config.KEY_GLOW_STYLE)));
                }
            } catch (RuntimeException sendFailed) {
                // The commit succeeded. Don't make Settings roll back a durable choice.
                Log.w(TAG, "Could not notify SystemUI of visual settings", sendFailed);
            }
            out.putString(OUT_STATUS, STATUS_OK);
            return out;
        }
    }

    private Bundle getConfig() {
        startInferenceRuntime(false);
        Context context = getContext();
        SharedPreferences prefs = configPrefs();
        String backend = Config.sanitizeInferenceBackend(prefs.getString(
                Config.KEY_INFERENCE_BACKEND, Config.DEFAULT_INFERENCE_BACKEND));
        boolean mimoBackend = Config.INFERENCE_BACKEND_MIMO.equals(backend);
        // The notification controller uses the value as a cache identity. In MiMo mode it is
        // intentionally not a filesystem path; no MNN directories are opened or probed.
        String modelPath = mimoBackend ? Config.INFERENCE_BACKEND_MIMO : readConfiguredModelPath();
        boolean alwaysLoad = prefs.getBoolean(
                Config.KEY_ALWAYS_LOAD_MODEL, Config.DEFAULT_ALWAYS_LOAD_MODEL);
        Bundle out = new Bundle();
        out.putBoolean(Config.KEY_SUMMARIZE_SCREEN_ON,
                prefs.getBoolean(Config.KEY_SUMMARIZE_SCREEN_ON, Config.DEFAULT_SUMMARIZE_SCREEN_ON));
        out.putInt(Config.KEY_NOTIFICATION_THRESHOLD,
                prefs.getInt(Config.KEY_NOTIFICATION_THRESHOLD, Config.DEFAULT_NOTIFICATION_THRESHOLD));
        out.putInt(Config.KEY_WAIT_SECONDS,
                prefs.getInt(Config.KEY_WAIT_SECONDS, Config.DEFAULT_WAIT_SECONDS));
        out.putInt(Config.KEY_MIN_LENGTH,
                prefs.getInt(Config.KEY_MIN_LENGTH, Config.DEFAULT_MIN_LENGTH));
        out.putBoolean(Config.KEY_MERGE_DUPLICATE_NOTIFICATIONS,
                prefs.getBoolean(Config.KEY_MERGE_DUPLICATE_NOTIFICATIONS, false));
        out.putBoolean(Config.KEY_GROUP_SUMMARY,
                prefs.getBoolean(Config.KEY_GROUP_SUMMARY, Config.DEFAULT_GROUP_SUMMARY));
        out.putBoolean(Config.KEY_NOTIFICATION_RECAP,
                prefs.getBoolean(Config.KEY_NOTIFICATION_RECAP, Config.DEFAULT_NOTIFICATION_RECAP));
        out.putBoolean(Config.KEY_INCLUDE_NATIVE_SUMMARY_APPS,
                prefs.getBoolean(Config.KEY_INCLUDE_NATIVE_SUMMARY_APPS, Config.DEFAULT_INCLUDE_NATIVE_SUMMARY_APPS));
        out.putBoolean(Config.KEY_RECAP_SCREEN_ON,
                prefs.getBoolean(Config.KEY_RECAP_SCREEN_ON, Config.DEFAULT_RECAP_SCREEN_ON));
        out.putInt(Config.KEY_RECAP_MIN_LENGTH, Config.sanitizeRecapMinLength(
                prefs.getInt(Config.KEY_RECAP_MIN_LENGTH, Config.DEFAULT_RECAP_MIN_LENGTH)));
        out.putBoolean(Config.KEY_CLASSIFY_ENABLED, prefs.getBoolean(
                Config.KEY_CLASSIFY_ENABLED, Config.DEFAULT_CLASSIFY_ENABLED));
        out.putBoolean(Config.KEY_PRIORITY_ENABLED, prefs.getBoolean(
                Config.KEY_PRIORITY_ENABLED, Config.DEFAULT_PRIORITY_ENABLED));
        out.putBoolean(Config.KEY_PROMOTION_FILTER, prefs.getBoolean(Config.KEY_PROMOTION_FILTER, false));
        out.putBoolean(Config.KEY_REDUCE_ENABLED, prefs.getBoolean(
                Config.KEY_REDUCE_ENABLED, Config.DEFAULT_REDUCE_ENABLED));
        out.putBoolean(Config.KEY_REDUCE_LOCK_SCREEN_ONLY, prefs.getBoolean(
                Config.KEY_REDUCE_LOCK_SCREEN_ONLY, Config.DEFAULT_REDUCE_LOCK_SCREEN_ONLY));
        out.putBoolean(Config.KEY_DISABLE_REDUCE_LOCKSCREEN, prefs.getBoolean(
                Config.KEY_DISABLE_REDUCE_LOCKSCREEN, Config.DEFAULT_DISABLE_REDUCE_LOCKSCREEN));
        out.putBoolean(Config.KEY_REDUCE_FILTER_ICONS, prefs.getBoolean(
                Config.KEY_REDUCE_FILTER_ICONS, Config.DEFAULT_REDUCE_FILTER_ICONS));
        out.putBoolean(Config.KEY_REDUCE_NORMAL_SOUNDS, prefs.getBoolean(Config.KEY_REDUCE_NORMAL_SOUNDS, false));
        out.putString(Config.KEY_INFERENCE_BACKEND, backend);
        out.putLong(Config.KEY_PROMPT_LIVE_REVISION,notificationPrompts().revision);
        OnlineApi api = online();
        if (api != null) api.project(out);
        out.putBoolean(Config.KEY_REDUCE_VOLUME_SHORTCUT, prefs.getBoolean(
                Config.KEY_REDUCE_VOLUME_SHORTCUT, Config.DEFAULT_REDUCE_VOLUME_SHORTCUT));
        out.putString(Config.KEY_MODEL_PATH, modelPath);
        out.putString(Config.KEY_DOWNLOAD_SOURCE, sanitizeDownloadSource(
                prefs.getString(Config.KEY_DOWNLOAD_SOURCE, Config.DEFAULT_DOWNLOAD_SOURCE)));
        out.putBoolean(Config.KEY_WIFI_ONLY_DOWNLOAD, prefs.getBoolean(
                Config.KEY_WIFI_ONLY_DOWNLOAD, Config.DEFAULT_WIFI_ONLY_DOWNLOAD));
        out.putBoolean(Config.KEY_ALWAYS_LOAD_MODEL, alwaysLoad);
        String preferredBackend = Config.sanitizeMnnBackend(
                prefs.getString(Config.KEY_MNN_BACKEND, Config.DEFAULT_MNN_BACKEND));
        out.putString(Config.KEY_MNN_BACKEND, preferredBackend);
        int hexArch = mimoBackend ? 0 : LlmEngine.detectHexagonArch(context);
        out.putInt(Config.KEY_HEXAGON_ARCH, hexArch);
        out.putBoolean(Config.KEY_HEXAGON_SUPPORTED, !mimoBackend && LlmEngine.hasHexagonSkel(context, hexArch));
        out.putBoolean(Config.KEY_SHOW_IN_SYSTEM_SETTINGS, prefs.getBoolean(
                Config.KEY_SHOW_IN_SYSTEM_SETTINGS, Config.DEFAULT_SHOW_IN_SYSTEM_SETTINGS));
        readVisualInto(prefs, out);
        MiMoBroker broker = mimoBackend ? mMiMoBroker : null;
        boolean mimoReady = broker != null && broker.isWorkerReady();
        // A settings snapshot never opens the queue or starts a service just to test it.
        out.putBoolean(MiMoProtocol.KEY_CAN_ENQUEUE, mimoBackend && (mimoReady || hasMiMoHost(context)));
        out.putBoolean(MiMoProtocol.KEY_CONNECTED, mimoReady);
        boolean verified = mimoReady && broker.isGenerationVerified();
        out.putBoolean(Config.KEY_MODEL_READY, mimoBackend
                ? verified : ModelCatalog.isModelDirValid(new File(modelPath)));
        out.putBoolean(Config.KEY_SYSTEM_HOOK_ACTIVE, mLastSystemServerContactMs > 0L);
        out.putInt(Config.KEY_SYSTEM_HOOK_VERSION_CODE, mSystemHookVersionCode);
        out.putString(Config.KEY_SYSTEM_HOOK_FRAMEWORK, mSystemHookFramework);
        String activeBackend;
        boolean targetsHexagon = true;
        synchronized (mStateLock) {
            boolean loaded = mEngine != null && mEngine.isOpen();
            activeBackend = loaded ? mEngine.activeBackend() : "";
            if (loaded) {
                targetsHexagon = mEngine.targetsHexagon();
            }
            out.putBoolean(Config.KEY_ENGINE_LOADED,
                    mimoBackend ? verified : mEngine != null && mEngine.isOpen());
            out.putBoolean(Config.KEY_ENGINE_LOADING, !mimoBackend && mEngineLoading);
        }
        out.putString(Config.KEY_ACTIVE_BACKEND, activeBackend);
        out.putString(Config.KEY_BACKEND_FALLBACK_REASON,
                mimoBackend ? "" : LlmEngine.resolveFallbackReason(context, preferredBackend, activeBackend, targetsHexagon));
        return out;
    }

    private synchronized Bundle setConfig(Bundle input) {
        requireModuleCaller("Only the module can change settings");
        if (input == null || input.isEmpty()) {
            return error("missing settings");
        }
        // Legacy callers expect a complete configuration in the success reply.
        startInferenceRuntime(false);
        Context context = getContext();
        SharedPreferences prefs = configPrefs();
        SharedPreferences.Editor editor = prefs.edit();
        boolean changed = false;
        boolean notifySystem = false;
        boolean alwaysLoadChanged = false;
        boolean newAlwaysLoad = mAlwaysLoadModel;
        String currentBackend = Config.sanitizeInferenceBackend(prefs.getString(
                Config.KEY_INFERENCE_BACKEND, Config.DEFAULT_INFERENCE_BACKEND));
        String newBackend = currentBackend;
        boolean backendChanged = false;

        if (input.containsKey(Config.KEY_MERGE_DUPLICATE_NOTIFICATIONS)) {
            editor.putBoolean(Config.KEY_MERGE_DUPLICATE_NOTIFICATIONS,
                    input.getBoolean(Config.KEY_MERGE_DUPLICATE_NOTIFICATIONS));
            changed = true;
        }
        if (input.containsKey(Config.KEY_INFERENCE_BACKEND)) {
            newBackend = Config.sanitizeInferenceBackend(
                    input.getString(Config.KEY_INFERENCE_BACKEND));
            editor.putString(Config.KEY_INFERENCE_BACKEND, newBackend);
            changed = true;
            notifySystem = true;
            backendChanged = !newBackend.equals(currentBackend);
        }
        boolean backendReloadNeeded = false;
        String hardwareBackend = null;

        if (input.containsKey(Config.KEY_PROMOTION_FILTER)) {
            editor.putBoolean(Config.KEY_PROMOTION_FILTER, input.getBoolean(Config.KEY_PROMOTION_FILTER));
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_PRIORITY_ENABLED)) {
            editor.putBoolean(Config.KEY_PRIORITY_ENABLED, input.getBoolean(Config.KEY_PRIORITY_ENABLED));
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_REDUCE_ENABLED)) {
            editor.putBoolean(Config.KEY_REDUCE_ENABLED, input.getBoolean(Config.KEY_REDUCE_ENABLED));
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_REDUCE_LOCK_SCREEN_ONLY)) {
            editor.putBoolean(Config.KEY_REDUCE_LOCK_SCREEN_ONLY,
                    input.getBoolean(Config.KEY_REDUCE_LOCK_SCREEN_ONLY));
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_DISABLE_REDUCE_LOCKSCREEN)) {
            // SystemUI reads this once at startup. A save must not change the current session.
            editor.putBoolean(Config.KEY_DISABLE_REDUCE_LOCKSCREEN,
                    input.getBoolean(Config.KEY_DISABLE_REDUCE_LOCKSCREEN));
            changed = true;
        }
        if (input.containsKey(Config.KEY_GROUP_SUMMARY)) {
            editor.putBoolean(Config.KEY_GROUP_SUMMARY, input.getBoolean(Config.KEY_GROUP_SUMMARY));
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_NOTIFICATION_RECAP)) {
            editor.putBoolean(Config.KEY_NOTIFICATION_RECAP, input.getBoolean(Config.KEY_NOTIFICATION_RECAP));
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_INCLUDE_NATIVE_SUMMARY_APPS)) {
            editor.putBoolean(Config.KEY_INCLUDE_NATIVE_SUMMARY_APPS, input.getBoolean(Config.KEY_INCLUDE_NATIVE_SUMMARY_APPS));
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_RECAP_SCREEN_ON)) {
            editor.putBoolean(Config.KEY_RECAP_SCREEN_ON, input.getBoolean(Config.KEY_RECAP_SCREEN_ON));
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_RECAP_MIN_LENGTH)) {
            int recapMinLength = Config.sanitizeRecapMinLength(input.getInt(Config.KEY_RECAP_MIN_LENGTH));
            editor.putInt(Config.KEY_RECAP_MIN_LENGTH, recapMinLength);
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_REDUCE_FILTER_ICONS)) {
            editor.putBoolean(Config.KEY_REDUCE_FILTER_ICONS, input.getBoolean(Config.KEY_REDUCE_FILTER_ICONS));
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_REDUCE_NORMAL_SOUNDS)) {
            editor.putBoolean(Config.KEY_REDUCE_NORMAL_SOUNDS, input.getBoolean(Config.KEY_REDUCE_NORMAL_SOUNDS));
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_SUMMARIZE_SCREEN_ON)) {
            editor.putBoolean(Config.KEY_SUMMARIZE_SCREEN_ON, input.getBoolean(Config.KEY_SUMMARIZE_SCREEN_ON));
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_CLASSIFY_ENABLED)) {
            editor.putBoolean(Config.KEY_CLASSIFY_ENABLED, input.getBoolean(Config.KEY_CLASSIFY_ENABLED));
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_MIN_LENGTH)) {
            int minLength = Math.max(0, Math.min(200, input.getInt(Config.KEY_MIN_LENGTH)));
            editor.putInt(Config.KEY_MIN_LENGTH, minLength);
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_NOTIFICATION_THRESHOLD)) {
            int threshold = Math.max(1, Math.min(20, input.getInt(Config.KEY_NOTIFICATION_THRESHOLD)));
            editor.putInt(Config.KEY_NOTIFICATION_THRESHOLD, threshold);
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_WAIT_SECONDS)) {
            int waitSeconds = Math.max(0, Math.min(300, input.getInt(Config.KEY_WAIT_SECONDS)));
            editor.putInt(Config.KEY_WAIT_SECONDS, waitSeconds);
            changed = true;
            notifySystem = true;
        }
        if (input.containsKey(Config.KEY_DOWNLOAD_SOURCE)) {
            editor.putString(Config.KEY_DOWNLOAD_SOURCE,
                    sanitizeDownloadSource(input.getString(Config.KEY_DOWNLOAD_SOURCE)));
            changed = true;
        }
        if (input.containsKey(Config.KEY_WIFI_ONLY_DOWNLOAD)) {
            editor.putBoolean(Config.KEY_WIFI_ONLY_DOWNLOAD,
                    input.getBoolean(Config.KEY_WIFI_ONLY_DOWNLOAD));
            changed = true;
        }
        if (input.containsKey(Config.KEY_ALWAYS_LOAD_MODEL)) {
            newAlwaysLoad = input.getBoolean(Config.KEY_ALWAYS_LOAD_MODEL);
            editor.putBoolean(Config.KEY_ALWAYS_LOAD_MODEL, newAlwaysLoad);
            changed = true;
            notifySystem = true;
            alwaysLoadChanged = true;
        }
        if (input.containsKey(Config.KEY_MNN_BACKEND)) {
            hardwareBackend = Config.sanitizeMnnBackend(input.getString(Config.KEY_MNN_BACKEND));
            String prevBackend = Config.sanitizeMnnBackend(
                    prefs.getString(Config.KEY_MNN_BACKEND, Config.DEFAULT_MNN_BACKEND));
            editor.putString(Config.KEY_MNN_BACKEND, hardwareBackend);
            changed = true;
            notifySystem = true;
            boolean npuDegraded;
            synchronized (mStateLock) {
                npuDegraded = LlmEngine.isHexagonPreference(hardwareBackend)
                        && mEngine != null && mEngine.isOpen()
                        && mEngine.needsAutoNpuUpgrade(context);
            }
            backendReloadNeeded = !hardwareBackend.equals(prevBackend)
                    || LlmEngine.isBackendTrippedForPreference(context, hardwareBackend)
                    || npuDegraded;
        }
        if (input.containsKey(Config.KEY_SHOW_IN_SYSTEM_SETTINGS)) {
            editor.putBoolean(Config.KEY_SHOW_IN_SYSTEM_SETTINGS,
                    input.getBoolean(Config.KEY_SHOW_IN_SYSTEM_SETTINGS));
            changed = true;
        }
        if (VisualSettings.hasFields(input)) {
            Bundle visual = commitVisualSettings(prefs, editor, input);
            if (!STATUS_OK.equals(visual.getString(OUT_STATUS))) return visual;
        } else if (!changed) {
            return error("no recognized settings");
        } else if (!editor.commit()) {
            return error("could not save settings");
        }
        if (backendChanged) reconfigureMiMo(Config.INFERENCE_BACKEND_MIMO.equals(newBackend));
        if (hardwareBackend != null) {
            LlmEngine.onBackendPreferenceChanged(context, hardwareBackend);
        }
        if (backendReloadNeeded && Config.INFERENCE_BACKEND_MNN.equals(newBackend)) {
            resetEngineSync();
            if (LlmEngine.isNativeWedged()) {
                scheduleWedgedProcessRestart("backend_changed", 80L);
            } else if (!alwaysLoadChanged && isAlwaysLoadEnabled()) {
                schedulePreloadAsync();
            }
        }
        if (alwaysLoadChanged) {
            mAlwaysLoadModel = newAlwaysLoad;
        }
        if (Config.INFERENCE_BACKEND_MNN.equals(newBackend)) {
            if (newAlwaysLoad && (alwaysLoadChanged || backendChanged)) {
                synchronized (mStateLock) {
                    cancelIdleUnloadLocked();
                    mPendingUnload = false;
                    mFailedModelPath = null;
                    mConsecutiveLoadFailures = 0;
                    mNpuUpgradeAttempt = 0;
                }
                if (LlmEngine.isNativeWedged()) {
                    scheduleWedgedProcessRestart("always_load_enabled", 80L);
                } else {
                    schedulePreloadAsync();
                }
            } else if (alwaysLoadChanged && !newAlwaysLoad) {
                requestImmediateUnloadAsync();
            }
        } else if (backendChanged) {
            // MiMo runs in Xiaomi AIService and must never keep or silently fall back to MNN.
            requestImmediateUnloadAsync();
        }
        if (notifySystem) {
            context.sendBroadcast(new Intent(Config.ACTION_CONFIG_CHANGED).setPackage("android"));
        }
        if (input.containsKey(Config.KEY_REDUCE_ENABLED)
                || input.containsKey(Config.KEY_REDUCE_LOCK_SCREEN_ONLY)) {
            requestTileRefresh(context);
        }
        Bundle out = getConfig();
        out.putString(OUT_STATUS, STATUS_OK);
        return out;
    }

    /**
     * Allows system_server to mirror external ZenMode deactivation or strict-DND switch
     * back into module preferences without bouncing ACTION_CONFIG_CHANGED back to system_server.
     */
    private Bundle syncReduceState(Bundle input) {
        int caller = Binder.getCallingUid();
        if (caller != Process.myUid() && caller != Process.SYSTEM_UID) {
            throw new SecurityException("Only the module or system_server can sync reduce state");
        }
        if (caller == Process.SYSTEM_UID) {
            mLastSystemServerContactMs = SystemClock.elapsedRealtime();
        }
        if (input == null || !input.containsKey(Config.KEY_REDUCE_ENABLED)) {
            return error("missing reduce state");
        }
        Context context = getContext();
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        boolean active = input.getBoolean(Config.KEY_REDUCE_ENABLED);
        if (!prefs.edit().putBoolean(Config.KEY_REDUCE_ENABLED, active).commit()) {
            return error("could not sync reduce state");
        }
        requestTileRefresh(context);
        Bundle out = getConfig();
        out.putString(OUT_STATUS, STATUS_OK);
        return out;
    }

    /**
     * Persists the volume panel shortcut toggle from system_server without bouncing
     * ACTION_CONFIG_CHANGED back to system_server.
     */
    private Bundle setReduceVolumeShortcut(Bundle input) {
        if (Binder.getCallingUid() != Process.SYSTEM_UID) {
            throw new SecurityException("Only system_server can change the volume shortcut");
        }
        if (input == null || !input.containsKey(Config.KEY_REDUCE_VOLUME_SHORTCUT)) {
            return error("missing volume shortcut setting");
        }
        Context context = getContext();
        if (!context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(Config.KEY_REDUCE_VOLUME_SHORTCUT,
                        input.getBoolean(Config.KEY_REDUCE_VOLUME_SHORTCUT)).commit()) {
            return error("could not save volume shortcut setting");
        }
        Bundle out = getConfig();
        out.putString(OUT_STATUS, STATUS_OK);
        return out;
    }

    private Bundle reportHookActive(Bundle extras) {
        int caller = Binder.getCallingUid();
        if (caller != Process.SYSTEM_UID) {
            throw new SecurityException("Only system_server can report hook liveness");
        }
        mLastSystemServerContactMs = SystemClock.elapsedRealtime();
        if (extras != null) {
            int ver = extras.getInt(Config.KEY_SYSTEM_HOOK_VERSION_CODE, 0);
            if (ver > 0) {
                mSystemHookVersionCode = ver;
            }
            String fw = extras.getString(Config.KEY_SYSTEM_HOOK_FRAMEWORK);
            if (fw != null && !fw.isEmpty()) {
                mSystemHookFramework = fw;
            }
        }
        Context context = getContext();
        if (context != null) {
            try {
                context.sendBroadcast(new Intent(Config.ACTION_HOOK_STATE_CHANGED)
                        .setPackage(context.getPackageName()));
            } catch (RuntimeException failure) {
                DiagnosticLog.w(TAG, "Could not notify module of hook state", failure);
            }
        }
        Bundle out = new Bundle();
        out.putString(OUT_STATUS, STATUS_OK);
        return out;
    }

    private boolean isAuthorizedLogReporter(int caller, String processLabel) {
        boolean aiService = MiMoProtocol.AI_SERVICE_PACKAGE.equals(processLabel);
        if (!aiService && (caller == Process.SYSTEM_UID || caller == Process.myUid())) return true;
        String name = getCallingPackage();
        if (aiService) {
            if (!MiMoProtocol.AI_SERVICE_PACKAGE.equals(name)) return false;
        } else if (!"com.android.systemui".equals(name)
                && !"com.android.settings".equals(name)
                && !"com.miui.notification".equals(name)) {
            return false;
        }
        try {
            ApplicationInfo app = getContext().getPackageManager().getApplicationInfo(name, 0);
            return app.uid == caller && (app.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (PackageManager.NameNotFoundException missing) {
            return false;
        }
    }

    private Bundle beginLogExport() {
        requireModuleCaller("Only the module can export logs");
        String requestId = UUID.randomUUID().toString();
        synchronized (mLogExportLock) {
            mActiveLogExportId = requestId;
            mActiveLogExportExpiryMs = SystemClock.elapsedRealtime() + LOG_EXPORT_TTL_MS;
            mExportedProcessLogs.clear();
        }
        mIdleScheduler.schedule(() -> {
            synchronized (mLogExportLock) {
                if (requestId.equals(mActiveLogExportId)) {
                    mActiveLogExportId = null;
                    mExportedProcessLogs.clear();
                }
            }
        }, LOG_EXPORT_TTL_MS, TimeUnit.MILLISECONDS);
        Bundle out = new Bundle();
        out.putString(OUT_STATUS, STATUS_OK);
        out.putString(Config.KEY_LOG_REQUEST_ID, requestId);
        return out;
    }

    private Bundle reportProcessLogs(String arg, Bundle extras) {
        int caller = Binder.getCallingUid();
        String processLabel = extras == null ? arg : extras.getString(Config.KEY_LOG_PROCESS, arg);
        if (!isAuthorizedLogReporter(caller, processLabel)) {
            throw new SecurityException("Caller cannot report process logs");
        }
        if (extras == null) return error("missing log payload");
        String requestId = extras.getString(Config.KEY_LOG_REQUEST_ID);
        if (requestId == null || requestId.isEmpty() || processLabel == null || processLabel.isEmpty() || processLabel.length() > 256) {
            return error("invalid log report");
        }
        String text = extras.getString(Config.KEY_LOG_TEXT, "");
        if (text == null) text = "";
        text = DiagnosticLog.ipcTail(DiagnosticLog.sanitizeText(DiagnosticLog.ipcTail(text)));

        Bundle copy = new Bundle();
        copy.putString(Config.KEY_LOG_PROCESS, processLabel);
        copy.putInt(Config.KEY_LOG_PID, extras.getInt(Config.KEY_LOG_PID, 0));
        copy.putInt(Config.KEY_LOG_ENTRIES, extras.getInt(Config.KEY_LOG_ENTRIES, 0));
        copy.putInt(Config.KEY_LOG_DROPPED, extras.getInt(Config.KEY_LOG_DROPPED, 0));
        copy.putString(Config.KEY_LOG_TEXT, text);

        synchronized (mLogExportLock) {
            long now = SystemClock.elapsedRealtime();
            if (!requestId.equals(mActiveLogExportId) || now >= mActiveLogExportExpiryMs) {
                return error("expired log export session");
            }
            if (!mExportedProcessLogs.containsKey(processLabel)
                    && mExportedProcessLogs.size() >= MAX_EXPORT_PROCESSES) {
                return error("too many process reports");
            }
            mExportedProcessLogs.put(processLabel, copy);
        }
        Bundle out = new Bundle();
        out.putString(OUT_STATUS, STATUS_OK);
        return out;
    }

    private Bundle finishLogExport(String requestId) {
        requireModuleCaller("Only the module can finish log export");
        Bundle processReports = new Bundle();
        synchronized (mLogExportLock) {
            if (requestId != null && requestId.equals(mActiveLogExportId)
                    && SystemClock.elapsedRealtime() < mActiveLogExportExpiryMs) {
                for (Map.Entry<String, Bundle> entry : mExportedProcessLogs.entrySet()) {
                    processReports.putBundle(entry.getKey(), entry.getValue());
                }
                mActiveLogExportId = null;
                mActiveLogExportExpiryMs = 0L;
                mExportedProcessLogs.clear();
            }
        }
        Context context = getContext();
        String fileLogs = context != null
                ? DiagnosticLog.readPersistedLogs(context, "inference.log", 256 * 1024)
                : "";
        DiagnosticLog.Snapshot ringSnap = DiagnosticLog.snapshot();

        Bundle out = new Bundle();
        out.putString(OUT_STATUS, STATUS_OK);
        out.putInt(Config.KEY_INFERENCE_PID, Process.myPid());
        out.putBundle(Config.KEY_PROCESS_LOG_BUNDLE, processReports);
        out.putString(Config.KEY_INFERENCE_FILE_LOGS, DiagnosticLog.ipcTail(fileLogs));
        out.putString(Config.KEY_INFERENCE_RING_LOGS, DiagnosticLog.ipcTail(ringSnap.text));
        out.putInt(Config.KEY_LOG_ENTRIES, ringSnap.entryCount);
        out.putInt(Config.KEY_LOG_DROPPED, ringSnap.droppedCount);
        out.putString(Config.KEY_INFERENCE_DIAGNOSTICS, DiagnosticLog.ipcTail(buildInferenceDiagnosticsSummary()));
        return out;
    }

    private String buildInferenceDiagnosticsSummary() {
        Context context = getContext();
        Bundle cfg = getConfig();
        StringBuilder sb = new StringBuilder(2048);
        sb.append("inference_pid=").append(Process.myPid()).append('\n');

        String loadedPath;
        String loadedPref;
        String activeBackend;
        boolean loaded;
        boolean loading;
        int activeInf;
        int loadFailures;
        int npuAttempts;
        synchronized (mStateLock) {
            loaded = mEngine != null && mEngine.isOpen();
            loading = mEngineLoading;
            activeBackend = loaded ? mEngine.activeBackend() : "";
            loadedPath = mLoadedModelPath != null ? mLoadedModelPath : "";
            loadedPref = mLoadedBackendPref != null ? mLoadedBackendPref : "";
            activeInf = mActiveInferences;
            loadFailures = mConsecutiveLoadFailures;
            npuAttempts = mNpuUpgradeAttempt;
        }
        sb.append("engine_loaded=").append(loaded)
                .append(", engine_loading=").append(loading)
                .append(", active_backend=").append(activeBackend.isEmpty() ? "none" : activeBackend)
                .append(", loaded_pref=").append(loadedPref.isEmpty() ? "none" : loadedPref)
                .append(", active_inferences=").append(activeInf)
                .append(", consecutive_load_failures=").append(loadFailures)
                .append(", npu_upgrade_attempts=").append(npuAttempts)
                .append('\n');
        if (!loadedPath.isEmpty()) {
            sb.append("loaded_model_path=").append(loadedPath).append('\n');
        }
        long lastSysContact = mLastSystemServerContactMs;
        long contactAgeSec = lastSysContact > 0L
                ? Math.max(0L, (SystemClock.elapsedRealtime() - lastSysContact) / 1000L)
                : -1L;
        sb.append("system_server_contact=").append(lastSysContact > 0L ? (contactAgeSec + "s ago") : "never")
                .append(", hook_version_code=").append(mSystemHookVersionCode)
                .append(", hook_framework=").append(mSystemHookFramework.isEmpty() ? "unknown" : mSystemHookFramework)
                .append('\n');

        sb.append("\n[Config]\n");
        sb.append("group_summary=").append(cfg.getBoolean(Config.KEY_GROUP_SUMMARY))
                .append(", summarize_screen_on=").append(cfg.getBoolean(Config.KEY_SUMMARIZE_SCREEN_ON))
                .append(", threshold=").append(cfg.getInt(Config.KEY_NOTIFICATION_THRESHOLD))
                .append(", wait_seconds=").append(cfg.getInt(Config.KEY_WAIT_SECONDS))
                .append(", min_length=").append(cfg.getInt(Config.KEY_MIN_LENGTH))
                .append('\n');
        sb.append("notification_recap=").append(cfg.getBoolean(Config.KEY_NOTIFICATION_RECAP))
                .append(", recap_screen_on=").append(cfg.getBoolean(Config.KEY_RECAP_SCREEN_ON))
                .append(", recap_min_length=").append(cfg.getInt(Config.KEY_RECAP_MIN_LENGTH))
                .append('\n');
        sb.append("classify_enabled=").append(cfg.getBoolean(Config.KEY_CLASSIFY_ENABLED))
                .append(", priority_enabled=").append(cfg.getBoolean(Config.KEY_PRIORITY_ENABLED))
                .append(", promotion_filter=").append(cfg.getBoolean(Config.KEY_PROMOTION_FILTER))
                .append('\n');
        sb.append("reduce_enabled=").append(cfg.getBoolean(Config.KEY_REDUCE_ENABLED))
                .append(", lock_screen_only=").append(cfg.getBoolean(Config.KEY_REDUCE_LOCK_SCREEN_ONLY))
                .append(", filter_icons=").append(cfg.getBoolean(Config.KEY_REDUCE_FILTER_ICONS))
                .append(", normal_sounds=").append(cfg.getBoolean(Config.KEY_REDUCE_NORMAL_SOUNDS))
                .append(", volume_shortcut=").append(cfg.getBoolean(Config.KEY_REDUCE_VOLUME_SHORTCUT))
                .append('\n');
        sb.append("always_load_model=").append(cfg.getBoolean(Config.KEY_ALWAYS_LOAD_MODEL))
                .append(", inference_backend=").append(cfg.getString(Config.KEY_INFERENCE_BACKEND, ""))
                .append(", fallback_reason=").append(cfg.getString(Config.KEY_BACKEND_FALLBACK_REASON, ""))
                .append('\n');
        sb.append("glow_style=").append(cfg.getString(Config.KEY_GLOW_STYLE, ""))
                .append(", show_in_system_settings=").append(cfg.getBoolean(Config.KEY_SHOW_IN_SYSTEM_SETTINGS))
                .append(", download_source=").append(cfg.getString(Config.KEY_DOWNLOAD_SOURCE, ""))
                .append(", wifi_only_download=").append(cfg.getBoolean(Config.KEY_WIFI_ONLY_DOWNLOAD))
                .append('\n');

        sb.append("\n[Backend Circuit Breaker]\n");
        sb.append(isMnnBackend() ? LlmEngine.buildDiagnosticsSummary(context) : "MiMo active").append('\n');

        String modelPath = cfg.getString(Config.KEY_MODEL_PATH, Config.DEFAULT_MODEL_PATH);
        File modelDir = new File(modelPath);
        sb.append("\n[Model]\n");
        sb.append("configured_path=").append(modelPath)
                .append(", ready=").append(cfg.getBoolean(Config.KEY_MODEL_READY))
                .append('\n');
        if (modelDir.isDirectory()) {
            File[] files = modelDir.listFiles();
            if (files != null) {
                Arrays.sort(files, Comparator.comparing(File::getName));
                sb.append("files:");
                for (File f : files) {
                    if (f.isFile()) {
                        sb.append(' ').append(f.getName()).append('(')
                                .append(ModelCatalog.formatBytes(f.length())).append(')');
                    }
                }
                sb.append('\n');
            }
            File cfgJson = new File(modelDir, "config.json");
            if (cfgJson.isFile() && cfgJson.length() <= 16_384L) {
                try {
                    String raw = new String(Files.readAllBytes(cfgJson.toPath()), StandardCharsets.UTF_8).trim();
                    if (raw.length() > 4096) raw = raw.substring(0, 4096) + "\n... (truncated)";
                    sb.append("config.json:\n").append(raw).append('\n');
                } catch (Throwable t) {
                    sb.append("config.json: read error: ").append(t.getMessage()).append('\n');
                }
            }
        }
        if (context != null) {
            try {
                File root = ModelCatalog.modelsRoot(context);
                File[] dirs = root.listFiles();
                if (dirs != null && dirs.length > 0) {
                    Arrays.sort(dirs, Comparator.comparing(File::getName));
                    sb.append("installed_dirs:");
                    for (File d : dirs) {
                        if (d.isDirectory()) {
                            sb.append(' ').append(d.getName())
                                    .append(ModelCatalog.isModelDirValid(d) ? "(valid)" : "(incomplete)");
                        }
                    }
                    sb.append('\n');
                }
            } catch (Throwable ignored) {
            }
        }
        return sb.toString().trim();
    }

    private static void requestTileRefresh(Context context) {
        try {
            TileService.requestListeningState(
                    context, new ComponentName(context, ReduceInterruptionsTileService.class));
        } catch (Throwable ignored) {
        }
    }

    private Bundle setModelPath(Bundle input) {
        requireModuleCaller("Only the module can change model path");
        if (input == null) {
            return error("missing model path");
        }
        String rawPath = input.getString(Config.KEY_MODEL_PATH);
        if (rawPath == null || rawPath.trim().isEmpty()) {
            return error("empty model path");
        }
        Context context = getContext();
        String validatedPath;
        try {
            File root = ModelCatalog.modelsRoot(context).getCanonicalFile();
            File target = new File(rawPath.trim()).getCanonicalFile();
            String rootPrefix = root.getPath() + File.separator;
            boolean insideModelsRoot = target.getPath().startsWith(rootPrefix);
            boolean isDefaultPath = new File(Config.DEFAULT_MODEL_PATH).getCanonicalFile().equals(target);
            if (!insideModelsRoot && !isDefaultPath) {
                return error("model path outside private models directory");
            }
            validatedPath = target.getPath();
        } catch (Exception e) {
            return error("invalid model path");
        }

        startInferenceRuntime(false);
        SharedPreferences prefs = configPrefs();
        String prevPath = readConfiguredModelPath();
        if (!prefs.edit().putString(Config.KEY_MODEL_PATH, validatedPath).commit()) {
            return error("could not save model path");
        }
        if (!validatedPath.equals(prevPath)) {
            LlmEngine.clearAllTrippedBackends(context);
        }
        resetEngineSync();
        if (LlmEngine.isNativeWedged()) {
            scheduleWedgedProcessRestart("set_model_path", 80L);
        } else if (isMnnBackend() && isAlwaysLoadEnabled()) {
            schedulePreloadAsync();
        }
        context.sendBroadcast(new Intent(Config.ACTION_CONFIG_CHANGED).setPackage("android"));
        Bundle out = getConfig();
        out.putString(OUT_STATUS, STATUS_OK);
        return out;
    }

    private void requireModuleCaller(String message) {
        if (Binder.getCallingUid() != Process.myUid()) {
            throw new SecurityException(message);
        }
    }

    private static String sanitizeDownloadSource(String source) {
        if (Config.DOWNLOAD_SOURCE_HF_MIRROR.equals(source)
                || Config.DOWNLOAD_SOURCE_HUGGINGFACE.equals(source)
                || Config.DOWNLOAD_SOURCE_MODELSCOPE.equals(source)) {
            return source;
        }
        return Config.DEFAULT_DOWNLOAD_SOURCE;
    }

    private boolean isAlwaysLoadEnabled() {
        return mAlwaysLoadModel;
    }

    private String readConfiguredModelPath() {
        Context context = getContext();
        if (context == null) return Config.DEFAULT_MODEL_PATH;
        SharedPreferences prefs = context.getSharedPreferences(
                Config.PREFS_NAME, Context.MODE_PRIVATE);
        String selected = prefs.getString(Config.KEY_MODEL_PATH, null);
        if (selected != null) return selected;
        return ModelCatalog.defaultModelDir(context).getAbsolutePath();
    }

    private String readConfiguredBackend() {
        Context context = getContext();
        if (context == null) return Config.DEFAULT_MNN_BACKEND;
        SharedPreferences prefs = context.getSharedPreferences(
                Config.PREFS_NAME, Context.MODE_PRIVATE);
        return Config.sanitizeMnnBackend(
                prefs.getString(Config.KEY_MNN_BACKEND, Config.DEFAULT_MNN_BACKEND));
    }

    private void scheduleWedgedProcessRestart(String reason, long delayMs) {
        if (!sRestartScheduled.compareAndSet(false, true)) return;
        DiagnosticLog.e(TAG, "Scheduling :inference process restart (" + reason + ") in " + delayMs + "ms");
        notifyEngineStateChanged();
        Thread killer = new Thread(() -> {
            try {
                Thread.sleep(Math.max(20L, delayMs));
            } catch (InterruptedException ignored) {
            }
            Process.killProcess(Process.myPid());
            System.exit(10);
        }, "LocalAiNotif-wedged-restart");
        killer.setDaemon(true);
        killer.start();
    }

    private Bundle restartingIfWedged(String stage) {
        if (!isMnnBackend() || !LlmEngine.isNativeWedged()) return null;
        synchronized (mStateLock) {
            cancelNpuUpgradeLocked();
            mEngine = null;
            mLoadedModelPath = null;
            mLoadedBackendPref = null;
            mEngineLoading = false;
        }
        scheduleWedgedProcessRestart(stage + ":" + LlmEngine.wedgedBackend(), 80L);
        Bundle out = new Bundle();
        out.putString(OUT_STATUS, Config.STATUS_RESTARTING);
        return out;
    }

    private String readInferenceBackend() {
        Context context = getContext();
        if (context == null) return Config.DEFAULT_INFERENCE_BACKEND;
        SharedPreferences prefs = context.getSharedPreferences(
                Config.PREFS_NAME, Context.MODE_PRIVATE);
        return Config.sanitizeInferenceBackend(prefs.getString(
                Config.KEY_INFERENCE_BACKEND, Config.DEFAULT_INFERENCE_BACKEND));
    }

    private boolean isMnnBackend() {
        return Config.INFERENCE_BACKEND_MNN.equals(readInferenceBackend());
    }

    private static String requestBase(Bundle input) {
        String supplied = input == null ? null : input.getString(MiMoProtocol.KEY_CLIENT_REQUEST_ID);
        String base = MiMoProtocol.validClientId(supplied) ? supplied : UUID.randomUUID().toString();
        long revision = input == null ? 0 : input.getLong(OnlineApi.REVISION, 0);
        return revision > 0 ? base + "-a" + Long.toString(revision, 36) : base;
    }

    private void reconfigureMiMo(boolean enabled) {
        // Explicit setting/reset: invalidate persisted work even after a cold provider restart.
        MiMoBroker broker = getOrCreateMiMoBroker();
        if (broker == null) return;
        String previous = broker.configure(enabled);
        if (!enabled) releaseMiMoWakeBinding(0L);
        long identity = Binder.clearCallingIdentity();
        try {
            android.app.BroadcastOptions options = android.app.BroadcastOptions.makeBasic();
            options.setShareIdentityEnabled(true);
            getContext().sendBroadcast(new Intent(MiMoProtocol.ACTION_RECHECK)
                    .setPackage(MiMoProtocol.AI_SERVICE_PACKAGE).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
                    .putExtra(MiMoProtocol.KEY_PREVIOUS_REVISION, previous), null, options.toBundle());
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private static ComponentName miMoService() {
        return new ComponentName(MiMoProtocol.AI_SERVICE_PACKAGE,
                "com.xiaomi.aiservice.llmmanager.LLMManagerService");
    }

    private boolean canUseMiMoLocally() {
        MiMoBroker broker = mMiMoBroker;
        return (broker != null && broker.isWorkerReady()) || hasMiMoHost(getContext());
    }

    private static boolean hasMiMoHost(Context context) {
        // Eligibility, not proof we can bind a particular OEM service or produce a result.
        // An existing host can receive the edge even on a ROM that restricts its service binding.
        try {
            ApplicationInfo app = context.getPackageManager().getApplicationInfo(MiMoProtocol.AI_SERVICE_PACKAGE, 0);
            return app.enabled && (app.flags & ApplicationInfo.FLAG_SUSPENDED) == 0;
        } catch (PackageManager.NameNotFoundException | SecurityException unavailable) {
            return false;
        }
    }

    private void wakeMiMoWorker() {
        Context context = getContext();
        if (context == null) return;
        synchronized (mMiMoWakeLock) {
            if (mMiMoWakeBound) return;
            Intent intent = new Intent().setComponent(miMoService());
            try {
                mMiMoWakeBound = context.bindService(
                        intent, mMiMoWakeConnection, Context.BIND_AUTO_CREATE);
                if (mMiMoWakeBound) {
                    long epoch = ++mMiMoWakeEpoch;
                    mIdleScheduler.schedule(() -> releaseMiMoWakeBinding(epoch), 15L, TimeUnit.SECONDS);
                }
            } catch (Throwable t) {
                mMiMoWakeBound = false;
                Log.w(TAG, "Could not wake Xiaomi AIService", t);
            }
        }
    }

    private void releaseMiMoWakeBinding(long epoch) {
        Context context = getContext();
        synchronized (mMiMoWakeLock) {
            if (!mMiMoWakeBound || context == null || (epoch != 0L && epoch != mMiMoWakeEpoch)) return;
            try {
                context.unbindService(mMiMoWakeConnection);
            } catch (Throwable ignored) {
            } finally {
                mMiMoWakeBound = false;
            }
        }
    }

    private TextGenerator generatorFor(String backend, String requestId, double temperature,
            GenerationBudget budget, LivePrompts.Snapshot prompts) {
        if (budget.remainingMs() <= 0) return null;
        if (Config.INFERENCE_BACKEND_MIMO.equals(backend)) {
            // Online-only eligibility can now reach this point on a ROM with no MiMo host.
            // Never spend the entire IPC budget waiting on a queue nobody can consume.
            if (budget.onlineEnabled && !canUseMiMoLocally()) return null;
            MiMoBroker broker = getOrCreateMiMoBroker();
            if (broker == null) {
                budget.retryNeeded = true;
                return null;
            }
            return (systemPrompt, userPrompt, maxTokens) -> {
                long remainingMs = budget.remainingMs();
                if (budget.retryNeeded || remainingMs < MiMoProtocol.MIN_WAIT_MS) {
                    budget.retryNeeded = true;
                    return "";
                }
                // The broker rings only after committing a new pending row.
                Bundle result;
                try {
                    result = broker.enqueueAndAwait(systemPrompt, userPrompt,
                            temperature, maxTokens, false, remainingMs, requestId, prompts);
                } catch (RuntimeException failure) {
                    budget.retryNeeded = true;
                    Log.w(TAG, "MiMo queue unavailable for request " + requestId, failure);
                    return "";
                }
                if (result != null && result.getBoolean(MiMoProtocol.KEY_OK, false)) {
                    return result.getString(MiMoProtocol.KEY_RESULT, "");
                }
                String state = result == null ? "no-response"
                        : result.getString(MiMoProtocol.KEY_STATE, "unknown");
                budget.retryNeeded = result == null || result.getBoolean(MiMoProtocol.STATUS_RETRY);
                Log.e(TAG, "MiMo generation failed request=" + requestId + " state=" + state);
                return "";
            };
        }
        TextGenerator local = ensureEngineForInference();
        return budget.remainingMs() <= 0 ? null : local;
    }

    private Bundle summarizeRecap(Bundle input, OnlineRouter.Session route) {
        if (input == null) return error("no input");
        String rawBody = input.getString(NotificationRecap.BODY, "");
        SharedPreferences prefs = getContext().getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE);
        int configuredMinLength = Config.sanitizeRecapMinLength(
                prefs.getInt(Config.KEY_RECAP_MIN_LENGTH, Config.DEFAULT_RECAP_MIN_LENGTH));
        int minLength = input.containsKey(NotificationRecap.MIN_LENGTH)
                ? Config.sanitizeRecapMinLength(input.getInt(NotificationRecap.MIN_LENGTH, configuredMinLength))
                : configuredMinLength;
        if (rawBody.length() > NotificationRecap.MAX_INPUT_LENGTH || !NotificationRecap.isLong(rawBody, minLength)) {
            return error("invalid recap body");
        }
        String body = stripChrome(rawBody);
        if (body.isEmpty()) return error("invalid recap body");
        String shortBody = shortPassthrough(body);
        if (shortBody != null) return recapOk(shortBody);

        LivePrompts.Snapshot prompts = LivePrompts.current();
        String app = appLabel(input);
        String title = LlmEngine.clip(safe(input.getString(NotificationRecap.TITLE)), 120);
        String backend = readInferenceBackend();
        Target local = Target.local(Config.INFERENCE_BACKEND_MIMO.equals(backend));
        String base = requestBase(input);
        GenerationBudget budget = new GenerationBudget(route);
        beginInference();
        try {
            if (route != null && route.eligible(0, app, title, rawBody)) {
                String online = onlineRecap(route, prompts, app, title, body);
                if (online != null) return recapOk(online);
            }
            Bundle restarting = restartingIfWedged("recap_entry");
            if (restarting != null) return restarting;
            TextGenerator firstGenerator = generatorFor(
                    backend, base + "-recap-1", MIMO_RECAP_TEMPERATURE, budget, prompts);
            restarting = restartingIfWedged("recap_load");
            if (restarting != null) return restarting;
            if (firstGenerator == null) return budget.retryNeeded ? retryReply() : error("model unavailable");
            String recap = finalizeRecap(generateRecap(firstGenerator, false, prompts, local, app, title, body),
                    title, body, false, local.usesBuiltin(prompts, TaskPromptDefaults.RECAP_FIRST));
            if (budget.retryNeeded) return retryReply();
            restarting = restartingIfWedged("recap_gen");
            if (restarting != null) return restarting;
            boolean needsRetry = recap.isEmpty() || displayUnits(recap) > RECAP_FIRST_MAX_UNITS
                    || displayUnits(recap) >= displayUnits(body);
            if (needsRetry) {
                TextGenerator retryGenerator = generatorFor(
                        backend, base + "-recap-2", MIMO_RECAP_RETRY_TEMPERATURE, budget, prompts);
                restarting = restartingIfWedged("recap_retry_load");
                if (restarting != null) return restarting;
                String shorter = retryGenerator == null ? "" : finalizeRecap(
                        generateRecap(retryGenerator, true, prompts, local, app, title, body), title, body, true,
                        local.usesBuiltin(prompts, TaskPromptDefaults.RECAP_RETRY));
                if (budget.retryNeeded) return retryReply();
                restarting = restartingIfWedged("recap_retry");
                if (restarting != null) return restarting;
                if (!shorter.isEmpty() && displayUnits(shorter) <= RECAP_RETRY_MAX_UNITS) {
                    recap = shorter;
                } else {
                    recap = fitRecap(!shorter.isEmpty() ? shorter : recap, title, body,
                            local.usesBuiltin(prompts, shorter.isEmpty() ? TaskPromptDefaults.RECAP_FIRST
                                    : TaskPromptDefaults.RECAP_RETRY));
                }
            }
            if (recap.isEmpty()) return error("invalid recap");
            return recapOk(recap);
        } finally {
            endInference();
        }
    }

    private static Bundle recapOk(String recap) {
        Bundle out = new Bundle();
        out.putString(OUT_STATUS, STATUS_OK);
        out.putString(NotificationRecap.EXTRA, recap);
        return out;
    }

    /** Retry online only for an otherwise valid answer that needs compression. */
    static String onlineRecap(OnlineRouter.Session route, LivePrompts.Snapshot prompts,
            String app, String title, String body) {
        String candidate;
        try {
            String raw = generateRecap(route.generator(MIMO_RECAP_TEMPERATURE), false, prompts,
                    Target.ONLINE, app, title, body);
            candidate = finalizeRecap(raw, title, body, true, Target.ONLINE.usesBuiltin(prompts, TaskPromptDefaults.RECAP_FIRST));
            if (!candidate.isEmpty() && (displayUnits(candidate) > RECAP_FIRST_MAX_UNITS
                    || displayUnits(candidate) >= displayUnits(body))) {
                String shorter = generateRecap(route.generator(MIMO_RECAP_RETRY_TEMPERATURE), true, prompts,
                        Target.ONLINE, app, title, body);
                candidate = finalizeRecap(shorter, title, body, true, Target.ONLINE.usesBuiltin(prompts, TaskPromptDefaults.RECAP_RETRY));
                if (displayUnits(candidate) > RECAP_RETRY_MAX_UNITS || displayUnits(candidate) >= displayUnits(body))
                    candidate = "";
            }
        } catch (IllegalArgumentException invalidOnlineTemplate) {
            candidate = ""; // An oversized expansion must still allow the independent local template.
        }
        return route.accepted(!candidate.isBlank()) ? candidate : null;
    }

    static String generateRecap(TextGenerator generator, boolean retry, LivePrompts.Snapshot prompts,
            Target target, String app, String title, String body) {
        String template = retry ? TaskPromptDefaults.RECAP_RETRY : TaskPromptDefaults.RECAP_FIRST;
        String text = target.message(prompts, template, "app", untag(safe(app)), "title", untag(safe(title)),
                "body", untag(safe(body)));
        // Reasoning models spend part of the completion budget before the visible answer.
        return generator.generate("", text, target == Target.ONLINE ? 768 : retry ? 64 : 72);
    }

    static String finalizeRecap(String raw, String title, String body, boolean retry) {
        return finalizeRecap(raw, title, body, retry, true);
    }

    private static String finalizeRecap(String raw, String title, String body, boolean retry, boolean originalLanguage) {
        String recap = clean(raw, Integer.MAX_VALUE);
        if (recap.isEmpty() || displayUnits(recap) < 4 || containsControlOrReplacement(recap)
                || PROMPT_LEAK_PATTERN.matcher(recap).find()
                || REPEAT_LOOP_PATTERN.matcher(recap).find()) return "";
        BreakIterator sentences = BreakIterator.getSentenceInstance(Locale.ROOT);
        sentences.setText(recap);
        int secondEnd = sentences.next(2);
        if (secondEnd != BreakIterator.DONE) recap = recap.substring(0, secondEnd).stripTrailing();
        if (displayUnits(recap) < 4 || recap.endsWith("…") || recap.endsWith("...")) return "";
        if (normalizeForComparison(recap).equals(normalizeForComparison(title))
                || (originalLanguage && !NotificationLanguage.of(body, title).accepts(recap))
                || !DeliveryFacts.from(List.of(title), List.of(body)).accepts(recap)
                || dropsRequiredExplicitCode(recap, 1, false, List.of(body), List.of(title))) return "";
        if (!retry && (displayUnits(recap) > RECAP_FIRST_MAX_UNITS
                || displayUnits(recap) >= displayUnits(body))) return "";
        return recap;
    }

    private static String fitRecap(String recap, String title, String body, boolean originalLanguage) {
        if (recap.isEmpty()) return "";
        BreakIterator sentences = BreakIterator.getSentenceInstance(Locale.ROOT);
        sentences.setText(recap);
        int first = sentences.next();
        String candidate = first == BreakIterator.DONE ? recap : recap.substring(0, first).stripTrailing();
        if (displayUnits(candidate) > RECAP_RETRY_MAX_UNITS) {
            candidate = clipNatural(candidate, RECAP_RETRY_MAX_UNITS);
        }
        return finalizeRecap(candidate, title, body, true, originalLanguage);
    }

    /** The function includes final task validation. Never even load the local generator on remote success. */
    static String routedSummary(OnlineRouter.Session online, double temperature,
            Supplier<TextGenerator> local, boolean mimo, BiFunction<TextGenerator, Target, String> generate) {
        if (online != null) {
            String remote;
            try { remote = generate.apply(online.generator(temperature), Target.ONLINE); }
            catch (IllegalArgumentException invalidOnlineTemplate) { remote = null; }
            if (online.accepted(remote != null && !remote.isBlank())) return remote;
        }
        TextGenerator generator = local.get();
        return generator == null ? null : generate.apply(generator, Target.local(mimo));
    }

    private Bundle summarize(Bundle input, boolean withGroup, OnlineRouter.Session route) {
        if (input == null) return error("no input");
        List<String> messages = input.getStringArrayList(IN_MESSAGES);
        List<String> titles = input.getStringArrayList(IN_TITLES);
        if (messages == null || messages.isEmpty()) return error("no messages");
        if (titles == null || titles.size() != messages.size()) return error("titles mismatch");

        LivePrompts.Snapshot prompts = LivePrompts.current();
        String backend = readInferenceBackend();
        boolean mimo = Config.INFERENCE_BACKEND_MIMO.equals(backend);
        String base = requestBase(input);
        GenerationBudget budget = new GenerationBudget(route);
        beginInference();
        try {
            Bundle restarting = restartingIfWedged("summarize_entry");
            if (restarting != null) return restarting;
            String app = appLabel(input);

            Bundle out = new Bundle();
            out.putString(OUT_STATUS, STATUS_OK);
            if (!withGroup || input.getBoolean(Config.KEY_INCLUDE_ITEM_SUMMARIES, true)) {
                ArrayList<String> outputs = new ArrayList<>(messages.size());
                ArrayList<String> errors = new ArrayList<>(messages.size());
                for (int i = 0; i < messages.size(); i++) {
                    String cleaned = stripChrome(messages.get(i));
                    String passthrough = shortPassthrough(cleaned);
                    if (passthrough != null) {
                        outputs.add("✨" + passthrough);
                        errors.add(STATUS_OK);
                        continue;
                    }
                    String generated = null;
                    String request = base + "-summary-" + i;
                    String title = titles.get(i);
                    boolean eligible = route != null && route.eligible(i, app, title, messages.get(i));
                    try {
                        generated = routedSummary(eligible ? route : null, MIMO_SINGLE_TEMPERATURE,
                                () -> generatorFor(backend, request, MIMO_SINGLE_TEMPERATURE, budget, prompts), mimo,
                                (generator, target) -> generateSingle(generator, app, title, cleaned, prompts, target));
                    } catch (Throwable t) {
                        DiagnosticLog.e(TAG, "Single summary generation failed");
                    }
                    if (budget.retryNeeded) return retryReply();
                    restarting = restartingIfWedged("summarize_single");
                    if (restarting != null) return restarting;
                    outputs.add(generated != null ? generated : "");
                    errors.add(generated != null ? STATUS_OK : STATUS_ERROR);
                }
                out.putStringArrayList(OUT_TEXTS, outputs);
                out.putStringArrayList(OUT_ERRORS, errors);
            }
            if (withGroup) {
                int total = Math.max(messages.size(), input.getInt(IN_TOTAL_COUNT, 0));
                int distinctTitles = input.getInt(IN_DISTINCT_TITLES, -1);
                String generatedGroup = null;
                boolean eligible = route != null && route.group(app, titles, messages);
                try {
                    generatedGroup = routedSummary(eligible ? route : null, MIMO_SUMMARY_TEMPERATURE,
                            () -> generatorFor(backend, base + "-group", MIMO_SUMMARY_TEMPERATURE, budget, prompts),
                            mimo, (generator, target) -> generateGroup(generator, app, total, distinctTitles,
                                    messages, titles, prompts, target));
                } catch (Throwable t) {
                    DiagnosticLog.e(TAG, "Group summary generation failed");
                }
                if (budget.retryNeeded) return retryReply();
                restarting = restartingIfWedged("summarize_group");
                if (restarting != null) return restarting;
                // Authentic-only contract: never fabricate extractive truncation disguised as an AI summary.
                out.putString(OUT_GROUP, generatedGroup != null ? generatedGroup : "");
            }
            return out;
        } finally {
            endInference();
        }
    }

    /** Pass1 批量分类。缺失或无效的模型输出通过逐项错误码表示。 */
    private Bundle classify(Bundle input, OnlineRouter.Session route) {
        if (input == null) return error("no input");
        List<String> messages = input.getStringArrayList(IN_MESSAGES);
        List<String> titles = input.getStringArrayList(IN_TITLES);
        List<String> packages = input.getStringArrayList(IN_PACKAGES);
        List<String> channels = input.getStringArrayList(IN_CHANNELS); // 可缺失
        if (messages == null || messages.isEmpty()) return error("no messages");
        if (titles == null || titles.size() != messages.size()) return error("titles mismatch");
        if (packages == null || packages.size() != messages.size()) return error("packages mismatch");
        if (channels != null && channels.size() != messages.size()) return error("channels mismatch");

        int n = messages.size();
        LivePrompts.Snapshot prompts = LivePrompts.current();
        String backend = readInferenceBackend();
        boolean mimo = Config.INFERENCE_BACKEND_MIMO.equals(backend);
        String base = requestBase(input);
        GenerationBudget budget = new GenerationBudget(route);
        String[][] predictions = new String[n][2];
        beginInference();
        try {
            Bundle restarting = restartingIfWedged("classify_entry");
            if (restarting != null) return restarting;
            // Small thinking-off models drift near the end of a long batch; five items keeps every
            // row inside the reliable attention span while preserving the caller's order.
            for (int start = 0; start < n; start += CLASSIFY_BATCH_ITEMS) {
                int end = Math.min(start + CLASSIFY_BATCH_ITEMS, n);
                String request = base + "-classify-" + start;
                int all = (1 << (end - start)) - 1;
                String[][] chunk = Classifier.routed(route, start, MIMO_CLASSIFY_TEMPERATURE,
                        mask -> generatorFor(backend, mask == all ? request : request + "-" + mask,
                                MIMO_CLASSIFY_TEMPERATURE, budget, prompts),
                        titles.subList(start, end), messages.subList(start, end), packages.subList(start, end),
                        channels == null ? null : channels.subList(start, end), prompts, mimo);
                System.arraycopy(chunk, 0, predictions, start, chunk.length);
                if (budget.retryNeeded) {
                    // Preserve valid remote predictions when just the local supplement is unavailable.
                    if (!budget.onlineEnabled || Arrays.stream(predictions).noneMatch(row -> row[0] != null))
                        return retryReply();
                    break;
                }
                restarting = restartingIfWedged("classify_gen");
                if (restarting != null) return restarting;
            }
        } finally {
            endInference();
        }
        ArrayList<String> classes = new ArrayList<>(n);
        ArrayList<String> vips = new ArrayList<>(n);
        ArrayList<String> errors = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            String[] prediction = predictions == null ? null : predictions[i];
            boolean classified = prediction != null && prediction[0] != null;
            classes.add(classified ? prediction[0] : Classifier.CLASS_NORMAL);
            vips.add(classified ? prediction[1] : "false");
            errors.add(classified ? STATUS_OK : STATUS_ERROR);
            if (classified) {
                DiagnosticLog.i(TAG, "classify " + i + ": class=" + prediction[0]
                        + " vip=" + prediction[1]);
            }
        }
        Bundle out = new Bundle();
        out.putString(OUT_STATUS, STATUS_OK);
        out.putStringArrayList(PriorityNotification.CLASS_LIST, classes);
        out.putStringArrayList(PriorityNotification.VIP_LIST, vips);
        out.putStringArrayList(OUT_ERRORS, errors);
        return out;
    }

    private void beginInference() {
        synchronized (mStateLock) {
            mActiveInferences++;
            cancelIdleUnloadLocked();
            cancelNpuUpgradeLocked();
        }
    }

    private void endInference() {
        boolean mnnBackend = isMnnBackend();
        LlmEngine toClose = null;
        boolean notifyBackendDemoted = false;
        synchronized (mStateLock) {
            if (mActiveInferences > 0) {
                mActiveInferences--;
            }
            if (mEngine != null && mEngine.consumeDemotedFromHexagon()) {
                mLastNpuAttemptElapsedMs = SystemClock.elapsedRealtime();
                mNpuUpgradeAttempt = 0;
                notifyBackendDemoted = true;
            }
            if (mActiveInferences == 0) {
                if (mPendingUnload || (!mnnBackend && mEngine != null)) {
                    mPendingUnload = false;
                    cancelIdleUnloadLocked();
                    cancelNpuUpgradeLocked();
                    toClose = detachEngineLocked();
                } else if (!isAlwaysLoadEnabled() && mEngine != null) {
                    scheduleIdleUnloadLocked(mEngineGeneration);
                } else if (isAlwaysLoadEnabled() && mnnBackend) {
                    cancelIdleUnloadLocked();
                    scheduleAutoNpuUpgradeIfDueLocked();
                }
            }
        }
        if (toClose != null) {
            final LlmEngine closing = toClose;
            notifyEngineStateChanged();
            mLifecycleExecutor.execute(() -> {
                synchronized (mLoadLock) {
                    closeQuietly(closing);
                }
                DiagnosticLog.i(TAG, "Unloaded MNN engine after active inference finished");
                notifyEngineStateChanged();
            });
        } else if (notifyBackendDemoted) {
            notifyEngineStateChanged();
        }
    }

    private boolean mayAttemptOnDemandNpuUpgradeLocked() {
        if (mEngine == null || !mEngine.isOpen() || mActiveInferences > 1) {
            return false;
        }
        if (!mEngine.needsAutoNpuUpgrade(getContext())) {
            return false;
        }
        long elapsed = SystemClock.elapsedRealtime() - mLastNpuAttemptElapsedMs;
        return mLastNpuAttemptElapsedMs == 0L || elapsed >= NPU_ON_DEMAND_RETRY_INTERVAL_MS;
    }

    /** Loads the MNN engine on demand for an active inference request. */
    private LlmEngine ensureEngineForInference() {
        if (!isMnnBackend()) return null;
        if (LlmEngine.isNativeWedged()) return null;
        String modelDir = readConfiguredModelPath();
        String backendPref = readConfiguredBackend();
        synchronized (mStateLock) {
            if (mEngine != null && mEngine.isOpen()
                    && modelDir.equals(mLoadedModelPath)
                    && backendPref.equals(mLoadedBackendPref)
                    && !mayAttemptOnDemandNpuUpgradeLocked()) {
                return mEngine;
            }
            if (mEngine == null && loadCoolingDown(modelDir)) {
                return null;
            }
        }

        synchronized (mLoadLock) {
            if (LlmEngine.isNativeWedged()) return null;
            LlmEngine staleEngine = null;
            long loadGen;
            File config;
            synchronized (mStateLock) {
                modelDir = readConfiguredModelPath();
                backendPref = readConfiguredBackend();
                if (mEngine != null && mEngine.isOpen()
                        && modelDir.equals(mLoadedModelPath)
                        && backendPref.equals(mLoadedBackendPref)) {
                    if (!mayAttemptOnDemandNpuUpgradeLocked()
                            || !LlmEngine.canAttemptAutoHexagonNow(getContext())) {
                        return mEngine;
                    }
                    DiagnosticLog.i(TAG, "On-demand retry: upgrading from fallback backend="
                            + mEngine.activeBackend() + " to Hexagon NPU");
                }
                if (mEngine == null && loadCoolingDown(modelDir)) return null;
                if (mEngine != null) {
                    staleEngine = detachEngineLocked();
                }
                config = new File(modelDir, "config.json");
                if (!config.isFile()) {
                    DiagnosticLog.w(TAG, "No model config at " + config);
                    return null;
                }
                cancelNpuUpgradeLocked();
                loadGen = mEngineGeneration;
                mEngineLoading = true;
            }
            if (staleEngine != null) {
                closeQuietly(staleEngine);
            }
            notifyEngineStateChanged();

            LlmEngine created = createEngineSafely(modelDir, config, backendPref);
            LlmEngine discard = null;
            LlmEngine result = null;
            synchronized (mStateLock) {
                mEngineLoading = false;
                if (created == null) {
                    if (mEngineGeneration == loadGen && !LlmEngine.isNativeWedged()) {
                        recordLoadFailure(modelDir);
                    }
                } else if (mEngineGeneration != loadGen) {
                    discard = created;
                } else {
                    onEngineInstalledLocked(created, modelDir, backendPref);
                    result = created;
                }
            }
            if (discard != null) {
                closeQuietly(discard);
            }
            notifyEngineStateChanged();
            return result;
        }
    }

    private boolean loadCoolingDown(String modelDir) {
        return modelDir.equals(mFailedModelPath) && SystemClock.elapsedRealtime() < mLoadRetryAt;
    }

    private void recordLoadFailure(String modelDir) {
        mFailedModelPath = modelDir;
        int idx = Math.min(mConsecutiveLoadFailures, LOAD_FAILURE_RETRY_DELAYS_MS.length - 1);
        long delay = LOAD_FAILURE_RETRY_DELAYS_MS[idx];
        mConsecutiveLoadFailures++;
        mLoadRetryAt = SystemClock.elapsedRealtime() + delay;
        if (isAlwaysLoadEnabled() && isMnnBackend()) {
            long retryAt = mLoadRetryAt;
            mIdleScheduler.schedule(() -> {
                synchronized (mStateLock) {
                    if (mLoadRetryAt != retryAt || !modelDir.equals(mFailedModelPath)) return;
                }
                schedulePreloadAsync();
            }, delay, TimeUnit.MILLISECONDS);
        }
    }

    private void schedulePreloadAsync() {
        if (!isMnnBackend()) return;
        mLifecycleExecutor.execute(this::preloadEngineIfEnabled);
    }

    private void preloadEngineIfEnabled() {
        if (!isAlwaysLoadEnabled() || !isMnnBackend() || LlmEngine.isNativeWedged()) return;
        synchronized (mLoadLock) {
            if (LlmEngine.isNativeWedged()) return;
            LlmEngine staleEngine = null;
            String modelDir;
            String backendPref;
            File config;
            long loadGen;
            synchronized (mStateLock) {
                if (!isAlwaysLoadEnabled() || !isMnnBackend()) return;
                cancelIdleUnloadLocked();
                mPendingUnload = false;
                modelDir = readConfiguredModelPath();
                backendPref = readConfiguredBackend();
                if (mEngine != null && mEngine.isOpen()
                        && modelDir.equals(mLoadedModelPath)
                        && backendPref.equals(mLoadedBackendPref)) {
                    if (mActiveInferences > 0 || !mEngine.needsAutoNpuUpgrade(getContext())) {
                        return;
                    }
                    if (!LlmEngine.canAttemptAutoHexagonNow(getContext())) {
                        scheduleAutoNpuUpgradeIfDueLocked();
                        return;
                    }
                }
                if (mEngine == null && loadCoolingDown(modelDir)) {
                    return;
                }
                File dir = new File(modelDir);
                config = new File(dir, "config.json");
                if (!ModelCatalog.isModelDirValid(dir) || !config.isFile()) {
                    DiagnosticLog.i(TAG, "Skip preload: no valid model at " + modelDir);
                    return;
                }
                cancelNpuUpgradeLocked();
                if (mEngine != null) {
                    staleEngine = detachEngineLocked();
                }
                loadGen = mEngineGeneration;
                mEngineLoading = true;
            }
            if (staleEngine != null) {
                closeQuietly(staleEngine);
            }
            notifyEngineStateChanged();

            DiagnosticLog.i(TAG, "Preloading MNN engine (" + modelDir + ", backend=" + backendPref + ")");
            LlmEngine created = createEngineSafely(modelDir, config, backendPref);
            if (LlmEngine.isNativeWedged()) {
                synchronized (mStateLock) {
                    mEngineLoading = false;
                }
                scheduleWedgedProcessRestart("preload_wedged:" + LlmEngine.wedgedBackend(), 50L);
                return;
            }
            LlmEngine discard = null;
            synchronized (mStateLock) {
                mEngineLoading = false;
                boolean keep = (mEngineGeneration == loadGen)
                        && !mPendingUnload
                        && isMnnBackend()
                        && (isAlwaysLoadEnabled() || mActiveInferences > 0);
                if (created == null) {
                    if (mEngineGeneration == loadGen) {
                        recordLoadFailure(modelDir);
                    }
                } else if (!keep) {
                    discard = created;
                } else {
                    onEngineInstalledLocked(created, modelDir, backendPref);
                    if (!isAlwaysLoadEnabled() && mActiveInferences == 0) {
                        scheduleIdleUnloadLocked(mEngineGeneration);
                    }
                }
            }
            if (discard != null) {
                closeQuietly(discard);
                DiagnosticLog.i(TAG, "Discarded preloaded MNN engine after state change");
            }
            notifyEngineStateChanged();
        }
    }

    private void onEngineInstalledLocked(LlmEngine created, String modelDir, String backendPref) {
        mEngine = created;
        mLoadedModelPath = modelDir;
        mLoadedBackendPref = backendPref;
        mFailedModelPath = null;
        mConsecutiveLoadFailures = 0;
        mLastNpuAttemptElapsedMs = SystemClock.elapsedRealtime();
        Context context = getContext();
        if (Config.BACKEND_HEXAGON.equals(created.activeBackend())) {
            mNpuUpgradeAttempt = 0;
            cancelNpuUpgradeLocked();
        } else if (isAlwaysLoadEnabled()
                && mActiveInferences == 0
                && created.needsAutoNpuUpgrade(context)
                && (mNpuUpgradeAttempt < NPU_BG_RETRY_DELAYS_MS.length
                        || LlmEngine.remainingAutoNpuCooldownMs(context) > 0L)) {
            scheduleAutoNpuUpgradeLocked(mEngineGeneration);
        }
    }

    private void scheduleAutoNpuUpgradeIfDueLocked() {
        Context context = getContext();
        if (mEngine == null || !mEngine.needsAutoNpuUpgrade(context)) return;
        if (mNpuUpgradeAttempt < NPU_BG_RETRY_DELAYS_MS.length
                || LlmEngine.remainingAutoNpuCooldownMs(context) > 0L
                || (SystemClock.elapsedRealtime() - mLastNpuAttemptElapsedMs)
                        >= NPU_POST_INFERENCE_RETRY_INTERVAL_MS) {
            scheduleAutoNpuUpgradeLocked(mEngineGeneration);
        }
    }

    private void scheduleAutoNpuUpgradeLocked(long expectedGen) {
        cancelNpuUpgradeLocked();
        Context context = getContext();
        long cooldownMs = LlmEngine.remainingAutoNpuCooldownMs(context);
        if (cooldownMs < 0L) {
            return;
        }
        long baseDelayMs = mNpuUpgradeAttempt < NPU_BG_RETRY_DELAYS_MS.length
                ? NPU_BG_RETRY_DELAYS_MS[mNpuUpgradeAttempt]
                : NPU_BG_RETRY_DELAYS_MS[NPU_BG_RETRY_DELAYS_MS.length - 1];
        long delayMs = Math.max(baseDelayMs, cooldownMs > 0L ? cooldownMs + 300L : 0L);
        mNpuUpgradeTask = mIdleScheduler.schedule(
                () -> mLifecycleExecutor.execute(() -> tryUpgradeToAutoNpu(expectedGen)),
                delayMs,
                TimeUnit.MILLISECONDS);
    }

    private void cancelNpuUpgradeLocked() {
        if (mNpuUpgradeTask != null) {
            mNpuUpgradeTask.cancel(false);
            mNpuUpgradeTask = null;
        }
    }

    private void tryUpgradeToAutoNpu(long expectedGen) {
        if (LlmEngine.isNativeWedged()) return;
        synchronized (mLoadLock) {
            if (LlmEngine.isNativeWedged()) return;
            Context context = getContext();
            LlmEngine staleEngine;
            String modelDir;
            String backendPref;
            File config;
            long loadGen;
            synchronized (mStateLock) {
                mNpuUpgradeTask = null;
                if (!isAlwaysLoadEnabled()
                        || mPendingUnload
                        || mActiveInferences > 0
                        || mEngineGeneration != expectedGen
                        || mEngine == null
                        || !mEngine.isOpen()
                        || !mEngine.needsAutoNpuUpgrade(context)) {
                    return;
                }
                if (!LlmEngine.canAttemptAutoHexagonNow(context)) {
                    if (mEngine.needsAutoNpuUpgrade(context)) {
                        mNpuUpgradeAttempt++;
                        mLastNpuAttemptElapsedMs = SystemClock.elapsedRealtime();
                        if (mNpuUpgradeAttempt < NPU_BG_RETRY_DELAYS_MS.length
                                || LlmEngine.remainingAutoNpuCooldownMs(context) > 0L) {
                            scheduleAutoNpuUpgradeLocked(mEngineGeneration);
                        }
                    }
                    return;
                }
                modelDir = readConfiguredModelPath();
                backendPref = readConfiguredBackend();
                if (!backendPref.equals(mLoadedBackendPref) || !modelDir.equals(mLoadedModelPath)) {
                    return;
                }
                File dir = new File(modelDir);
                config = new File(dir, "config.json");
                if (!ModelCatalog.isModelDirValid(dir) || !config.isFile()) {
                    return;
                }
                DiagnosticLog.i(TAG, "Background retry: upgrading from " + mEngine.activeBackend()
                        + " to Hexagon NPU (attempt " + (mNpuUpgradeAttempt + 1) + ")");
                mNpuUpgradeAttempt++;
                staleEngine = detachEngineLocked();
                loadGen = mEngineGeneration;
                mEngineLoading = true;
            }
            closeQuietly(staleEngine);
            notifyEngineStateChanged();

            LlmEngine created = createEngineSafely(modelDir, config, backendPref);
            if (LlmEngine.isNativeWedged()) {
                synchronized (mStateLock) {
                    mEngineLoading = false;
                }
                scheduleWedgedProcessRestart("npu_upgrade_wedged:" + LlmEngine.wedgedBackend(), 50L);
                return;
            }
            LlmEngine discard = null;
            synchronized (mStateLock) {
                mEngineLoading = false;
                boolean keep = (mEngineGeneration == loadGen)
                        && !mPendingUnload
                        && (isAlwaysLoadEnabled() || mActiveInferences > 0);
                if (created == null) {
                    if (mEngineGeneration == loadGen) {
                        recordLoadFailure(modelDir);
                    }
                } else if (!keep) {
                    discard = created;
                } else {
                    if (Config.BACKEND_HEXAGON.equals(created.activeBackend())) {
                        DiagnosticLog.i(TAG, "Successfully upgraded inference backend to Hexagon NPU");
                    }
                    onEngineInstalledLocked(created, modelDir, backendPref);
                    if (!isAlwaysLoadEnabled() && mActiveInferences == 0) {
                        scheduleIdleUnloadLocked(mEngineGeneration);
                    }
                }
            }
            if (discard != null) {
                closeQuietly(discard);
            }
            notifyEngineStateChanged();
        }
    }

    private void requestImmediateUnloadAsync() {
        LlmEngine toClose = null;
        synchronized (mStateLock) {
            cancelIdleUnloadLocked();
            cancelNpuUpgradeLocked();
            if (mActiveInferences > 0) {
                mPendingUnload = true;
                DiagnosticLog.i(TAG, "Always-load disabled during inference; will unload on completion");
            } else {
                mPendingUnload = false;
                mEngineGeneration++;
                toClose = detachEngineLocked();
            }
        }
        if (toClose != null) {
            final LlmEngine closing = toClose;
            notifyEngineStateChanged();
            mLifecycleExecutor.execute(() -> {
                synchronized (mLoadLock) {
                    closeQuietly(closing);
                }
                DiagnosticLog.i(TAG, "Unloaded MNN engine after always-load was disabled");
                notifyEngineStateChanged();
            });
        } else {
            notifyEngineStateChanged();
        }
    }

    private void scheduleIdleUnloadLocked(long expectedGen) {
        cancelIdleUnloadLocked();
        mIdleUnloadTask = mIdleScheduler.schedule(
                () -> onIdleUnloadTimeout(expectedGen),
                IDLE_UNLOAD_DELAY_MS,
                TimeUnit.MILLISECONDS);
    }

    private void cancelIdleUnloadLocked() {
        if (mIdleUnloadTask != null) {
            mIdleUnloadTask.cancel(false);
            mIdleUnloadTask = null;
        }
    }

    private void onIdleUnloadTimeout(long expectedGen) {
        LlmEngine toClose;
        synchronized (mStateLock) {
            mIdleUnloadTask = null;
            if ((isAlwaysLoadEnabled() && isMnnBackend())
                    || mActiveInferences > 0
                    || mEngine == null
                    || mEngineGeneration != expectedGen) {
                return;
            }
            cancelNpuUpgradeLocked();
            mEngineGeneration++;
            toClose = detachEngineLocked();
        }
        notifyEngineStateChanged();
        final LlmEngine closing = toClose;
        mLifecycleExecutor.execute(() -> {
            synchronized (mLoadLock) {
                closeQuietly(closing);
            }
            if (LlmEngine.isNativeWedged()) return;
            DiagnosticLog.i(TAG, "Idle timeout (" + TimeUnit.MILLISECONDS.toSeconds(IDLE_UNLOAD_DELAY_MS)
                    + "s) reached; unloaded MNN engine");
            notifyEngineStateChanged();
        });
    }

    private LlmEngine detachEngineLocked() {
        LlmEngine old = mEngine;
        mEngine = null;
        mLoadedModelPath = null;
        mLoadedBackendPref = null;
        return old;
    }

    private LlmEngine createEngineSafely(String modelDir, File config, String backendPref) {
        try {
            LlmEngine engine = LlmEngine.create(getContext(), config.getAbsolutePath(), backendPref);
            DiagnosticLog.i(TAG, "MNN engine " + (engine != null ? "ready (" + engine.activeBackend() + ")" : "create failed")
                    + " (" + modelDir + ")");
            return engine;
        } catch (Throwable t) {
            DiagnosticLog.e(TAG, "engine create: " + t);
            return null;
        }
    }

    private void closeQuietly(LlmEngine engine) {
        if (engine == null) return;
        try {
            engine.close();
        } catch (RuntimeException failure) {
            DiagnosticLog.w(TAG, "MNN close failed", failure);
        } finally {
            if (LlmEngine.isNativeWedged() && isMnnBackend()) {
                scheduleWedgedProcessRestart("engine_close", 80L);
            }
        }
    }

    private void notifyMiMoConnectionChanged() {
        notifyEngineStateChanged();
        Context context = getContext();
        if (context == null) return;
        try {
            context.sendBroadcast(new Intent(Config.ACTION_CONFIG_CHANGED).setPackage("android"));
        } catch (Throwable ignored) {
        }
    }

    private void notifyEngineStateChanged() {
        Context context = getContext();
        if (context == null) return;
        try {
            context.sendBroadcast(new Intent(Config.ACTION_ENGINE_STATE_CHANGED)
                    .setPackage(context.getPackageName()));
        } catch (Throwable ignored) {
        }
    }

    private synchronized Bundle resetEngine(Bundle extras) {
        int caller = Binder.getCallingUid();
        if (caller != Process.myUid()
                && caller != Process.SHELL_UID
                && caller != Process.ROOT_UID) {
            throw new SecurityException("Only the module or shell can reset engine");
        }
        startInferenceRuntime(false);
        if (!isMnnBackend()) {
            reconfigureMiMo(true); // reset the revision; do not cold-start an idle host
            Bundle out = new Bundle();
            out.putString(OUT_STATUS, STATUS_OK);
            return out;
        }
        boolean preload = extras != null && extras.getBoolean(Config.KEY_RESET_PRELOAD, false);
        if (extras != null && extras.getBoolean(Config.KEY_CLEAR_TRIPPED_BACKENDS, false)) {
            LlmEngine.clearAllTrippedBackends(getContext());
        }
        resetEngineSync();
        boolean modelReady = ModelCatalog.isModelDirValid(new File(readConfiguredModelPath()));
        if (LlmEngine.isNativeWedged()) {
            scheduleWedgedProcessRestart("manual_reset", 80L);
        } else if (preload && isAlwaysLoadEnabled() && modelReady) {
            schedulePreloadAsync();
        } else if (isAlwaysLoadEnabled() && !modelReady) {
            Context context = getContext();
            if (context != null) {
                context.sendBroadcast(new Intent(Config.ACTION_CONFIG_CHANGED).setPackage("android"));
            }
        }
        Bundle out = new Bundle();
        out.putString(OUT_STATUS, STATUS_OK);
        return out;
    }

    private void resetEngineSync() {
        LlmEngine toClose;
        synchronized (mLoadLock) {
            synchronized (mStateLock) {
                cancelIdleUnloadLocked();
                cancelNpuUpgradeLocked();
                mPendingUnload = false;
                mEngineGeneration++;
                mFailedModelPath = null;
                mConsecutiveLoadFailures = 0;
                mNpuUpgradeAttempt = 0;
                toClose = detachEngineLocked();
            }
            closeQuietly(toClose);
        }
        DiagnosticLog.i(TAG, "Engine reset; next call reloads model");
        notifyEngineStateChanged();
    }

    static String generateSingle(TextGenerator generator, String app, String title, String text,
            LivePrompts.Snapshot prompts, Target target) {
        String safeTitle = untag(safe(title));
        String safeText = untag(safe(text));
        String prompt = target.message(prompts, TaskPromptDefaults.SINGLE_SHORT,
                "app", String.valueOf(app), "title", safeTitle, "body", safeText);
        String out = clean(generator.generate("", prompt, target == Target.ONLINE ? 512 : 48), SINGLE_MAX_CHARS);
        if (out.isEmpty() || dropsRequiredExplicitCode(out, 1, false, List.of(safeText), List.of(safeTitle))
                || (target.usesBuiltin(prompts, TaskPromptDefaults.SINGLE_SHORT)
                    && !NotificationLanguage.of(safeText, safeTitle).accepts(out))
                || !DeliveryFacts.from(List.of(safeTitle), List.of(safeText)).accepts(out)) return null;
        return "✨" + out;
    }

    /**
     * Removes whole-line button labels, trailing call-to-action chrome and leading subscription tags
     * before the text is clipped or sent to the model. Facts inside a sentence are never rewritten.
     */
    private static final java.util.Set<String> BUTTON_LINES = java.util.Set.of(
            "查看详情", "查看詳情", "打开应用", "打開應用", "点击查看详情", "點擊查看詳情", "查看全文",
            "立即领取", "立即查看", "前往查看", "详情", "view details", "tap to view",
            "click to view", "open app", "open in app");

    static String stripChrome(String text) {
        if (text == null) return "";
        StringBuilder kept = new StringBuilder();
        for (String line : text.split("\\R", -1)) {
            String part = line.trim();
            if (part.isEmpty()) continue;
            if (BUTTON_LINES.contains(part.toLowerCase(java.util.Locale.ROOT))) continue;
            if (kept.length() > 0) kept.append('\n');
            kept.append(part);
        }
        String s = kept.toString().replace('\u00A0', ' ').replaceAll("\\s+", " ").trim();
        String previous;
        do {
            previous = s;
            s = s.replaceAll("(?i)\\s*(?:查看详情|点击查看详情|点此查看详情|点击查看|点此查看|查看全文|立即领取|立即查看|"
                    + "打开应用|前往查看|view details|tap to view|click to view)\\s*[>›»]?\\s*$", "").trim();
            s = s.replaceAll("^\\s*(?:\\[[^\\]]{1,8}\\]|【[^】]{1,8}】)\\s*", "").trim();
        } while (!s.equals(previous));
        return s;
    }

    /** Returns the cleaned body when it is already short enough to show without inference. */
    static String shortPassthrough(String body) {
        String text = stripChrome(body);
        int units = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (!Character.isWhitespace(cp) && !Character.isSpaceChar(cp)) units++;
            i += Character.charCount(cp);
        }
        return units > 0 && units <= SHORT_PASSTHROUGH_UNITS ? text : null;
    }

    /** The newest bounded window is sent oldest-to-newest. Output guardrails are independent of templates. */
    private String generateGroup(TextGenerator generator, String app, int total, int distinctTitles,
            List<String> messages, List<String> titles, LivePrompts.Snapshot prompts, Target target) {
        boolean merge = getContext().getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(Config.KEY_MERGE_DUPLICATE_NOTIFICATIONS, false);
        int[] repeats = merge ? GroupRepeats.count(messages, titles, GROUP_PROMPT_ITEMS) : null;
        String prompt = buildGroupUserPrompt(app, total, messages, titles, repeats, prompts, target);
        int tokens = target == Target.ONLINE ? 768 : total <= 3 ? 100 : 120;
        String raw = generator.generate("", prompt, tokens);
        String task = total <= 3 ? TaskPromptDefaults.GROUP_SHORT : TaskPromptDefaults.GROUP_LONG;
        return finalizeGroupSummary(raw, app, total, distinctTitles, messages, titles, target.usesBuiltin(prompts, task));
    }

    static String buildGroupUserPrompt(String app, int total, List<String> messages, List<String> titles,
            int[] repeats) {
        return buildGroupUserPrompt(app, total, messages, titles, repeats, LivePrompts.current(), Target.MNN);
    }

    /** Builds the single editable group template: one data block, no concatenated system message. */
    static String buildGroupUserPrompt(String app, int total, List<String> messages, List<String> titles,
            int[] repeats, LivePrompts.Snapshot prompts, Target target) {
        int count = messages.size();
        int shown = Math.min(count, GROUP_PROMPT_ITEMS);
        int start = count - shown;
        String window = shown < total ? "（共" + total + "条，以下为最新" + shown + "条）" : "";
        StringBuilder items = new StringBuilder();
        int line = 0;
        for (int k = 0; k < shown; k++) {
            if (repeats != null && repeats[k] == 0) continue;
            int i = start + k;
            String t = untag(safe(titles.get(i)));
            String c = LlmEngine.clip(stripChrome(untag(safe(messages.get(i)))), GROUP_ITEM_TEXT_CLIP);
            String repeat = repeats != null && repeats[k] > 1 ? "（重复" + repeats[k] + "次）" : "";
            items.append(++line).append(". ").append(t.isEmpty() ? String.valueOf(app) : t)
                    .append(repeat).append(": ").append(c).append('\n');
        }
        if (total <= 3) {
            return target.message(prompts, TaskPromptDefaults.GROUP_SHORT, "items", items.toString());
        }
        return target.message(prompts, TaskPromptDefaults.GROUP_LONG, "window", window, "items", items.toString());
    }

    /**
     * Cleans model output into 1–2 natural sentences, validates authenticity &amp; fidelity guardrails,
     * clips cleanly at a natural boundary if needed, and deterministically appends an overflow count
     * suffix when the group exceeds full inline coverage. Returns {@code null} on rejection.
     */
    static String finalizeGroupSummary(String rawModelOutput, String app, int total, int distinctTitles,
            List<String> messages, List<String> titles) {
        return finalizeGroupSummary(rawModelOutput, app, total, distinctTitles, messages, titles, true);
    }

    private static String finalizeGroupSummary(String rawModelOutput, String app, int total, int distinctTitles,
            List<String> messages, List<String> titles, boolean originalLanguage) {
        if (rawModelOutput == null || messages == null || messages.isEmpty()) return null;
        int count = messages.size();
        int shown = Math.min(count, GROUP_PROMPT_ITEMS);
        int effectiveTotal = Math.max(total, count);

        List<String> fedMessages = new ArrayList<>(shown);
        List<String> fedTitles = new ArrayList<>(shown);
        for (int k = 0; k < shown; k++) {
            int i = count - 1 - k;
            fedMessages.add(LlmEngine.clip(untag(safe(messages.get(i))), GROUP_ITEM_TEXT_CLIP));
            fedTitles.add(titles != null && i < titles.size() ? untag(safe(titles.get(i))) : "");
        }

        String stripped = stripThinkAndTags(rawModelOutput);
        if (stripped.isEmpty()) return null;
        if (PROMPT_LEAK_PATTERN.matcher(stripped).find()) {
            DiagnosticLog.i(TAG, "Rejected group summary: prompt leak");
            return null;
        }

        String cleaned = cleanGroupProse(stripped, app);
        if (cleaned.isEmpty()) return null;

        boolean appendSuffix = shouldAppendOverflowSuffix(
                app, effectiveTotal, shown, distinctTitles, titles);

        if (!isAcceptableGroupSummary(cleaned, stripped, effectiveTotal, appendSuffix, fedMessages, fedTitles)) {
            DiagnosticLog.i(TAG, "Rejected group summary: failed quality or fidelity guardrail");
            return null;
        }

        int limit = effectiveTotal <= 3 ? GROUP_SHORT_MAX_UNITS : GROUP_LONG_MAX_UNITS;
        String bounded = clipNatural(cleaned, limit);
        if (bounded.isEmpty() || displayUnits(bounded) < 4) return null;
        if (!bounded.equals(cleaned)
                && dropsRequiredExplicitCode(bounded, effectiveTotal, appendSuffix, fedMessages, fedTitles)) {
            // Prefer the clause that keeps the code over dropping the whole card back to native text.
            String widened = keepCodeClause(cleaned, limit, effectiveTotal, appendSuffix, fedMessages, fedTitles);
            if (widened.isEmpty()) {
                DiagnosticLog.i(TAG, "Rejected group summary: explicit code lost or truncated by length cap");
                return null;
            }
            bounded = widened;
        }
        if (!DeliveryFacts.from(fedTitles, fedMessages).accepts(bounded)) return null;
        NotificationLanguage language = new NotificationLanguage();
        if (originalLanguage) {
            for (int i = 0; i < shown; i++) language.add(fedMessages.get(i), fedTitles.get(i));
            if (!language.accepts(bounded)) return null;
        } else if (appendSuffix) {
            // A custom template may intentionally request a translation.
            language.add(bounded, "");
        }
        return appendSuffix ? appendOverflowSuffix(bounded, effectiveTotal, language) : bounded;
    }

    /** Earliest sentence prefix that keeps every required code, allowing a small bounded overflow. */
    private static String keepCodeClause(String text, int limit, int total, boolean appendSuffix,
            List<String> fedMessages, List<String> fedTitles) {
        BreakIterator sentences = BreakIterator.getSentenceInstance(Locale.ROOT);
        sentences.setText(text);
        for (int end = sentences.next(); end != BreakIterator.DONE; end = sentences.next()) {
            String candidate = text.substring(0, end).stripTrailing();
            if (dropsRequiredExplicitCode(candidate, total, appendSuffix, fedMessages, fedTitles)) continue;
            if (displayUnits(candidate) <= limit + 40) return candidate;
            return "";
        }
        return "";
    }

    /**
     * Normalizes raw model prose into a single cohesive paragraph: strips think blocks, echoed
     * prefixes, wrapping quotes, list markers, accidental model-written count tails, and joins
     * accidental multi-line outputs cleanly.
     */
    static String cleanGroupProse(String raw, String app) {
        if (raw == null) return "";
        String s = stripThinkAndTags(raw);
        if (s.isEmpty()) return "";

        java.util.regex.Pattern echoedPrefix = java.util.regex.Pattern.compile(
                "^(?:" + java.util.regex.Pattern.quote(app == null ? "" : app)
                        + ")?\\s*\\d+\\s*条(?:新)?通知\\s*[:：]\\s*");
        String[] rawLines = s.split("\\r?\\n");
        ArrayList<String> segments = new ArrayList<>(rawLines.length);
        for (String line : rawLines) {
            String cleaned = cleanSingleSegment(line, echoedPrefix);
            if (!cleaned.isEmpty() && !segments.contains(cleaned)) {
                segments.add(cleaned);
            }
        }
        if (segments.isEmpty()) return "";

        String joined;
        if (segments.size() == 1) {
            joined = segments.get(0);
        } else {
            boolean cjk = GroupSummaryData.isCjkPrimary(String.join("", segments));
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < segments.size(); i++) {
                String seg = segments.get(i);
                if (i > 0) {
                    char prevEnd = out.charAt(out.length() - 1);
                    if (prevEnd != '。' && prevEnd != '！' && prevEnd != '？'
                            && prevEnd != '.' && prevEnd != '!' && prevEnd != '?'
                            && prevEnd != '；' && prevEnd != ';') {
                        out.append(cjk ? "；" : "; ");
                    } else if (!cjk) {
                        out.append(' ');
                    }
                }
                out.append(seg);
            }
            joined = out.toString();
        }
        joined = TRAILING_MODEL_OVERFLOW.matcher(joined).replaceFirst("").trim();
        joined = TRAILING_LOOSE_PUNCT.matcher(joined).replaceAll("").trim();
        // Keep symmetric final '。' only when multiple Chinese sentences exist; strip solitary trailing '。'.
        if (joined.endsWith("。") && joined.indexOf('。') == joined.length() - 1) {
            joined = joined.substring(0, joined.length() - 1).trim();
        }
        return joined;
    }

    /**
     * Deterministic rule for appending an overflow count suffix ("等共 N 条通知"):
     * 1) Always append when real total exceeds the prompt window ({@code total > shown}).
     * 2) Append when there are 4+ distinct senders/subjects in the group.
     * 3) Append when total >= 5 and the notifications are not a single non-generic conversation.
     * 4) Omit for 2–3 items or a single conversation that fits within the prompt window.
     */
    static boolean shouldAppendOverflowSuffix(String app, int total, int shown,
            int distinctTitlesHint, List<String> titles) {
        if (total > shown) return true;
        int distinct = distinctTitlesHint >= 0 ? distinctTitlesHint : countDistinctNormalizedTitles(titles);
        if (distinct >= 4) return true;
        if (total >= 5) {
            boolean singleConversation = distinct == 1 && !isOnlyGenericAppTitle(app, titles);
            return !singleConversation;
        }
        return false;
    }

    private static String appendOverflowSuffix(String summary, int total, NotificationLanguage language) {
        String base = TRAILING_ANY_PUNCT.matcher(summary.trim()).replaceAll("").trim();
        if (base.isEmpty()) return summary.trim();
        if (language.useChinesePrompt() && !base.endsWith("等")) base += "等";
        return base + language.groupCountSuffix(total);
    }

    /**
     * Light hard guardrails rejecting unauthentic, degenerate, verbatim-copy, or code-dropping
     * outputs so SystemUI falls back to native collapsed notifications instead of showing bad AI text.
     */
    static boolean isAcceptableGroupSummary(String cleanedProse, String rawStripped, int total,
            boolean overflowGroup, List<String> fedMessages, List<String> fedTitles) {
        if (cleanedProse == null || displayUnits(cleanedProse) < 4) return false;
        if (containsControlOrReplacement(cleanedProse)) return false;
        if (REPEAT_LOOP_PATTERN.matcher(cleanedProse).find()) return false;

        int sourceNormLen = 0;
        ArrayList<String> normBodies = new ArrayList<>(fedMessages.size());
        ArrayList<String> normFulls = new ArrayList<>(fedMessages.size());
        for (int i = 0; i < fedMessages.size(); i++) {
            String t = i < fedTitles.size() ? safe(fedTitles.get(i)) : "";
            String m = safe(fedMessages.get(i));
            String nb = normalizeForComparison(m);
            String nf = normalizeForComparison(t + m);
            normBodies.add(nb);
            normFulls.add(nf);
            sourceNormLen += nb.length();
        }

        // Reject runaway hallucination/rambling that drastically exceeds short source content.
        int rawUnits = displayUnits(rawStripped);
        int cleanedNormLen = normalizeForComparison(cleanedProse).length();
        if (rawUnits > 260 && sourceNormLen > 0 && cleanedNormLen > Math.max(80, sourceNormLen * 2)) {
            return false;
        }

        // A short 2–3 item group can legitimately stay close to its sources; only reject true clones.
        if (!(total <= 3 && sourceNormLen <= 60)
                && isVerbatimCopy(cleanedProse, normBodies, normFulls, sourceNormLen)) {
            return false;
        }

        // Reject summaries that drop or mutate explicit OTP / pickup / verification codes.
        if (dropsRequiredExplicitCode(cleanedProse, total, overflowGroup, fedMessages, fedTitles)) {
            return false;
        }

        return true;
    }

    private static boolean isVerbatimCopy(String summary, List<String> normBodies,
            List<String> normFulls, int totalSourceNormLen) {
        String normSummary = normalizeForComparison(summary);
        if (normSummary.isEmpty()) return true;

        // 1. Exact clone of a single notification when multiple distinct notifications exist.
        int distinctBodies = 0;
        String firstDistinct = null;
        boolean matchesSingleItem = false;
        for (int i = 0; i < normBodies.size(); i++) {
            String nb = normBodies.get(i);
            String nf = normFulls.get(i);
            if (!nb.isEmpty()) {
                if (firstDistinct == null) {
                    firstDistinct = nb;
                    distinctBodies = 1;
                } else if (!firstDistinct.equals(nb)) {
                    distinctBodies++;
                }
            }
            if ((!nb.isEmpty() && normSummary.equals(nb)) || (!nf.isEmpty() && normSummary.equals(nf))) {
                matchesSingleItem = true;
            }
        }
        if (matchesSingleItem && distinctBodies >= 2 && normSummary.length() >= 10) {
            return true;
        }

        // 2. Near-zero compression copy-paste of multiple longer raw bodies.
        if (totalSourceNormLen < 28 || normSummary.length() < 20) return false;
        int copiedChars = 0;
        int matchedBodies = 0;
        for (String nb : normBodies) {
            if (nb.length() >= 10 && normSummary.contains(nb)) {
                copiedChars += nb.length();
                matchedBodies++;
            }
        }
        if (matchedBodies >= 2 && normSummary.length() >= 36
                && copiedChars * 100 >= normSummary.length() * 85) {
            return true;
        }
        if (normSummary.length() * 100 < totalSourceNormLen * 88) return false;
        if (matchedBodies >= 2 && copiedChars * 100 >= normSummary.length() * 80) {
            return true;
        }
        String joinedNewestFirst = String.join("", normBodies);
        ArrayList<String> reversed = new ArrayList<>(normBodies);
        java.util.Collections.reverse(reversed);
        String joinedOldestFirst = String.join("", reversed);
        return normSummary.equals(joinedNewestFirst) || normSummary.equals(joinedOldestFirst);
    }

    private static boolean dropsRequiredExplicitCode(String summary, int total, boolean overflowGroup,
            List<String> fedMessages, List<String> fedTitles) {
        java.util.HashSet<CodeIdentity> allSourceCodes = new java.util.HashSet<>();
        ArrayList<String> requiredCodes = new ArrayList<>(4);
        boolean seenOtp = false;

        // fedMessages is ordered newest-first (k == 0 is newest).
        for (int k = 0; k < fedMessages.size(); k++) {
            String title = k < fedTitles.size() ? safe(fedTitles.get(k)) : "";
            String msg = safe(fedMessages.get(k));
            List<CodeMatch> codes = extractExplicitCodes(title + " " + msg);
            if (codes.isEmpty()) continue;

            if (total <= 1) {
                String source = title + " " + msg;
                for (CodeMatch cm : codes) {
                    allSourceCodes.add(new CodeIdentity(cm.label(), cm.normalizedCode()));
                    // Recap prompts explicitly ask for the latest arrangement/result and omit old
                    // details. Do not force an expired/revoked code back into an otherwise correct
                    // recap, while still keeping it in allSourceCodes for anti-hallucination checks.
                    if (!isObsoleteExplicitCode(source, cm)) {
                        requiredCodes.add(cm.normalizedCode());
                    }
                }
                continue;
            }

            boolean addedOtpFromThisItem = false;
            for (CodeMatch cm : codes) {
                allSourceCodes.add(new CodeIdentity(cm.label(), cm.normalizedCode()));
                // In compact groups (2–3 items, no overflow suffix), preserve all distinct parcel/pickup
                // codes and at least the newest OTP/verification code. In dense multi-item groups
                // (total >= 4), high-level topic consolidation without reciting raw digits is allowed
                // provided no mutated or hallucinated code literal is emitted below.
                if (total <= 3) {
                    if (isPickupCodeLabel(cm.label())) {
                        requiredCodes.add(cm.normalizedCode());
                    } else if (!seenOtp || addedOtpFromThisItem) {
                        requiredCodes.add(cm.normalizedCode());
                        seenOtp = true;
                        addedOtpFromThisItem = true;
                    }
                }
            }
        }

        // 1. Strict anti-mutation / anti-hallucination across ALL group sizes (including total >= 4):
        // any explicit or truncated code literal attached to a code label in the summary must exist
        // verbatim in the source notifications.
        java.util.regex.Matcher summaryCodes = SUMMARY_LABELED_CODE_PATTERN.matcher(summary);
        while (summaryCodes.find()) {
            String label = summaryCodes.group(1);
            String rawCode = summaryCodes.group(2);
            if (rawCode == null || !containsAsciiDigit(rawCode)) {
                String needle = label.toLowerCase(Locale.ROOT);
                if (fedTitles.stream().noneMatch(t -> safe(t).toLowerCase(Locale.ROOT).contains(needle))
                        && fedMessages.stream().noneMatch(m -> safe(m).toLowerCase(Locale.ROOT).contains(needle))) {
                    return true;
                }
            } else if (!allSourceCodes.contains(new CodeIdentity(label, rawCode))) {
                return true;
            }
        }

        if (allSourceCodes.isEmpty() || requiredCodes.isEmpty()) return false;

        // 2. Verify required codes for single recaps and compact (<= 3) groups.
        String normSummaryCodes = summary.replaceAll("[\\s-]+", "").toUpperCase(java.util.Locale.ROOT);
        for (String req : requiredCodes) {
            if (!normSummaryCodes.contains(req)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPickupCodeLabel(String label) {
        if (label == null) return false;
        String l = label.toLowerCase(java.util.Locale.ROOT);
        return l.contains("取件") || l.contains("提货") || l.contains("取货")
                || l.contains("取餐") || l.contains("核销") || l.contains("兑换");
    }

    private record CodeIdentity(String purpose, String value) {
        CodeIdentity {
            if (!isPickupCodeLabel(purpose)) purpose = "otp";
            value = value.replace("-", "").toUpperCase(Locale.ROOT);
        }
    }

    private record CodeMatch(String label, String normalizedCode, int start, int end) {}

    private static List<CodeMatch> extractExplicitCodes(String text) {
        if (text == null || text.isEmpty()) return java.util.Collections.emptyList();
        java.util.regex.Matcher matcher = EXPLICIT_CODE_PATTERN.matcher(text);
        ArrayList<CodeMatch> out = new ArrayList<>();
        while (matcher.find()) {
            String label = matcher.group(1);
            String rawCode = matcher.group(2);
            if (rawCode == null) continue;
            String normalized = rawCode.replaceAll("[\\s-]+", "").toUpperCase(java.util.Locale.ROOT);
            if (normalized.length() >= 4 && containsAsciiDigit(normalized)) {
                out.add(new CodeMatch(label, normalized, matcher.start(), matcher.end()));
            }
        }
        return out;
    }

    private static boolean isObsoleteExplicitCode(String source, CodeMatch code) {
        if (source == null || source.isEmpty() || code == null) return false;
        int start = Math.max(0, Math.min(source.length(), code.start()));
        int end = Math.max(start, Math.min(source.length(), code.end()));
        String before = source.substring(Math.max(0, start - 12), start)
                .toLowerCase(java.util.Locale.ROOT);
        String after = source.substring(end, Math.min(source.length(), end + 16))
                .toLowerCase(java.util.Locale.ROOT);
        return before.matches("(?s).*(?:旧|原|上一|上个|此前|old|previous)\\s*$")
                || after.matches("(?s)^\\s*(?:已)?(?:失效|过期|作废|无效|停用|撤销|expired|invalid|revoked).*" );
    }

    private static boolean containsAsciiDigit(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') return true;
        }
        return false;
    }

    private static boolean containsControlOrReplacement(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\uFFFD' || (c < 0x20 && c != '\n' && c != '\r' && c != '\t')) return true;
        }
        return false;
    }

    private static String normalizeForComparison(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            int type = Character.getType(cp);
            if (Character.isLetterOrDigit(cp) || type == Character.OTHER_LETTER) {
                sb.appendCodePoint(Character.toLowerCase(cp));
            }
            i += Character.charCount(cp);
        }
        return sb.toString();
    }

    private static int countDistinctNormalizedTitles(List<String> titles) {
        if (titles == null || titles.isEmpty()) return 0;
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (String title : titles) {
            String t = safe(title).toLowerCase(java.util.Locale.ROOT);
            if (!t.isEmpty()) seen.add(t);
        }
        return seen.size();
    }

    private static boolean isOnlyGenericAppTitle(String app, List<String> titles) {
        if (titles == null || titles.isEmpty()) return true;
        String normApp = safe(app).toLowerCase(java.util.Locale.ROOT);
        for (String title : titles) {
            String t = safe(title).toLowerCase(java.util.Locale.ROOT);
            if (!t.isEmpty() && !t.equals(normApp)) return false;
        }
        return true;
    }

    static int displayUnits(String s) {
        if (s == null || s.isEmpty()) return 0;
        int units = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            units += cp <= 0x7F ? 1 : 2;
            i += Character.charCount(cp);
        }
        return units;
    }

    /** Clips prose preferably at a natural clause boundary when it exceeds {@code maxUnits}. */
    static String clipNatural(String s, int maxUnits) {
        if (s == null || maxUnits <= 0) return "";
        if (displayUnits(s) <= maxUnits) return s;
        String hard = clipDisplayWidth(s, maxUnits);
        String body = hard.endsWith("…") ? hard.substring(0, hard.length() - 1) : hard;
        int minCut = body.length() * 6 / 10;
        for (int i = body.length() - 1; i >= minCut; i--) {
            char c = body.charAt(i);
            if (c == ',' && i > 0 && i + 1 < s.length()
                    && isAsciiDigit(s.charAt(i - 1)) && isAsciiDigit(s.charAt(i + 1))) {
                // Never treat a thousands separator (e.g. "1,288.00") as a clause break.
                continue;
            }
            if (c == '。' || c == '；' || c == '，' || c == '、' || c == ';' || c == ',') {
                String trimmed = body.substring(0, i).trim();
                if (!trimmed.isEmpty()) return trimmed;
            }
        }
        return hard;
    }

    /** Surrogate-safe clipping by visual width (ASCII = 1 unit, CJK/wide = 2 units). */
    static String clipDisplayWidth(String s, int maxUnits) {
        if (s == null || maxUnits <= 0) return "";
        if (displayUnits(s) <= maxUnits) return s;
        int limit = Math.max(2, maxUnits - 2);
        int units = 0;
        int end = 0;
        while (end < s.length()) {
            int cp = s.codePointAt(end);
            int w = cp <= 0x7F ? 1 : 2;
            if (units + w > limit) break;
            units += w;
            end += Character.charCount(cp);
        }
        // Avoid slicing right through an ASCII number, amount, time, or code token (e.g. "1,288.00" or "382911").
        if (end > 0 && end < s.length()
                && isAsciiTokenChar(s, end - 1) && isAsciiTokenChar(s, end)) {
            int tokenStart = end - 1;
            while (tokenStart > 0 && isAsciiTokenChar(s, tokenStart - 1)) {
                tokenStart--;
            }
            if (tokenStart > 0 && tokenStart >= end * 7 / 10) {
                end = tokenStart;
            }
        }
        return s.substring(0, end).stripTrailing() + "…";
    }

    private static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isAsciiTokenChar(String s, int idx) {
        char c = s.charAt(idx);
        if (isAsciiDigit(c) || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || c == '.' || c == '-' || c == ':') {
            return true;
        }
        return c == ',' && idx > 0 && idx + 1 < s.length()
                && isAsciiDigit(s.charAt(idx - 1)) && isAsciiDigit(s.charAt(idx + 1));
    }

    /** Matches echoed prompt headers like "应用「Shell」的通知摘要：" or standalone "通知摘要". */
    private static final java.util.regex.Pattern ECHOED_APP_HEADER =
            java.util.regex.Pattern.compile(
                    "^(?:应用\\s*[「《\"'\\[][^」》\"'\\]]+[」》\"'\\]]\\s*的?\\s*(?:最新)?通知(?:摘要|总结|概括)?"
                    + "|(?:通知)?(?:摘要|总结|概括|要点))(?:\\s*[:：；;，,]+\\s*|\\s*$)");

    private static String cleanSingleSegment(String line, java.util.regex.Pattern echoedPrefix) {
        if (line == null) return "";
        String s = line.replaceAll("[ \\t\\f\\x0B]+", " ").trim();
        s = stripOuterQuotes(s);
        s = echoedPrefix.matcher(s).replaceFirst("").trim();
        s = LEADING_BULLET.matcher(s).replaceFirst("").trim();
        s = ECHOED_APP_HEADER.matcher(s).replaceFirst("").trim();
        for (String p : new String[] {"概括:", "概括：", "摘要:", "摘要：", "总结:", "总结：", "要点:", "要点：", "AI摘要:", "AI摘要：", "AI 摘要:", "AI 摘要："}) {
            if (s.startsWith(p)) {
                s = s.substring(p.length()).trim();
                break;
            }
        }
        s = stripOuterQuotes(s);
        s = TRAILING_LOOSE_PUNCT.matcher(s).replaceAll("").trim();
        return s;
    }

    private static String stripThinkAndTags(String s) {
        int close = s.lastIndexOf("</think");
        if (close >= 0) {
            int gt = s.indexOf('>', close);
            s = gt >= 0 ? s.substring(gt + 1) : "";
        } else if (s.trim().startsWith("<think")) {
            return ""; // reasoning only, no answer
        }
        return untag(s).trim();
    }

    private static String stripOuterQuotes(String s) {
        if (s.length() >= 2) {
            char f = s.charAt(0), l = s.charAt(s.length() - 1);
            if ((f == '「' && l == '」') || (f == '《' && l == '》')
                    || (f == '"' && l == '"') || (f == '\'' && l == '\'')) {
                return s.substring(1, s.length() - 1).trim();
            }
        }
        return s;
    }

    /** Strips think blocks / wrapping quotes, squeezes whitespace, caps length. */
    private static String clean(String s, int max) {
        if (s == null) return "";
        s = stripThinkAndTags(s).replaceAll("\\s+", " ").trim();
        s = stripOuterQuotes(s);
        for (String p : new String[] {"概括:", "概括：", "摘要:", "摘要：", "总结:", "总结："}) {
            if (s.startsWith(p)) {
                s = s.substring(p.length());
                break;
            }
        }
        s = s.trim();
        return s.length() > max ? LlmEngine.clip(s, max - 1) + "…" : s;
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    /** Removes notif delimiter tags from source text and model output. */
    private static String untag(String s) {
        return NOTIF_TAG.matcher(s).replaceAll("");
    }

    /** Prefers the caller-resolved app label (system_server can see every package); falls back to the package tail. */
    private static String appLabel(Bundle input) {
        String label = input.getString(IN_APP_LABEL);
        label = label == null ? "" : untag(label).replaceAll("\\s+", " ").trim();
        if (label.length() > 16) label = LlmEngine.clip(label, 16);
        return label.isEmpty() ? appName(input.getString(IN_PACKAGE)) : label;
    }

    private static String appName(String packageName) {
        if (packageName == null || packageName.isEmpty()) return "应用";
        int dot = packageName.lastIndexOf('.');
        String name = dot >= 0 ? packageName.substring(dot + 1) : packageName;
        return name.isEmpty() ? "应用" : name;
    }

    private static Bundle retryReply() {
        Bundle result = new Bundle();
        result.putString(OUT_STATUS, MiMoProtocol.STATUS_RETRY);
        return result;
    }

    private static final class GenerationBudget {
        boolean retryNeeded;
        final boolean onlineEnabled;
        private final long deadlineElapsedMs = safeDeadlineElapsed();

        GenerationBudget(OnlineRouter.Session route) {
            onlineEnabled = route != null && route.receipt() > 0;
        }

        long remainingMs() {
            return Math.max(0L, deadlineElapsedMs - SystemClock.elapsedRealtime());
        }

        private static long safeDeadlineElapsed() {
            long now = SystemClock.elapsedRealtime();
            return now > Long.MAX_VALUE - MIMO_GENERATION_TIMEOUT_MS
                    ? Long.MAX_VALUE : now + MIMO_GENERATION_TIMEOUT_MS;
        }
    }

    private static Bundle error(String reason) {
        Bundle out = new Bundle();
        out.putString(OUT_STATUS, STATUS_ERROR);
        out.putString("reason", reason);
        return out;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection,
            String[] selectionArgs) { return 0; }
}
