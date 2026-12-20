package io.github.internetbugs.localainotif;

import android.app.Activity;
import android.app.BroadcastOptions;
import android.app.StatusBarManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.io.File;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity implements ModelDownloadManager.Listener {
    private static final Executor OPTION_IO = Executors.newSingleThreadExecutor();
    private static final String SYSTEM_SETTINGS_TITLE = "端侧AI通知总结";
    private static final String STATE_PRIORITY_ENABLED = "state_priority_enabled";
    private static final String STATE_GROUP_SUMMARY = "state_group_summary";
    private static final String STATE_RECAP_SCREEN_ON = "state_recap_screen_on";
    private static final String STATE_RECAP_MIN_LENGTH = "state_recap_min_length";
    private static final String STATE_REDUCE_ENABLED = "state_reduce_enabled";
    private static final String STATE_REDUCE_LOCK_ONLY = "state_reduce_lock_only";
    private static final String STATE_ALWAYS_LOAD_MODEL = "state_always_load_model";
    private static final String STATE_GLOW_STYLE = "state_glow_style";

    private HyperSettingsUi.Palette mPalette;
    private HyperSettingsUi.SummaryPreviewView mSummaryPreview;
    private HyperSettingsUi.RecapPreviewView mRecapPreview;
    private HyperSettingsUi.PriorityPreviewView mPriorityPreview;
    private HyperSettingsUi.ReducePreviewView mReducePreview;
    private HyperSettingsUi.SwitchRowParts mSummaryRow;
    private HyperSettingsUi.NavRowParts mSummaryAdvancedRow;
    private HyperSettingsUi.SwitchRowParts mRecapRow;
    private HyperSettingsUi.SwitchRowParts mRecapScreenOnRow;
    private HyperSettingsUi.NavRowParts mRecapMinLengthRow;
    private HyperSettingsUi.SwitchRowParts mPriorityRow;
    private HyperSettingsUi.SwitchRowParts mPromotionRow;
    private HyperSettingsUi.PromotionPreviewView mPromotionPreview;
    private HyperSettingsUi.PageShell mPage;
    private View mPromotionHeading;
    private HyperSettingsUi.SwitchRowParts mReduceRow;
    private HyperSettingsUi.SwitchRowParts mReduceLockOnlyRow;
    private HyperSettingsUi.SwitchRowParts mReduceIconsRow;
    private HyperSettingsUi.SwitchRowParts mReduceSoundsRow;
    private HyperSettingsUi.SwitchRowParts mReduceVolumeRow;
    private HyperSettingsUi.NavRowParts mReduceTileRow;
    private HyperSettingsUi.NavRowParts mOnlineApiRow;
    private HyperSettingsUi.SwitchRowParts mDisableReduceLockscreenRow;
    private boolean mDisableReduceLockscreenBusy;
    private HyperSettingsUi.NavRowParts mMnnBackendRow;
    private HyperSettingsUi.NavRowParts mModelRow;
    private HyperSettingsUi.NavRowParts mBackendRow;
    private HyperSettingsUi.SwitchRowParts mAlwaysLoadRow;
    private HyperSettingsUi.NavRowParts mGlowStyleRow;
    private ModelDownloadManager mDownloadManager;

    private boolean mSummaryBusy;
    private boolean mRecapBusy;
    private boolean mRecapMinLengthBusy;
    private boolean mPriorityBusy;
    private boolean mReduceBusy;
    private boolean mReduceVolumeBusy;
    private int mVolumeRequestSequence;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private Runnable mVolumeRequestTimeout;
    private boolean mAlwaysLoadBusy;
    private boolean mMnnBackendBusy;
    private String mMnnBackend = Config.DEFAULT_MNN_BACKEND;
    private boolean mBackendBusy;
    private boolean mGlowStyleBusy;
    private int mRecapMinLength = Config.DEFAULT_RECAP_MIN_LENGTH;
    private String mInferenceBackend = Config.DEFAULT_INFERENCE_BACKEND;
    private HyperSettingsUi.NavRowParts inkRow;
    private boolean inkActive, inkBusy;
    private String mGlowStyle = Config.DEFAULT_GLOW_STYLE;
    private boolean mEngineReceiverRegistered;
    private boolean mReduceReceiverRegistered;
    private Bundle mLastConfig;
    private ModelCatalog.ActiveSize mActiveSize;

    private final BroadcastReceiver mEngineStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!isFinishing() && !isDestroyed()) {
                refreshConfigFromProvider();
            }
        }
    };

    private final BroadcastReceiver mReduceStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (isFinishing() || isDestroyed()) return;
            boolean active = intent.getBooleanExtra(ReduceInterruptions.EXTRA_ACTIVE, false);
            boolean lockOnly = intent.getBooleanExtra(
                    ReduceInterruptions.EXTRA_LOCK_SCREEN_ONLY, Config.DEFAULT_REDUCE_LOCK_SCREEN_ONLY);
            if (!mReduceBusy) {
                setReduceVisual(active, true);
            }
            if (mReduceLockOnlyRow != null && mReduceLockOnlyRow.row.isClickable()) {
                mReduceLockOnlyRow.toggle.setChecked(lockOnly, true);
            }
            if (mReduceVolumeRow != null && !mReduceVolumeBusy
                    && intent.hasExtra(Config.KEY_REDUCE_VOLUME_SHORTCUT)) {
                mReduceVolumeRow.toggle.setChecked(intent.getBooleanExtra(
                        Config.KEY_REDUCE_VOLUME_SHORTCUT, Config.DEFAULT_REDUCE_VOLUME_SHORTCUT), true);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        boolean isDark = HyperSettingsUi.applyTheme(this);
        super.onCreate(savedInstanceState);
        DiagnosticLog.initProcess("app");
        DiagnosticLog.enableFileSink(this, "app.log");

        mPalette = HyperSettingsUi.Palette.of(isDark);
        HyperSettingsUi.configureEdgeToEdge(this, mPalette);
        boolean initialPromotion = savedInstanceState != null
                ? savedInstanceState.getBoolean(Config.KEY_PROMOTION_FILTER, Config.DEFAULT_PROMOTION_FILTER)
                : Config.DEFAULT_PROMOTION_FILTER;
        if (!Config.MIMO_ONLY) {
            mDownloadManager = ModelDownloadManager.getInstance(this);
        }

        boolean initialPriority = savedInstanceState != null
                ? savedInstanceState.getBoolean(STATE_PRIORITY_ENABLED, Config.DEFAULT_PRIORITY_ENABLED)
                : Config.DEFAULT_PRIORITY_ENABLED;
        boolean initialSummary = savedInstanceState != null
                ? savedInstanceState.getBoolean(STATE_GROUP_SUMMARY, Config.DEFAULT_GROUP_SUMMARY)
                : Config.DEFAULT_GROUP_SUMMARY;
        boolean initialReduce = savedInstanceState != null
                ? savedInstanceState.getBoolean(STATE_REDUCE_ENABLED, Config.DEFAULT_REDUCE_ENABLED)
                : Config.DEFAULT_REDUCE_ENABLED;
        boolean initialReduceLockOnly = savedInstanceState != null
                ? savedInstanceState.getBoolean(STATE_REDUCE_LOCK_ONLY, Config.DEFAULT_REDUCE_LOCK_SCREEN_ONLY)
                : Config.DEFAULT_REDUCE_LOCK_SCREEN_ONLY;
        boolean initialAlwaysLoad = !Config.MIMO_ONLY && (savedInstanceState != null
                ? savedInstanceState.getBoolean(STATE_ALWAYS_LOAD_MODEL, Config.DEFAULT_ALWAYS_LOAD_MODEL)
                : Config.DEFAULT_ALWAYS_LOAD_MODEL);
        boolean initialRecap = savedInstanceState != null
                ? savedInstanceState.getBoolean(Config.KEY_NOTIFICATION_RECAP, Config.DEFAULT_NOTIFICATION_RECAP)
                : Config.DEFAULT_NOTIFICATION_RECAP;
        boolean initialRecapScreenOn = savedInstanceState != null
                ? savedInstanceState.getBoolean(STATE_RECAP_SCREEN_ON, Config.DEFAULT_RECAP_SCREEN_ON)
                : Config.DEFAULT_RECAP_SCREEN_ON;
        mRecapMinLength = savedInstanceState != null
                ? Config.sanitizeRecapMinLength(
                        savedInstanceState.getInt(STATE_RECAP_MIN_LENGTH, Config.DEFAULT_RECAP_MIN_LENGTH))
                : Config.DEFAULT_RECAP_MIN_LENGTH;
        mInferenceBackend = savedInstanceState != null
                ? Config.sanitizeInferenceBackend(savedInstanceState.getString(
                        Config.KEY_INFERENCE_BACKEND, Config.DEFAULT_INFERENCE_BACKEND))
                : Config.DEFAULT_INFERENCE_BACKEND;
        mGlowStyle = savedInstanceState != null
                ? Config.sanitizeGlowStyle(savedInstanceState.getString(STATE_GLOW_STYLE, Config.DEFAULT_GLOW_STYLE))
                : Config.DEFAULT_GLOW_STYLE;
        GlowStyle.setCurrent(mGlowStyle);

        setContentView(buildContentView(
                initialPriority, initialSummary,
                initialRecap, initialRecapScreenOn,
                initialReduce, initialReduceLockOnly,
                savedInstanceState != null && savedInstanceState.getBoolean(Config.KEY_REDUCE_FILTER_ICONS),
                savedInstanceState != null && savedInstanceState.getBoolean(Config.KEY_REDUCE_NORMAL_SOUNDS),
                savedInstanceState == null || savedInstanceState.getBoolean(
                        Config.KEY_REDUCE_VOLUME_SHORTCUT, Config.DEFAULT_REDUCE_VOLUME_SHORTCUT),
                initialAlwaysLoad, initialPromotion));
        showRequestedSection(getIntent());
        refreshConfigFromProvider();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String pageTitle = resolvePageTitle(intent);
        setTitle(pageTitle);
        if (mPage != null) {
            mPage.largeTitle.setText(pageTitle);
            mPage.collapsedTitle.setText(pageTitle);
        }
        showRequestedSection(intent);
    }

    private void showRequestedSection(Intent intent) {
        if (intent == null || !Config.ACTION_PROMOTION_SETTINGS.equals(intent.getAction())) {
            return;
        }
        if (mPromotionHeading.getTop() > 0) {
            mPage.scrollView.post(() -> mPage.scrollView.scrollTo(
                    0, Math.max(0, mPromotionHeading.getTop() - dp(72))));
            return;
        }
        mPromotionHeading.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(
                    View v, int left, int top, int right, int bottom,
                    int oldLeft, int oldTop, int oldRight, int oldBottom) {
                if (top <= 0) return;
                v.removeOnLayoutChangeListener(this);
                mPage.scrollView.post(() -> mPage.scrollView.scrollTo(
                        0, Math.max(0, top - dp(72))));
            }
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (mDownloadManager != null) {
            mDownloadManager.addListener(this);
        }
        if (!mEngineReceiverRegistered) {
            registerReceiver(
                    mEngineStateReceiver,
                    new IntentFilter(Config.ACTION_ENGINE_STATE_CHANGED),
                    Context.RECEIVER_NOT_EXPORTED);
            mEngineReceiverRegistered = true;
        }
        if (!mReduceReceiverRegistered) {
            // Only system_server (which holds STATUS_BAR_SERVICE) may publish Reduce state.
            registerReceiver(
                    mReduceStateReceiver,
                    new IntentFilter(ReduceInterruptions.ACTION_STATE_CHANGED),
                    ReduceInterruptions.STATE_SENDER_PERMISSION,
                    null,
                    Context.RECEIVER_EXPORTED);
            mReduceReceiverRegistered = true;
        }
        renderModelEntry();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshConfigFromProvider();
    }

    @Override
    protected void onStop() {
        if (mEngineReceiverRegistered) {
            unregisterReceiver(mEngineStateReceiver);
            mEngineReceiverRegistered = false;
        }
        if (mReduceReceiverRegistered) {
            unregisterReceiver(mReduceStateReceiver);
            mReduceReceiverRegistered = false;
        }
        if (mDownloadManager != null) {
            mDownloadManager.removeListener(this);
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        ++mVolumeRequestSequence;
        if (mVolumeRequestTimeout != null) {
            mMainHandler.removeCallbacks(mVolumeRequestTimeout);
            mVolumeRequestTimeout = null;
        }
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(Config.KEY_PROMOTION_FILTER, mPromotionRow.toggle.isChecked());
        if (mPriorityRow != null) {
            outState.putBoolean(STATE_PRIORITY_ENABLED, mPriorityRow.toggle.isChecked());
        }
        if (mSummaryRow != null) {
            outState.putBoolean(STATE_GROUP_SUMMARY, mSummaryRow.toggle.isChecked());
        }
        if (mRecapRow != null) {
            outState.putBoolean(Config.KEY_NOTIFICATION_RECAP, mRecapRow.toggle.isChecked());
        }
        if (mRecapScreenOnRow != null) {
            outState.putBoolean(STATE_RECAP_SCREEN_ON, mRecapScreenOnRow.toggle.isChecked());
        }
        outState.putInt(STATE_RECAP_MIN_LENGTH, mRecapMinLength);
        if (mReduceRow != null) {
            outState.putBoolean(STATE_REDUCE_ENABLED, mReduceRow.toggle.isChecked());
        }
        if (mReduceLockOnlyRow != null) {
            outState.putBoolean(STATE_REDUCE_LOCK_ONLY, mReduceLockOnlyRow.toggle.isChecked());
        }
        if (mAlwaysLoadRow != null) {
            outState.putBoolean(STATE_ALWAYS_LOAD_MODEL, mAlwaysLoadRow.toggle.isChecked());
        }
        outState.putString(Config.KEY_INFERENCE_BACKEND, mInferenceBackend);
        outState.putBoolean(Config.KEY_REDUCE_FILTER_ICONS, mReduceIconsRow.toggle.isChecked());
        outState.putBoolean(Config.KEY_REDUCE_NORMAL_SOUNDS, mReduceSoundsRow.toggle.isChecked());
        outState.putBoolean(Config.KEY_REDUCE_VOLUME_SHORTCUT, mReduceVolumeRow.toggle.isChecked());
        if (mDisableReduceLockscreenRow != null) {
            outState.putBoolean(Config.KEY_DISABLE_REDUCE_LOCKSCREEN, mDisableReduceLockscreenRow.toggle.isChecked());
        }
        outState.putString(STATE_GLOW_STYLE, mGlowStyle);
    }

    @Override
    public void onDownloadStateChanged() {
        if (mDownloadManager == null || isFinishing() || isDestroyed()) return;
        renderModelEntry();
        if (mDownloadManager.getActiveSnapshot() == null) {
            refreshConfigFromProvider();
        }
    }

    private View buildContentView(
            boolean initialPriority,
            boolean initialSummary,
            boolean initialRecap,
            boolean initialRecapScreenOn,
            boolean initialReduce,
            boolean initialReduceLockOnly,
            boolean initialReduceFilterIcons,
            boolean initialReduceSounds,
            boolean initialReduceVolume,
            boolean initialAlwaysLoad, boolean initialPromotionFilter) {
        Intent launchIntent = getIntent();
        boolean showBackButton = isFromSystemSettings(launchIntent)
                || (launchIntent != null && Config.ACTION_PROMOTION_SETTINGS.equals(launchIntent.getAction()));
        String pageTitle = resolvePageTitle(launchIntent);
        setTitle(pageTitle);
        HyperSettingsUi.PageShell shell = HyperSettingsUi.buildPageShell(
                this, mPalette, pageTitle, showBackButton);
        mPage = shell;
        LinearLayout content = shell.content;

        // 1. Section: AI 摘要 (preview + toggle + subpage unified inside one 18dp squircle card)
        content.addView(HyperSettingsUi.createSmallTitle(this, mPalette, "AI 摘要", 2));

        LinearLayout summaryCard = HyperSettingsUi.createGroupCard(this, mPalette, 0);

        mSummaryPreview = new HyperSettingsUi.SummaryPreviewView(this, mPalette);
        mSummaryPreview.setSummaryEnabled(initialSummary, false);
        summaryCard.addView(HyperSettingsUi.createPreviewWrapper(this, mSummaryPreview));

        mSummaryRow = HyperSettingsUi.createSwitchRow(
                this,
                mPalette,
                "AI 摘要",
                "将同一应用的多条折叠通知汇总为简明摘要。",
                initialSummary,
                false,
                false);
        mSummaryRow.row.setOnClickListener(view -> {
            if (mSummaryBusy) return;
            boolean target = !mSummaryRow.toggle.isChecked();
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            setSummaryVisual(target, true);
            saveSummaryEnabled(target);
        });
        summaryCard.addView(mSummaryRow.row);
        summaryCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        mSummaryAdvancedRow = HyperSettingsUi.createNavRow(
                this,
                mPalette,
                "摘要触发设置",
                "亮屏时生效，超过 15 字",
                null,
                false,
                false,
                true);
        mSummaryAdvancedRow.row.setOnClickListener(v ->
                startActivity(new Intent(this, SummarySettingsActivity.class)));
        summaryCard.addView(mSummaryAdvancedRow.row);
        content.addView(summaryCard);

        // 2. Section: AI 概括 (dedicated preview + toggle + screen-on + min-length threshold)
        content.addView(HyperSettingsUi.createSmallTitle(this, mPalette, NotificationRecap.LABEL, 20));
        content.addView(buildRecapCard(initialRecap, initialRecapScreenOn));

        // 2. Section: 重要通知 (preview + toggle unified inside one 18dp squircle card)
        content.addView(HyperSettingsUi.createSmallTitle(this, mPalette, "重要通知", 20));

        LinearLayout priorityCard = HyperSettingsUi.createGroupCard(this, mPalette, 0);

        mPriorityPreview = new HyperSettingsUi.PriorityPreviewView(this, mPalette);
        mPriorityPreview.setPriorityEnabled(initialPriority, false);
        priorityCard.addView(HyperSettingsUi.createPreviewWrapper(this, mPriorityPreview));

        mPriorityRow = HyperSettingsUi.createSwitchRow(
                this,
                mPalette,
                "重要通知",
                "在锁屏和通知中心置顶显示重要通知。",
                initialPriority,
                false,
                true);
        mPriorityRow.row.setOnClickListener(view -> {
            if (mPriorityBusy) return;
            boolean target = !mPriorityRow.toggle.isChecked();
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            setPriorityVisual(target, true);
            savePriorityEnabled(target);
        });
        priorityCard.addView(mPriorityRow.row);
        content.addView(priorityCard);

        mPromotionHeading = HyperSettingsUi.createSmallTitle(this, mPalette, "噪音过滤", 20);
        content.addView(mPromotionHeading);
        content.addView(buildPromotionCard(initialPromotionFilter));

        // 3. Section: 减少干扰 (preview + master toggle + lock-screen-only + QS tile shortcut)
        content.addView(HyperSettingsUi.createSmallTitle(this, mPalette, "减少干扰", 20));

        LinearLayout reduceCard = HyperSettingsUi.createGroupCard(this, mPalette, 12);

        mReducePreview = new HyperSettingsUi.ReducePreviewView(this, mPalette);
        mReducePreview.setReduceEnabled(initialReduce, false);
        reduceCard.addView(HyperSettingsUi.createPreviewWrapper(this, mReducePreview));

        mReduceRow = HyperSettingsUi.createSwitchRow(
                this,
                mPalette,
                "减少干扰",
                "开启系统勿扰，由 AI 放行重要通知。",
                initialReduce,
                false,
                false);
        mReduceRow.row.setOnClickListener(view -> {
            if (mReduceBusy) return;
            boolean target = !mReduceRow.toggle.isChecked();
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            setReduceVisual(target, true);
            saveReduceEnabled(target);
        });
        reduceCard.addView(mReduceRow.row);
        reduceCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        mReduceLockOnlyRow = HyperSettingsUi.createSwitchRow(
                this,
                mPalette,
                "仅锁屏时生效",
                "亮屏解锁使用手机时保持正常提醒，息屏或锁屏时拦截打扰。",
                initialReduceLockOnly,
                false,
                false);
        mReduceLockOnlyRow.row.setOnClickListener(view -> {
            boolean target = !mReduceLockOnlyRow.toggle.isChecked();
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            mReduceLockOnlyRow.toggle.setChecked(target, true);
            saveSwitchOption(Config.KEY_REDUCE_LOCK_SCREEN_ONLY, target, mReduceLockOnlyRow);
        });
        reduceCard.addView(mReduceLockOnlyRow.row);
        reduceCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        mReduceIconsRow = HyperSettingsUi.createSwitchRow(this, mPalette,
                "仅显示已放行通知的图标", "隐藏未放行的通知图标。模式图标在解锁时移到左侧首位，锁屏时显示在右侧。",
                initialReduceFilterIcons, false, false);
        mReduceIconsRow.row.setOnClickListener(view -> {
            boolean target = !mReduceIconsRow.toggle.isChecked();
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            mReduceIconsRow.toggle.setChecked(target, true);
            saveSwitchOption(Config.KEY_REDUCE_FILTER_ICONS, target, mReduceIconsRow);
        });
        reduceCard.addView(mReduceIconsRow.row);
        reduceCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        mReduceSoundsRow = HyperSettingsUi.createSwitchRow(this, mPalette,
                "保留应用内声音和系统音效", "音乐、游戏和触摸音效按原设置播放。普通通知静音，重要通知放行后可响铃。",
                initialReduceSounds, false, false);
        mReduceSoundsRow.row.setOnClickListener(view -> {
            boolean target = !mReduceSoundsRow.toggle.isChecked();
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            mReduceSoundsRow.toggle.setChecked(target, true);
            saveSwitchOption(Config.KEY_REDUCE_NORMAL_SOUNDS, target, mReduceSoundsRow);
        });
        reduceCard.addView(mReduceSoundsRow.row);
        reduceCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        mReduceVolumeRow = HyperSettingsUi.createSwitchRow(this, mPalette,
                "侧边音量面板显示快捷开关", "在音量面板中显示减少干扰开关和定时。",
                initialReduceVolume, false, false);
        mReduceVolumeRow.row.setOnClickListener(view -> {
            if (mReduceVolumeBusy) return;
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            requestVolumeShortcut(!mReduceVolumeRow.toggle.isChecked(), false);
        });
        reduceCard.addView(mReduceVolumeRow.row);
        reduceCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        mReduceTileRow = HyperSettingsUi.createNavRow(
                this,
                mPalette,
                "添加到控制中心",
                "在下拉控制中心快速切换，与系统勿扰互斥。",
                "添加",
                false,
                false,
                true);
        mReduceTileRow.row.setOnClickListener(v -> requestAddReduceTile());
        reduceCard.addView(mReduceTileRow.row);
        content.addView(reduceCard);

        LinearLayout lockscreenCard = HyperSettingsUi.createGroupCard(this, mPalette, 0);
        mDisableReduceLockscreenRow = HyperSettingsUi.createSwitchRow(this, mPalette,
                "关闭锁屏修改",
                "保留系统原有的锁屏通知和手势，避免与其他锁屏模块冲突。重启系统界面后生效。",
                Config.DEFAULT_DISABLE_REDUCE_LOCKSCREEN,
                true, true);
        mDisableReduceLockscreenRow.row.setOnClickListener(v -> {
            if (mDisableReduceLockscreenBusy) return;
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            boolean target = !mDisableReduceLockscreenRow.toggle.isChecked();
            mDisableReduceLockscreenRow.toggle.setChecked(target, true);
            saveDisableReduceLockscreen(target);
        });
        lockscreenCard.addView(mDisableReduceLockscreenRow.row);
        content.addView(lockscreenCard);

        content.addView(HyperSettingsUi.createSmallTitle(this, mPalette, "在线推理", 20));
        LinearLayout onlineCard = HyperSettingsUi.createGroupCard(this, mPalette, 0);
        mOnlineApiRow = HyperSettingsUi.createNavRow(this, mPalette, "在线 API",
                "配置自选服务与敏感通知保护。", "读取中", true, true, true);
        mOnlineApiRow.row.setOnClickListener(v -> startActivity(new Intent(this, OnlineApiActivity.class)));
        onlineCard.addView(mOnlineApiRow.row);
        content.addView(onlineCard);

        // System model for MiMo-only builds; selectable local backend otherwise.
        content.addView(HyperSettingsUi.createSmallTitle(
                this, mPalette, Config.MIMO_ONLY ? "系统模型" : "本地模型", 20));
        LinearLayout modelCard = HyperSettingsUi.createGroupCard(this, mPalette, 0);
        if (!Config.MIMO_ONLY) {
            mBackendRow = HyperSettingsUi.createNavRow(
                    this,
                    mPalette,
                    "本地推理后端",
                    "用于仅本地处理，以及在线请求失败后的回退。",
                    inferenceBackendLabel(mInferenceBackend),
                    false,
                    true,
                    false);
            mBackendRow.row.setOnClickListener(v -> showInferenceBackendDialog());
            modelCard.addView(mBackendRow.row);
            modelCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));
        }

        mModelRow = HyperSettingsUi.createNavRow(
                this,
                mPalette,
                Config.MIMO_ONLY ? "系统模型状态" : "端侧模型",
                Config.MIMO_ONLY ? "正在连接 HyperOS 系统模型…" : "正在检测本地模型状态…",
                "检查中",
                true,
                false,
                false);
        modelCard.addView(mModelRow.row);

        if (!Config.MIMO_ONLY) {
            modelCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));
            mMnnBackendRow = HyperSettingsUi.createDropdownRow(
                    this,
                    mPalette,
                    "MNN 硬件后端",
                    "优先使用已验证的 NPU，异常时回退 CPU。",
                    Config.backendShortLabel(mMnnBackend),
                    false,
                    false);
            mMnnBackendRow.row.setOnClickListener(v -> showMnnBackendMenu());
            modelCard.addView(mMnnBackendRow.row);
            modelCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

            mAlwaysLoadRow = HyperSettingsUi.createSwitchRow(
                    this,
                    mPalette,
                    "始终加载 AI 模型",
                    initialAlwaysLoad
                            ? "保持模型常驻内存，通知到达时免冷启动。"
                            : "关闭时按需加载，空闲 3 分钟无推理后自动释放内存。",
                    initialAlwaysLoad,
                    false,
                    true);
            mAlwaysLoadRow.row.setOnClickListener(view -> {
                if (mAlwaysLoadBusy || mBackendBusy || Config.isMimoBackend(mInferenceBackend)) return;
                boolean target = !mAlwaysLoadRow.toggle.isChecked();
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                setAlwaysLoadVisual(target, true);
                saveAlwaysLoadModel(target);
            });
            modelCard.addView(mAlwaysLoadRow.row);
        }
        content.addView(modelCard);

        // 5. Section: 其他
        content.addView(HyperSettingsUi.createSmallTitle(this, mPalette, "其他", 20));
        LinearLayout otherCard = HyperSettingsUi.createGroupCard(this, mPalette, 0);
        mGlowStyleRow = HyperSettingsUi.createDropdownRow(
                this,
                mPalette,
                "光效风格",
                null,
                GlowStyle.displayLabel(mGlowStyle),
                true,
                false);
        mGlowStyleRow.row.setOnClickListener(v -> showGlowStyleMenu());
        otherCard.addView(mGlowStyleRow.row);
        otherCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        inkRow = HyperSettingsUi.createDropdownRow(this, mPalette, "摘要文字动效",
                "生成分组摘要和单条概括时显示", "默认扫光", false, false);
        inkRow.row.setOnClickListener(v -> showInkMenu());
        otherCard.addView(inkRow.row);
        otherCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));
        HyperSettingsUi.NavRowParts aboutRow = HyperSettingsUi.createNavRow(
                this,
                mPalette,
                "关于",
                null,
                resolveVersionDisplay(),
                false,
                false,
                true);
        aboutRow.row.setOnClickListener(v ->
                startActivity(new Intent(this, AboutActivity.class)));
        otherCard.addView(aboutRow.row);
        content.addView(otherCard);

        // 6. Footer guidance note
        content.addView(HyperSettingsUi.createFooter(
                this,
                mPalette,
                "请在 LSPosed 中启用本模块并重启设备。默认在本地识别与摘要；启用在线 API 后，符合条件的通知会发送至你配置的服务。"));

        applySummaryDependentAlpha(initialSummary);
        setInferenceBackendVisual(mInferenceBackend);
        setGlowStyleVisual(mGlowStyle, false);
        return shell.root;
    }

    private LinearLayout buildRecapCard(boolean enabled, boolean screenOn) {
        LinearLayout card = HyperSettingsUi.createGroupCard(this, mPalette, 0);

        mRecapPreview = new HyperSettingsUi.RecapPreviewView(this, mPalette);
        mRecapPreview.setRecapEnabled(enabled, false);
        card.addView(HyperSettingsUi.createPreviewWrapper(this, mRecapPreview));

        mRecapRow = HyperSettingsUi.createSwitchRow(
                this,
                mPalette,
                NotificationRecap.LABEL,
                "自动提炼单条长通知要点，展开后可查看完整原文。",
                enabled,
                false,
                false);
        mRecapRow.row.setOnClickListener(view -> {
            if (mRecapBusy) return;
            boolean target = !mRecapRow.toggle.isChecked();
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            setRecapVisual(target, true);
            saveRecapEnabled(target);
        });
        card.addView(mRecapRow.row);
        card.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        mRecapScreenOnRow = HyperSettingsUi.createSwitchRow(
                this,
                mPalette,
                "亮屏时概括",
                "关闭后仅在息屏时生成新概括，亮屏期间保持原文。",
                screenOn,
                false,
                false);
        mRecapScreenOnRow.row.setOnClickListener(view -> {
            if (!mRecapScreenOnRow.row.isClickable()) return;
            boolean target = !mRecapScreenOnRow.toggle.isChecked();
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            mRecapScreenOnRow.toggle.setChecked(target, true);
            saveSwitchOption(Config.KEY_RECAP_SCREEN_ON, target, mRecapScreenOnRow);
        });
        card.addView(mRecapScreenOnRow.row);
        card.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        mRecapMinLengthRow = HyperSettingsUi.createDropdownRow(
                this,
                mPalette,
                "触发字数门槛",
                "正文超过此字数时自动概括，英文按约 2 字母折 1 字。",
                formatRecapMinLength(mRecapMinLength),
                false,
                true);
        mRecapMinLengthRow.row.setOnClickListener(v -> showRecapMinLengthMenu());
        card.addView(mRecapMinLengthRow.row);
        return card;
    }

    private LinearLayout buildPromotionCard(boolean enabled) {
        LinearLayout card = HyperSettingsUi.createGroupCard(this, mPalette, 0);

        mPromotionPreview = new HyperSettingsUi.PromotionPreviewView(this, mPalette);
        mPromotionPreview.setPromotionEnabled(enabled, false);
        card.addView(HyperSettingsUi.createPreviewWrapper(this, mPromotionPreview));

        mPromotionRow = HyperSettingsUi.createSwitchRow(
                this,
                mPalette,
                "噪音过滤",
                "将识别出的广告收进「推广通知」，锁屏时隐藏。",
                enabled,
                false,
                true);
        mPromotionRow.row.setOnClickListener(view -> {
            if (!mPromotionRow.row.isClickable()) return;
            boolean target = !mPromotionRow.toggle.isChecked();
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            setPromotionVisual(target, true);
            saveSwitchOption(Config.KEY_PROMOTION_FILTER, target, mPromotionRow);
        });
        card.addView(mPromotionRow.row);
        return card;
    }

    private void setPromotionVisual(boolean enabled, boolean animate) {
        if (mPromotionRow != null) {
            mPromotionRow.toggle.setChecked(enabled, animate);
        }
        if (mPromotionPreview != null) {
            mPromotionPreview.setPromotionEnabled(enabled, animate);
        }
    }

    private void setSummaryVisual(boolean enabled, boolean animate) {
        if (mSummaryRow != null) {
            mSummaryRow.toggle.setChecked(enabled, animate);
        }
        if (mSummaryPreview != null) {
            mSummaryPreview.setSummaryEnabled(enabled, animate);
        }
        applySummaryDependentAlpha(enabled);
    }

    private void setRecapVisual(boolean enabled, boolean animate) {
        if (mRecapRow != null) {
            mRecapRow.toggle.setChecked(enabled, animate);
        }
        if (mRecapPreview != null) {
            mRecapPreview.setRecapEnabled(enabled, animate);
        }
    }

    private void showRecapMinLengthMenu() {
        if (mRecapMinLengthBusy || mRecapMinLengthRow == null) return;
        int selected = 1;
        for (int i = 0; i < Config.RECAP_MIN_LENGTH_OPTIONS.length; i++) {
            if (Config.RECAP_MIN_LENGTH_OPTIONS[i] == mRecapMinLength) {
                selected = i;
                break;
            }
        }
        List<HyperSettingsUi.ChoiceItem> items = Arrays.asList(
                new HyperSettingsUi.ChoiceItem("50 字"),
                new HyperSettingsUi.ChoiceItem("80 字（默认）"),
                new HyperSettingsUi.ChoiceItem("120 字"),
                new HyperSettingsUi.ChoiceItem("200 字")
        );
        HyperSettingsUi.showChoiceMenu(this, mPalette, mRecapMinLengthRow.row, items, selected, idx -> {
            if (idx < 0 || idx >= Config.RECAP_MIN_LENGTH_OPTIONS.length) return;
            int target = Config.RECAP_MIN_LENGTH_OPTIONS[idx];
            if (target == mRecapMinLength) return;
            int previous = mRecapMinLength;
            setRecapMinLengthVisual(target);
            saveRecapMinLength(target, previous);
        });
    }

    private void setRecapMinLengthVisual(int minLength) {
        mRecapMinLength = Config.sanitizeRecapMinLength(minLength);
        if (mRecapMinLengthRow != null) {
            mRecapMinLengthRow.value.setText(formatRecapMinLength(mRecapMinLength));
            mRecapMinLengthRow.value.setVisibility(View.VISIBLE);
        }
    }

    private static String formatRecapMinLength(int minLength) {
        return Config.sanitizeRecapMinLength(minLength) + " 字";
    }

    private void setPriorityVisual(boolean enabled, boolean animate) {
        if (mPriorityRow != null) {
            mPriorityRow.toggle.setChecked(enabled, animate);
        }
        if (mPriorityPreview != null) {
            mPriorityPreview.setPriorityEnabled(enabled, animate);
        }
    }

    private void setReduceVisual(boolean enabled, boolean animate) {
        if (mReduceRow != null) {
            mReduceRow.toggle.setChecked(enabled, animate);
        }
        if (mReducePreview != null) {
            mReducePreview.setReduceEnabled(enabled, animate);
        }
        renderReduceSubtitle();
    }

    private void renderReduceSubtitle() {
        if (mReduceRow == null) return;
        if (mLastConfig == null) {
            mReduceRow.summary.setText("开启系统勿扰，推理可用时由 AI 放行重要通知。");
        } else if (mLastConfig.getBoolean(OnlineApi.AVAILABLE)) {
            mReduceRow.summary.setText("开启系统勿扰，按在线 API 设置由 AI 判断是否放行重要通知。");
        } else if (!mLastConfig.getBoolean(Config.KEY_MODEL_READY)
                && !mLastConfig.getBoolean(MiMoProtocol.KEY_CAN_ENQUEUE)) {
            mReduceRow.summary.setText(Config.isMimoBackend(mInferenceBackend)
                    ? "使用系统勿扰规则。系统 MiMo 就绪后可智能放行重要通知。"
                    : "使用系统勿扰规则。下载本地模型或启用在线 API 后可智能放行重要通知。");
        } else {
            mReduceRow.summary.setText("开启系统勿扰，由 AI 放行重要通知。");
        }
    }

    private void requestAddReduceTile() {
        StatusBarManager sbm = getSystemService(StatusBarManager.class);
        if (sbm == null) {
            Toast.makeText(this, "请在控制中心编辑页面手动添加「减少干扰」", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            sbm.requestAddTileService(
                    new ComponentName(this, ReduceInterruptionsTileService.class),
                    "减少干扰",
                    ReduceInterruptions.createTileIcon(this),
                    getMainExecutor(),
                    resultCode -> {
                        if (isFinishing() || isDestroyed()) return;
                        if (resultCode == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED) {
                            Toast.makeText(this, "已添加到控制中心", Toast.LENGTH_SHORT).show();
                        } else if (resultCode == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                            Toast.makeText(this, "控制中心已包含「减少干扰」开关", Toast.LENGTH_SHORT).show();
                        } else if (resultCode != StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED) {
                            Toast.makeText(this, "请在控制中心编辑页面手动添加「减少干扰」", Toast.LENGTH_SHORT).show();
                        }
                    });
        } catch (RuntimeException e) {
            Toast.makeText(this, "请在控制中心编辑页面手动添加「减少干扰」", Toast.LENGTH_SHORT).show();
        }
    }

    private void setAlwaysLoadVisual(boolean enabled, boolean animate) {
        if (mAlwaysLoadRow != null) {
            mAlwaysLoadRow.toggle.setChecked(enabled, animate);
        }
        renderAlwaysLoadSubtitle(enabled);
    }

    private void showInferenceBackendDialog() {
        if (Config.MIMO_ONLY || mBackendBusy) return;
        int selected = Config.isMimoBackend(mInferenceBackend) ? 0 : 1;
        List<HyperSettingsUi.ChoiceItem> items = Arrays.asList(
                new HyperSettingsUi.ChoiceItem(
                        "小米 MiMo（系统模型）",
                        "使用 HyperOS 内置模型，无需另行下载模型"),
                new HyperSettingsUi.ChoiceItem(
                        "MNN 本地模型",
                        "使用模块私有目录中下载的本地模型")
        );
        HyperSettingsUi.showChoiceMenu(this, mPalette, mBackendRow.row, items, selected, index -> {
            String target = index == 0
                    ? Config.INFERENCE_BACKEND_MIMO : Config.INFERENCE_BACKEND_MNN;
            if (target.equals(mInferenceBackend)) return;
            String previous = mInferenceBackend;
            setInferenceBackendVisual(target);
            saveInferenceBackend(target, previous);
        });
    }

    private void setInferenceBackendVisual(String backend) {
        mInferenceBackend = Config.sanitizeInferenceBackend(backend);
        if (mMnnBackendRow != null) mMnnBackendRow.row.setVisibility(Config.isMimoBackend(mInferenceBackend) ? View.GONE : View.VISIBLE);
        if (mBackendRow != null) {
            mBackendRow.value.setText(inferenceBackendLabel(mInferenceBackend));
            mBackendRow.value.setVisibility(View.VISIBLE);
        }
        renderModelEntry();
        renderAlwaysLoadSubtitle(mAlwaysLoadRow != null && mAlwaysLoadRow.toggle.isChecked());
        renderReduceSubtitle();
    }

    private static String inferenceBackendLabel(String backend) {
        return Config.isMimoBackend(backend)
                ? "小米 MiMo（系统模型）" : "MNN 本地模型";
    }

    private void saveInferenceBackend(String target, String previous) {
        mBackendBusy = true;
        if (mBackendRow != null) mBackendRow.row.setClickable(false);
        renderAlwaysLoadSubtitle(mAlwaysLoadRow != null && mAlwaysLoadRow.toggle.isChecked());
        Bundle input = new Bundle();
        input.putString(Config.KEY_INFERENCE_BACKEND, target);
        HyperSettingsUi.saveConfigAsync(this, OPTION_IO, null, input,
                result -> {
                    mBackendBusy = false;
                    if (mBackendRow != null) mBackendRow.row.setClickable(true);
                    applyConfigBundle(result, true);
                },
                () -> {
                    mBackendBusy = false;
                    if (mBackendRow != null) mBackendRow.row.setClickable(true);
                    setInferenceBackendVisual(previous);
                },
                "无法保存推理后端设置");
    }

    private void showMnnBackendMenu() {
        if (mMnnBackendBusy || mMnnBackendRow == null) return;
        int selected = 0;
        for (int i = 0; i < Config.MNN_BACKEND_OPTIONS.length; i++) {
            if (Config.MNN_BACKEND_OPTIONS[i].equals(mMnnBackend)) {
                selected = i;
                break;
            }
        }
        int hexArch = mLastConfig != null ? mLastConfig.getInt(Config.KEY_HEXAGON_ARCH, 0) : 0;
        boolean hexSupported = mLastConfig != null
                && mLastConfig.getBoolean(Config.KEY_HEXAGON_SUPPORTED, false);
        boolean hexExperimental = hexSupported && hexArch > 0
                && !Config.isHexagonAutoVerified(hexArch);
        String autoDesc = hexExperimental
                ? String.format(java.util.Locale.ROOT,
                        "当前 Hexagon v%02x 默认跳过 NPU，优先使用 Vulkan GPU 和 CPU", hexArch)
                : "已验证的 NPU 异常时回退 CPU，其他平台优先尝试 Vulkan GPU";
        String hexTitle = hexSupported && hexArch > 0
                ? String.format(java.util.Locale.ROOT, "Hexagon NPU (v%02x)", hexArch)
                : "Hexagon NPU";
        String hexDesc;
        if (hexExperimental) {
            hexDesc = "实验性支持，异常或超时后回退 CPU";
        } else if (hexSupported) {
            hexDesc = "优先使用高通 NPU，连续超时后暂用 CPU 并自动重试";
        } else {
            hexDesc = "当前设备不支持，选择后将使用 CPU";
        }
        List<HyperSettingsUi.ChoiceItem> items = Arrays.asList(
                new HyperSettingsUi.ChoiceItem("自动（推荐）", autoDesc),
                new HyperSettingsUi.ChoiceItem(hexTitle, hexDesc),
                new HyperSettingsUi.ChoiceItem(
                        "Vulkan GPU",
                        "使用 GPU 计算加速，不可用或异常时自动回退 CPU"),
                new HyperSettingsUi.ChoiceItem(
                        "CPU",
                        "仅使用处理器推理，兼容全部设备")
        );
        HyperSettingsUi.showChoiceMenu(this, mPalette, mMnnBackendRow.row, items, selected, idx -> {
            if (idx < 0 || idx >= Config.MNN_BACKEND_OPTIONS.length) return;
            String target = Config.MNN_BACKEND_OPTIONS[idx];
            String fallback = mLastConfig != null
                    ? mLastConfig.getString(Config.KEY_BACKEND_FALLBACK_REASON, "")
                    : "";
            if (target.equals(mMnnBackend) && fallback.isEmpty()) return;
            String previous = mMnnBackend;
            setMnnBackendVisual(target);
            saveMnnBackend(target, previous);
        });
    }

    private void setMnnBackendVisual(String backend) {
        mMnnBackend = Config.sanitizeMnnBackend(backend);
        if (mMnnBackendRow != null) {
            mMnnBackendRow.value.setText(Config.backendShortLabel(mMnnBackend));
            mMnnBackendRow.value.setVisibility(View.VISIBLE);
        }
        renderMnnBackendSubtitle();
    }

    private void saveMnnBackend(String target, String previous) {
        mMnnBackendBusy = true;
        if (mMnnBackendRow != null) mMnnBackendRow.row.setClickable(false);
        Bundle input = new Bundle();
        input.putString(Config.KEY_MNN_BACKEND, target);
        HyperSettingsUi.saveConfigAsync(this, OPTION_IO, null, input,
                finalResult -> {
                    mMnnBackendBusy = false;
                    if (mMnnBackendRow != null) mMnnBackendRow.row.setClickable(true);
                    applyConfigBundle(finalResult, true);
                },
                () -> {
                    mMnnBackendBusy = false;
                    if (mMnnBackendRow != null) mMnnBackendRow.row.setClickable(true);
                    setMnnBackendVisual(previous);
                },
                "无法保存推理后端设置");
    }

    private void renderMnnBackendSubtitle() {
        if (mMnnBackendRow == null) return;
        boolean engineLoaded = mLastConfig != null && mLastConfig.getBoolean(Config.KEY_ENGINE_LOADED, false);
        boolean engineLoading = mLastConfig != null && mLastConfig.getBoolean(Config.KEY_ENGINE_LOADING, false);
        String active = mLastConfig != null ? mLastConfig.getString(Config.KEY_ACTIVE_BACKEND, "") : "";
        int hexArch = mLastConfig != null ? mLastConfig.getInt(Config.KEY_HEXAGON_ARCH, 0) : 0;
        String fallback = mLastConfig != null
                ? mLastConfig.getString(Config.KEY_BACKEND_FALLBACK_REASON, "")
                : "";

        String subtitle;
        if (engineLoading) {
            subtitle = "正在初始化推理后端…";
        } else if (engineLoaded && !active.isEmpty()) {
            String activeLabel = Config.formatActiveBackendLabel(active, hexArch);
            subtitle = fallback.isEmpty()
                    ? "当前使用 " + activeLabel
                    : "当前使用 " + activeLabel + "（" + fallback + "）";
        } else if (!fallback.isEmpty()) {
            subtitle = fallback + "，下次推理将自动回退。";
        } else {
            subtitle = switch (mMnnBackend) {
                case Config.BACKEND_HEXAGON -> (mLastConfig != null
                        && mLastConfig.getBoolean(Config.KEY_HEXAGON_SUPPORTED, false)
                        && hexArch > 0)
                        ? String.format(java.util.Locale.ROOT,
                                "已选择 Hexagon NPU (v%02x)，异常或超时自动回退。", hexArch)
                        : "优先尝试高通 Hexagon NPU，不可用或超时自动回退。";
                case Config.BACKEND_VULKAN -> "使用 Vulkan GPU 加速，不可用时自动回退 CPU。";
                case Config.BACKEND_CPU -> "仅使用 CPU 推理，兼容全部设备。";
                default -> "优先使用已验证的 NPU，异常时回退 CPU。";
            };
        }
        mMnnBackendRow.summary.setText(subtitle);
        mMnnBackendRow.summary.setVisibility(View.VISIBLE);
    }

    private void showInkMenu() {
        if (inkBusy) return;
        List<HyperSettingsUi.ChoiceItem> items = Arrays.asList(
                new HyperSettingsUi.ChoiceItem("默认扫光", "沿用当前光效风格"),
                new HyperSettingsUi.ChoiceItem("字面反光", "仅在生成时沿原文字形循环扫光，结果动效不变"));
        HyperSettingsUi.showChoiceMenu(this, mPalette, inkRow.row, items, inkActive ? 1 : 0, index -> {
            if (inkBusy || (index == 1) == inkActive) return;
            inkBusy = true;
            Bundle input = new Bundle();
            input.putBoolean(Config.KEY_INK_SHIMMER, index == 1);
            saveVisualConfig(input, () -> inkBusy = false, null, "无法保存摘要文字动效");
        });
    }

    private void showGlowStyleMenu() {
        if (mGlowStyleBusy || mGlowStyleRow == null) return;
        int selected = Config.isXiaoAiGlow(mGlowStyle) ? 0 : 1;
        List<HyperSettingsUi.ChoiceItem> items = Arrays.asList(
                new HyperSettingsUi.ChoiceItem(
                        "超级小爱流光",
                        "暖橙、粉红与电光紫蓝霓虹光效"),
                new HyperSettingsUi.ChoiceItem(
                        "星云极光",
                        "经典天青、晴空蓝与冰紫液态玻璃")
        );
        HyperSettingsUi.showChoiceMenu(this, mPalette, mGlowStyleRow.row, items, selected, index -> {
            String target = index == 0 ? Config.GLOW_STYLE_XIAOAI : Config.GLOW_STYLE_NEBULA;
            if (target.equals(mGlowStyle)) return;
            String previous = mGlowStyle;
            setGlowStyleVisual(target, true);
            saveGlowStyle(target, previous);
        });
    }

    private void setGlowStyleVisual(String style, boolean replayDemo) {
        String normalized = Config.sanitizeGlowStyle(style);
        mGlowStyle = normalized;
        GlowStyle.setCurrent(normalized);
        if (mGlowStyleRow != null) {
            mGlowStyleRow.value.setText(GlowStyle.displayLabel(normalized));
            mGlowStyleRow.value.setVisibility(View.VISIBLE);
        }
        boolean xiaoAi = Config.isXiaoAiGlow(normalized);
        if (mSummaryPreview != null) mSummaryPreview.setGlowStyle(xiaoAi, replayDemo);
        if (mRecapPreview != null) mRecapPreview.setGlowStyle(xiaoAi, replayDemo);
        if (mPriorityPreview != null) mPriorityPreview.setGlowStyle(xiaoAi, replayDemo);
        if (mReducePreview != null) mReducePreview.setGlowStyle(xiaoAi, replayDemo);
        if (mPromotionPreview != null) mPromotionPreview.setGlowStyle(xiaoAi, replayDemo);
    }

    private void saveGlowStyle(String target, String previous) {
        mGlowStyleBusy = true;
        if (mGlowStyleRow != null) mGlowStyleRow.row.setClickable(false);
        Bundle input = new Bundle();
        input.putString(Config.KEY_GLOW_STYLE, target);
        saveVisualConfig(input, () -> {
            mGlowStyleBusy = false;
            if (mGlowStyleRow != null) mGlowStyleRow.row.setClickable(true);
        }, () -> setGlowStyleVisual(previous, false), "无法保存光效风格设置");
    }

    /** A visual save returns its committed pair; never use it as a full model/config snapshot. */
    private void saveVisualConfig(Bundle delta, Runnable clearBusy, Runnable rollback, String errorToast) {
        OPTION_IO.execute(() -> {
            Bundle reply = null;
            try {
                reply = getContentResolver().call(HyperSettingsUi.PROVIDER, VisualSettings.METHOD_SET,
                        null, delta);
            } catch (RuntimeException ignored) {}
            Bundle saved = reply;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                clearBusy.run();
                if (saved == null || !"0".equals(saved.getString("status"))
                        || !saved.containsKey(Config.KEY_INK_SHIMMER)
                        || saved.getString(Config.KEY_GLOW_STYLE) == null) {
                    if (rollback != null) rollback.run();
                    Toast.makeText(this, errorToast, Toast.LENGTH_SHORT).show();
                    return;
                }
                if (mLastConfig != null) {
                    mLastConfig.putBoolean(Config.KEY_INK_SHIMMER, saved.getBoolean(Config.KEY_INK_SHIMMER));
                    mLastConfig.putString(Config.KEY_GLOW_STYLE, saved.getString(Config.KEY_GLOW_STYLE));
                }
                applyVisualRows(saved);
            });
        });
    }

    private void applySummaryDependentAlpha(boolean summaryEnabled) {
        if (mSummaryAdvancedRow != null) {
            float alpha = summaryEnabled ? 1.0f : 0.62f;
            mSummaryAdvancedRow.title.setAlpha(alpha);
            mSummaryAdvancedRow.summary.setAlpha(alpha);
        }
    }

    private void refreshConfigFromProvider() {
        refreshConfigFromProvider(false);
    }

    private void refreshConfigFromProvider(boolean animate) {
        OPTION_IO.execute(() -> {
            Bundle config = null;
            try {
                config = getContentResolver().call(HyperSettingsUi.PROVIDER, "get_config", null, null);
            } catch (RuntimeException ignored) {
            }
            Bundle result = config;
            ModelCatalog.ActiveSize size = Config.MIMO_ONLY
                    ? null : ModelCatalog.ActiveSize.read(result);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (result != null) {
                    mActiveSize = size;
                    applyConfigBundle(result, animate);
                } else {
                    renderModelEntry();
                    if (mLastConfig == null) renderOnlineApiEntry();
                }
            });
        });
    }

    private void saveBooleanToggle(
            String key,
            boolean target,
            HyperSettingsUi.SwitchRowParts row,
            Runnable clearBusy,
            Runnable rollback,
            String errorToast) {
        if (row != null) row.row.setClickable(false);
        Bundle input = new Bundle();
        input.putBoolean(key, target);
        HyperSettingsUi.saveConfigAsync(this, OPTION_IO, null, input,
                finalResult -> {
                    clearBusy.run();
                    if (row != null) row.row.setClickable(true);
                    applyConfigBundle(finalResult, true);
                },
                () -> {
                    clearBusy.run();
                    if (row != null) row.row.setClickable(true);
                    rollback.run();
                },
                errorToast);
    }

    private void saveRecapEnabled(boolean target) {
        mRecapBusy = true;
        saveBooleanToggle(Config.KEY_NOTIFICATION_RECAP, target, mRecapRow,
                () -> mRecapBusy = false, () -> setRecapVisual(!target, true), "无法保存 AI 概括设置");
    }

    private void saveDisableReduceLockscreen(boolean target) {
        mDisableReduceLockscreenBusy = true;
        if (mDisableReduceLockscreenRow != null) mDisableReduceLockscreenRow.row.setClickable(false);
        Bundle input = new Bundle();
        input.putBoolean(Config.KEY_DISABLE_REDUCE_LOCKSCREEN, target);
        HyperSettingsUi.saveConfigAsync(this, OPTION_IO, null, input,
                result -> {
                    mDisableReduceLockscreenBusy = false;
                    if (mDisableReduceLockscreenRow != null) mDisableReduceLockscreenRow.row.setClickable(true);
                    applyConfigBundle(result, true);
                    if (result.getBoolean(Config.KEY_DISABLE_REDUCE_LOCKSCREEN, !target) == target) {
                        showSystemUiRestartDialog();
                    }
                },
                () -> {
                    mDisableReduceLockscreenBusy = false;
                    if (mDisableReduceLockscreenRow != null) {
                        mDisableReduceLockscreenRow.row.setClickable(true);
                        mDisableReduceLockscreenRow.toggle.setChecked(!target, true);
                    }
                },
                "无法保存锁屏修改设置");
    }

    private void showSystemUiRestartDialog() {
        HyperSettingsUi.showConfirmDialog(this, mPalette, "重启系统界面？",
                "设置已保存，重启系统界面后生效。重启时状态栏和导航栏会短暂消失。",
                "立即重启系统界面", false,
                this::requestSystemUiRestart);
    }

    private void requestSystemUiRestart() {
        Intent restart = new Intent(Config.ACTION_RESTART_SYSTEM_UI)
                .setPackage("com.android.systemui")
                .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY | Intent.FLAG_RECEIVER_FOREGROUND);
        Bundle options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle();
        try {
            sendOrderedBroadcast(restart, null, options, new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    if (getResultCode() != RESULT_OK) showRestartFailure();
                }
            }, mMainHandler, RESULT_CANCELED, null, null);
        } catch (RuntimeException error) {
            showRestartFailure();
        }
    }

    private void showRestartFailure() {
        if (isFinishing() || isDestroyed()) return;
        Toast.makeText(this, "设置已保存，请手动重启系统界面或手机", Toast.LENGTH_LONG).show();
    }

    private void saveRecapMinLength(int target, int previous) {
        mRecapMinLengthBusy = true;
        if (mRecapMinLengthRow != null) mRecapMinLengthRow.row.setClickable(false);
        Bundle input = new Bundle();
        input.putInt(Config.KEY_RECAP_MIN_LENGTH, target);
        HyperSettingsUi.saveConfigAsync(this, OPTION_IO, null, input,
                finalResult -> {
                    mRecapMinLengthBusy = false;
                    if (mRecapMinLengthRow != null) mRecapMinLengthRow.row.setClickable(true);
                    applyConfigBundle(finalResult, false);
                },
                () -> {
                    mRecapMinLengthBusy = false;
                    if (mRecapMinLengthRow != null) mRecapMinLengthRow.row.setClickable(true);
                    setRecapMinLengthVisual(previous);
                },
                "无法保存触发字数门槛设置");
    }

    private void saveSummaryEnabled(boolean target) {
        mSummaryBusy = true;
        saveBooleanToggle(Config.KEY_GROUP_SUMMARY, target, mSummaryRow,
                () -> mSummaryBusy = false, () -> setSummaryVisual(!target, true), "无法保存 AI 摘要设置");
    }

    private void savePriorityEnabled(boolean target) {
        mPriorityBusy = true;
        saveBooleanToggle(Config.KEY_PRIORITY_ENABLED, target, mPriorityRow,
                () -> mPriorityBusy = false, () -> setPriorityVisual(!target, true), "无法保存重要通知设置");
    }

    private void saveAlwaysLoadModel(boolean target) {
        mAlwaysLoadBusy = true;
        saveBooleanToggle(Config.KEY_ALWAYS_LOAD_MODEL, target, mAlwaysLoadRow,
                () -> mAlwaysLoadBusy = false, () -> setAlwaysLoadVisual(!target, true), "无法保存模型常驻设置");
    }

    private void saveReduceEnabled(boolean target) {
        mReduceBusy = true;
        saveBooleanToggle(Config.KEY_REDUCE_ENABLED, target, mReduceRow,
                () -> mReduceBusy = false, () -> setReduceVisual(!target, true), "无法保存减少干扰设置");
    }

    private void requestVolumeShortcut(boolean visible, boolean confirmed) {
        mReduceVolumeBusy = true;
        mReduceVolumeRow.row.setClickable(false);
        int sequence = ++mVolumeRequestSequence;
        if (mVolumeRequestTimeout != null) {
            mMainHandler.removeCallbacks(mVolumeRequestTimeout);
        }
        Runnable timeout = () -> {
            if (sequence != mVolumeRequestSequence || isFinishing() || isDestroyed()) return;
            ++mVolumeRequestSequence;
            mVolumeRequestTimeout = null;
            mReduceVolumeBusy = false;
            mReduceVolumeRow.row.setClickable(true);
            Toast.makeText(this, "无法连接系统服务，请稍后重试", Toast.LENGTH_SHORT).show();
            refreshConfigFromProvider(true);
        };
        mVolumeRequestTimeout = timeout;
        mMainHandler.postDelayed(timeout, 10_000L);
        Intent intent = new Intent(ReduceInterruptions.ACTION_VOLUME_SHORTCUT)
                .setPackage("android")
                .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
                .putExtra(Config.KEY_REDUCE_VOLUME_SHORTCUT, visible)
                .putExtra(ReduceInterruptions.EXTRA_VOLUME_CONFIRMED, confirmed);
        Bundle options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle();
        sendOrderedBroadcast(intent, null, options, new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent result) {
                if (sequence != mVolumeRequestSequence || isFinishing() || isDestroyed()) return;
                mMainHandler.removeCallbacks(timeout);
                if (mVolumeRequestTimeout == timeout) mVolumeRequestTimeout = null;
                mReduceVolumeBusy = false;
                mReduceVolumeRow.row.setClickable(true);
                int code = getResultCode();
                if (code == ReduceInterruptions.VOLUME_RESULT_CONFIRM) {
                    HyperSettingsUi.showConfirmDialog(MainActivity.this, mPalette,
                            "隐藏侧边音量面板快捷开关？",
                            "当前减少干扰正在定时运行。隐藏后将取消定时，模式会持续开启，直到手动关闭。",
                            "隐藏并取消定时", false, () -> requestVolumeShortcut(false, true));
                } else if (code == ReduceInterruptions.VOLUME_RESULT_OK) {
                    mReduceVolumeRow.toggle.setChecked(visible, true);
                    refreshConfigFromProvider(true);
                } else if (code == ReduceInterruptions.VOLUME_RESULT_ERROR) {
                    Toast.makeText(MainActivity.this, "无法保存音量面板设置", Toast.LENGTH_SHORT).show();
                    refreshConfigFromProvider(true);
                } else {
                    Toast.makeText(MainActivity.this, "系统服务未就绪，请重启手机后重试", Toast.LENGTH_SHORT).show();
                    refreshConfigFromProvider(true);
                }
            }
        }, mMainHandler, 0, null, null);
    }

    private void saveSwitchOption(String key, boolean target, HyperSettingsUi.SwitchRowParts row) {
        row.row.setClickable(false);
        Bundle input = new Bundle();
        input.putBoolean(key, target);
        HyperSettingsUi.saveConfigAsync(this, OPTION_IO, null, input,
                finalResult -> {
                    row.row.setClickable(true);
                    mLastConfig = finalResult;
                    boolean actual = finalResult.getBoolean(key, target);
                    if (row == mPromotionRow) {
                        setPromotionVisual(actual, true);
                    } else {
                        row.toggle.setChecked(actual, true);
                    }
                },
                () -> {
                    row.row.setClickable(true);
                    if (row == mPromotionRow) {
                        setPromotionVisual(!target, true);
                    } else {
                        row.toggle.setChecked(!target, true);
                    }
                },
                row == mPromotionRow ? "无法保存噪音过滤设置" : "无法保存设置");
    }

    private void applyConfigBundle(Bundle config, boolean animate) {
        mLastConfig = config;
        if (!mBackendBusy) {
            setInferenceBackendVisual(config.getString(
                    Config.KEY_INFERENCE_BACKEND, mInferenceBackend));
        }
        if (mPromotionRow != null && mPromotionRow.row.isClickable()) {
            boolean enabled = config.getBoolean(Config.KEY_PROMOTION_FILTER, Config.DEFAULT_PROMOTION_FILTER);
            setPromotionVisual(enabled, animate);
        }
        if (!mRecapBusy) {
            boolean recap = config.getBoolean(Config.KEY_NOTIFICATION_RECAP, Config.DEFAULT_NOTIFICATION_RECAP);
            setRecapVisual(recap, animate);
        }
        if (mRecapScreenOnRow != null && mRecapScreenOnRow.row.isClickable()) {
            mRecapScreenOnRow.toggle.setChecked(config.getBoolean(
                    Config.KEY_RECAP_SCREEN_ON, Config.DEFAULT_RECAP_SCREEN_ON), animate);
        }
        if (!mRecapMinLengthBusy) {
            setRecapMinLengthVisual(config.getInt(
                    Config.KEY_RECAP_MIN_LENGTH, Config.DEFAULT_RECAP_MIN_LENGTH));
        }
        boolean priority = config.getBoolean(Config.KEY_PRIORITY_ENABLED, Config.DEFAULT_PRIORITY_ENABLED);
        boolean summary = config.getBoolean(Config.KEY_GROUP_SUMMARY, Config.DEFAULT_GROUP_SUMMARY);
        boolean reduce = config.getBoolean(Config.KEY_REDUCE_ENABLED, Config.DEFAULT_REDUCE_ENABLED);
        boolean reduceLockOnly = config.getBoolean(
                Config.KEY_REDUCE_LOCK_SCREEN_ONLY, Config.DEFAULT_REDUCE_LOCK_SCREEN_ONLY);
        boolean alwaysLoad = config.getBoolean(Config.KEY_ALWAYS_LOAD_MODEL, Config.DEFAULT_ALWAYS_LOAD_MODEL);
        if (!mPriorityBusy) {
            setPriorityVisual(priority, animate);
        }
        if (!mSummaryBusy) {
            setSummaryVisual(summary, animate);
        }
        if (!mReduceBusy) {
            setReduceVisual(reduce, animate);
        } else {
            renderReduceSubtitle();
        }
        if (mReduceLockOnlyRow != null && mReduceLockOnlyRow.row.isClickable()) {
            mReduceLockOnlyRow.toggle.setChecked(reduceLockOnly, animate);
        }
        if (mReduceIconsRow.row.isClickable()) {
            mReduceIconsRow.toggle.setChecked(config.getBoolean(
                    Config.KEY_REDUCE_FILTER_ICONS, Config.DEFAULT_REDUCE_FILTER_ICONS), animate);
        }
        if (mReduceSoundsRow.row.isClickable()) {
            mReduceSoundsRow.toggle.setChecked(config.getBoolean(Config.KEY_REDUCE_NORMAL_SOUNDS, false), animate);
        }
        if (!mReduceVolumeBusy) {
            mReduceVolumeRow.toggle.setChecked(config.getBoolean(
                    Config.KEY_REDUCE_VOLUME_SHORTCUT, Config.DEFAULT_REDUCE_VOLUME_SHORTCUT), animate);
        }
        if (!mDisableReduceLockscreenBusy && mDisableReduceLockscreenRow != null) {
            mDisableReduceLockscreenRow.toggle.setChecked(config.getBoolean(
                    Config.KEY_DISABLE_REDUCE_LOCKSCREEN, Config.DEFAULT_DISABLE_REDUCE_LOCKSCREEN), animate);
        }
        if (!mAlwaysLoadBusy) {
            setAlwaysLoadVisual(alwaysLoad, animate);
        }
        if (!mMnnBackendBusy) {
            setMnnBackendVisual(config.getString(
                    Config.KEY_MNN_BACKEND, Config.DEFAULT_MNN_BACKEND));
        } else {
            renderMnnBackendSubtitle();
        }
        applyVisualRows(config);
        renderSummaryAdvancedSubtitle(config);
        renderOnlineApiEntry();
        renderModelEntry();
    }

    private void applyVisualRows(Bundle config) {
        if (!inkBusy && inkRow != null) {
            inkActive = config.getBoolean(Config.KEY_INK_SHIMMER);
            inkRow.value.setText(inkActive ? "字面反光" : "默认扫光");
        }
        if (!mGlowStyleBusy) {
            String style = Config.sanitizeGlowStyle(config.getString(Config.KEY_GLOW_STYLE));
            if (!style.equals(mGlowStyle)) setGlowStyleVisual(style, false);
        }
    }

    private void renderAlwaysLoadSubtitle(boolean alwaysLoad) {
        if (mAlwaysLoadRow == null) return;
        boolean mimo = Config.isMimoBackend(mInferenceBackend);
        mAlwaysLoadRow.row.setClickable(!mimo && !mAlwaysLoadBusy && !mBackendBusy);
        mAlwaysLoadRow.row.setAlpha(mimo ? 0.62f : 1.0f);
        if (mimo) {
            mAlwaysLoadRow.summary.setText("系统 MiMo 由 HyperOS 管理，无需模块保持模型常驻。");
            return;
        }
        boolean modelReady = mLastConfig != null && mLastConfig.getBoolean(Config.KEY_MODEL_READY);
        boolean engineLoaded = mLastConfig != null
                && mLastConfig.getBoolean(Config.KEY_ENGINE_LOADED, false);
        boolean engineLoading = mLastConfig != null
                && mLastConfig.getBoolean(Config.KEY_ENGINE_LOADING, false);

        String subtitle;
        if (alwaysLoad) {
            if (!modelReady) {
                subtitle = "已开启，下载或启用模型后将自动常驻内存。";
            } else if (engineLoading) {
                subtitle = "正在将模型加载至内存…";
            } else if (engineLoaded) {
                subtitle = "模型已常驻内存，通知到达时免冷启动。";
            } else {
                subtitle = "保持模型常驻内存，通知到达时免冷启动。";
            }
        } else {
            if (engineLoading) {
                subtitle = "按需加载中，空闲 3 分钟无推理后自动释放内存。";
            } else if (engineLoaded) {
                subtitle = "当前已按需加载，空闲 3 分钟无推理后自动释放内存。";
            } else {
                subtitle = "关闭时按需加载，空闲 3 分钟无推理后自动释放内存。";
            }
        }
        mAlwaysLoadRow.summary.setText(subtitle);
    }

    private void renderSummaryAdvancedSubtitle(Bundle config) {
        if (mSummaryAdvancedRow == null) return;
        boolean screenOn = config.getBoolean(Config.KEY_SUMMARIZE_SCREEN_ON, Config.DEFAULT_SUMMARIZE_SCREEN_ON);
        int minLen = config.getInt(Config.KEY_MIN_LENGTH, Config.DEFAULT_MIN_LENGTH);
        int waitSec = config.getInt(Config.KEY_WAIT_SECONDS, Config.DEFAULT_WAIT_SECONDS);

        StringBuilder sb = new StringBuilder();
        sb.append(screenOn ? "亮屏时生效" : "仅息屏生效");
        if (minLen > 0) {
            sb.append("，超过 ").append(minLen).append(" 字");
        } else {
            sb.append("，不限字数");
        }
        if (waitSec > 0) {
            sb.append("，等待 ").append(waitSec).append(" 秒");
        }
        mSummaryAdvancedRow.summary.setText(sb.toString());
        mSummaryAdvancedRow.summary.setVisibility(View.VISIBLE);
    }

    private void renderOnlineApiEntry() {
        if (mOnlineApiRow == null) return;
        boolean known = mLastConfig != null && mLastConfig.containsKey(OnlineApi.ENABLED);
        boolean enabled = known && mLastConfig.getBoolean(OnlineApi.ENABLED);
        boolean available = enabled && mLastConfig.getBoolean(OnlineApi.AVAILABLE);
        mOnlineApiRow.value.setText(!known ? "未读取" : available ? "已启用" : enabled ? "不可用" : "已关闭");
        mOnlineApiRow.statusDot.setColor(available ? mPalette.statusReady
                : enabled ? mPalette.statusWarn : mPalette.textTertiary);
        mOnlineApiRow.summary.setText(available ? "在线优先，失败时使用" + (Config.isMimoBackend(mInferenceBackend)
                ? "系统 MiMo。" : " MNN 本地模型。")
                : enabled ? "暂不能尝试在线推理，请检查配置。" : "配置自选服务与敏感通知保护。");
    }

    private void renderModelEntry() {
        if (mModelRow == null) return;
        if (Config.isMimoBackend(mInferenceBackend)) {
            boolean ready = mLastConfig != null
                    && mLastConfig.getBoolean(Config.KEY_MODEL_READY, false);
            mModelRow.row.setOnClickListener(null);
            mModelRow.row.setClickable(false);
            mModelRow.row.setFocusable(false);
            mModelRow.chevron.setVisibility(View.GONE);
            mModelRow.title.setText("模型状态");
            mModelRow.statusDot.setVisibility(View.VISIBLE);
            mModelRow.statusDot.setColor(ready ? mPalette.statusReady : mPalette.statusWarn);
            mModelRow.value.setVisibility(View.VISIBLE);
            mModelRow.value.setTextColor(ready ? mPalette.textSecondary : mPalette.accent);
            boolean connected = mLastConfig != null && mLastConfig.getBoolean(MiMoProtocol.KEY_CONNECTED);
            mModelRow.value.setText(ready ? "已验证" : connected ? "已连接" : "待连接");
            mModelRow.summary.setVisibility(View.VISIBLE);
            mModelRow.summary.setText(ready
                    ? "系统 MiMo 已成功返回推理结果。"
                    : connected ? "服务已连接，等待通知推理成功以验证模型。"
                    : "正在等待系统 MiMo 服务就绪，无需下载 MNN 模型。");
            return;
        }

        mModelRow.row.setOnClickListener(v ->
                startActivity(new Intent(this, ModelDownloadActivity.class)));
        mModelRow.row.setClickable(true);
        mModelRow.row.setFocusable(true);
        mModelRow.chevron.setVisibility(View.VISIBLE);
        mModelRow.title.setText("端侧模型");
        ModelDownloadManager.Snapshot activeDl = mDownloadManager != null
                ? mDownloadManager.getActiveSnapshot()
                : null;
        if (activeDl != null) {
            ModelCatalog.ModelSpec dlSpec = ModelCatalog.findById(activeDl.modelId);
            String name = dlSpec != null ? dlSpec.displayName : "端侧模型";
            mModelRow.statusDot.setVisibility(View.VISIBLE);
            mModelRow.statusDot.setColor(mPalette.accent);
            mModelRow.value.setVisibility(View.VISIBLE);
            mModelRow.value.setTextColor(mPalette.accent);
            if (activeDl.state == ModelDownloadManager.State.VERIFYING) {
                mModelRow.value.setText("校验中");
                mModelRow.summary.setText("正在校验 " + name);
            } else if (activeDl.state == ModelDownloadManager.State.FETCHING_META) {
                mModelRow.value.setText("准备中");
                mModelRow.summary.setText("正在准备下载 " + name);
            } else {
                mModelRow.value.setText(activeDl.progressPercent() + "%");
                String speed = ModelCatalog.formatSpeed(activeDl.speedBytesPerSec);
                mModelRow.summary.setText("正在下载 " + name + (speed.isEmpty() ? "" : "（" + speed + "）"));
            }
            mModelRow.summary.setVisibility(View.VISIBLE);
            return;
        }

        String modelPath = mLastConfig != null
                ? mLastConfig.getString(Config.KEY_MODEL_PATH, Config.DEFAULT_MODEL_PATH)
                : Config.DEFAULT_MODEL_PATH;
        File dir = new File(modelPath);
        boolean ready = mLastConfig != null && mLastConfig.getBoolean(Config.KEY_MODEL_READY);
        ModelCatalog.ModelSpec matched = ModelCatalog.findByPath(this, modelPath);

        mModelRow.statusDot.setVisibility(View.VISIBLE);
        mModelRow.value.setVisibility(View.VISIBLE);
        mModelRow.summary.setVisibility(View.VISIBLE);

        if (ready) {
            String displayName = matched != null ? matched.displayName : dir.getName();
            mModelRow.statusDot.setColor(mPalette.statusReady);
            mModelRow.value.setTextColor(mPalette.textSecondary);
            mModelRow.value.setText(displayName);
            mModelRow.summary.setText(mActiveSize != null && modelPath.equals(mActiveSize.path())
                    ? "已就绪，占用 " + ModelCatalog.formatBytes(mActiveSize.bytes()) : "已就绪");
        } else {
            mModelRow.statusDot.setColor(mPalette.statusWarn);
            mModelRow.value.setTextColor(mPalette.accent);
            mModelRow.value.setText("去下载");
            mModelRow.summary.setText(mLastConfig != null && mLastConfig.getBoolean(OnlineApi.AVAILABLE)
                    ? "未下载本地模型；符合条件的通知仍可尝试在线推理。"
                    : "未下载本地模型；下载后可使用端侧 AI 识别与摘要。");
        }
    }

    private String resolvePageTitle(Intent intent) {
        if (isFromSystemSettings(intent)) {
            return SYSTEM_SETTINGS_TITLE;
        }
        return HyperSettingsUi.resolveAppTitle(this);
    }

    private static boolean isFromSystemSettings(Intent intent) {
        return intent != null && intent.getBooleanExtra(Config.EXTRA_FROM_SYSTEM_SETTINGS, false);
    }

    private String resolveVersionDisplay() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (info.versionName != null && !info.versionName.isEmpty()) {
                return "v" + info.versionName;
            }
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        return "v" + Config.MODULE_VERSION_NAME;
    }

    private int dp(float value) {
        return HyperSettingsUi.dp(this, value);
    }
}
