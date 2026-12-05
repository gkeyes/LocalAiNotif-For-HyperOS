package io.github.internetbugs.localainotif;

import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.TypefaceSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * HyperOS-styled About page:
 * centered brand hero header, entry visibility controls (System Settings entry &
 * Hide Launcher Icon with anti-lockout bottom-sheet confirmations), project metadata
 * (author, GPL-3.0 sheet, GitHub repo, Releases check), and dual-track LSPosed
 * runtime environment / diagnostics card.
 */
public final class AboutActivity extends Activity {
    private static final String REPO_URL = ReleaseUpdate.REPO_URL;
    private static final String RELEASES_URL = REPO_URL + "/releases";
    private static final String LICENSE_URL = REPO_URL + "/blob/main/LICENSE";
    private static final String DEVELOPER_NAME = "酥鱼 (InternetBugs)";
    private static final long HOOK_PROBE_TIMEOUT_MS = 750L;
    private static final int REQUEST_CODE_SAVE_LOG_AS = 1042;
    private static final String STATE_PENDING_LOG_PATH = "state_pending_log_path";
    // A reopened About page's read must run after the previous instance's pending write.
    private static final Executor CONFIG_IO = Executors.newSingleThreadExecutor();
    private static final String THINKING_HINT =
            "仅对系统 MiMo 新生成的摘要和概括生效，不影响分类。生成可能更慢，不显示思考过程。";
    private static final String DEFAULT_EXPORT_LOG_SUMMARY =
            "汇总诊断信息与各进程运行日志，自动隐藏通知标题。";

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private HyperSettingsUi.Palette mPalette;

    private HyperSettingsUi.SwitchRowParts mSystemEntryRow;
    private HyperSettingsUi.SwitchRowParts mHideIconRow;
    private HyperSettingsUi.SwitchRowParts mNativeSummaryAppsRow;
    private HyperSettingsUi.SwitchRowParts mThinkingTestRow;
    private TextView mThinkingComparison;
    private long mThinkingGeneration;  // Main thread: latest read/write or lifecycle invalidation.
    private HyperSettingsUi.NavRowParts mUpdateRow;
    private HyperSettingsUi.NavRowParts mModuleStatusRow;
    private HyperSettingsUi.NavRowParts mDeviceRow;
    private HyperSettingsUi.NavRowParts mModelStatusRow;
    private HyperSettingsUi.NavRowParts mExportLogRow;

    private boolean mShowInSystemSettings = Config.DEFAULT_SHOW_IN_SYSTEM_SETTINGS;
    private boolean mSystemEntryBusy;
    private boolean mNativeSummaryAppsBusy;
    private boolean mLogExportBusy;
    private boolean mSystemHookActive;
    private int mSystemHookVersionCode;
    private String mSystemHookFramework = "";
    private boolean mHookProbePending;
    private Bundle mLastConfig;
    private ModelCatalog.ActiveSize mActiveSize;
    private Dialog mUpdateDialog;
    private Dialog mExportDialog;
    private String mPendingSaveLogPath;

    private boolean mReceiversRegistered;
    private final Runnable mHookProbeTimeout = () -> {
        if (isFinishing() || isDestroyed()) return;
        mHookProbePending = false;
        refreshConfigAndProbe(false);
    };

    private final BroadcastReceiver mStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (isFinishing() || isDestroyed()) return;
            String action = intent != null ? intent.getAction() : null;
            if (Config.ACTION_HOOK_STATE_CHANGED.equals(action)) {
                mMainHandler.removeCallbacks(mHookProbeTimeout);
                mHookProbePending = false;
                refreshConfigAndProbe(false);
            } else if (Config.ACTION_ENGINE_STATE_CHANGED.equals(action)) {
                refreshConfigAndProbe(false);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        boolean isDark = HyperSettingsUi.applyTheme(this);
        super.onCreate(savedInstanceState);
        DiagnosticLog.initProcess("app");
        DiagnosticLog.enableFileSink(this, "app.log");
        if (savedInstanceState != null) {
            mPendingSaveLogPath = savedInstanceState.getString(STATE_PENDING_LOG_PATH);
        }

        mPalette = HyperSettingsUi.Palette.of(isDark);
        HyperSettingsUi.configureEdgeToEdge(this, mPalette);

        setContentView(buildContentView());
        renderLauncherIconState(false);
        renderModuleStatus();
        renderDeviceInfo();
        renderModelStatus();
        // onResume requests the initial snapshot (also after returning from backend settings).
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!mReceiversRegistered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Config.ACTION_HOOK_STATE_CHANGED);
            filter.addAction(Config.ACTION_ENGINE_STATE_CHANGED);
            registerReceiver(mStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            mReceiversRegistered = true;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        renderLauncherIconState(false);
        mThinkingTestRow.toggle.setChecked(false, false);
        mThinkingTestRow.summary.setText("正在读取模型设置…");
        refreshConfigAndProbe(true);
    }

    @Override
    protected void onStop() {
        ++mThinkingGeneration;
        mHookProbePending = false;
        mMainHandler.removeCallbacks(mHookProbeTimeout);
        if (mReceiversRegistered) {
            unregisterReceiver(mStateReceiver);
            mReceiversRegistered = false;
        }
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (mPendingSaveLogPath != null) {
            outState.putString(STATE_PENDING_LOG_PATH, mPendingSaveLogPath);
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_CODE_SAVE_LOG_AS || resultCode != RESULT_OK
                || data == null || data.getData() == null) {
            return;
        }
        String cachedPath = mPendingSaveLogPath;
        if (cachedPath == null || cachedPath.isEmpty()) {
            Toast.makeText(this, "日志缓存已失效，请重新导出", Toast.LENGTH_SHORT).show();
            return;
        }
        Uri destination = data.getData();
        File source = new File(cachedPath);
        setExportLogStatus("正在保存日志…", "保存中…", true);
        new Thread(() -> {
            try {
                LogExporter.copyToUri(getApplicationContext(), source, destination);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setExportLogStatus("日志已保存到选定位置。", "导出", false);
                    Toast.makeText(this, "已保存运行日志", Toast.LENGTH_SHORT).show();
                });
            } catch (IOException | RuntimeException e) {
                DiagnosticLog.w("LocalAiNotif", "Failed to save log via SAF", e);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setExportLogStatus("保存失败，点按重试。", "导出", false);
                    Toast.makeText(this, "保存日志失败", Toast.LENGTH_SHORT).show();
                });
            }
        }, "LocalAiNotif-save-log-saf").start();
    }

    @Override
    protected void onDestroy() {
        if (mUpdateDialog != null && mUpdateDialog.isShowing()) {
            mUpdateDialog.dismiss();
        }
        mUpdateDialog = null;
        if (mExportDialog != null && mExportDialog.isShowing()) {
            mExportDialog.dismiss();
        }
        mExportDialog = null;
        super.onDestroy();
    }

    private View buildContentView() {
        HyperSettingsUi.PageShell shell = HyperSettingsUi.buildPageShell(
                this, mPalette, "关于", true);
        // Use HyperOS classic centered hero header at top; collapsed sticky "关于" fades in on scroll.
        shell.largeTitle.setVisibility(View.GONE);
        LinearLayout content = shell.content;

        content.addView(buildHeroHeader());

        // Group 1: 入口设置
        content.addView(HyperSettingsUi.createSmallTitle(this, mPalette, "入口设置", 8));
        LinearLayout entryCard = HyperSettingsUi.createGroupCard(this, mPalette, 0);

        mSystemEntryRow = HyperSettingsUi.createSwitchRow(
                this,
                mPalette,
                "在系统设置中显示入口",
                "在系统「通知与状态栏」的「小米超级岛」下方显示入口。",
                mShowInSystemSettings,
                true,
                false);
        mSystemEntryRow.row.setOnClickListener(this::onSystemEntryClicked);
        entryCard.addView(mSystemEntryRow.row);
        entryCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        boolean iconHidden = isLauncherIconHidden();
        mHideIconRow = HyperSettingsUi.createSwitchRow(
                this,
                mPalette,
                "隐藏桌面图标",
                buildHideIconSubtitle(mShowInSystemSettings),
                iconHidden,
                false,
                true);
        mHideIconRow.row.setOnClickListener(this::onHideIconClicked);
        entryCard.addView(mHideIconRow.row);
        content.addView(entryCard);

        content.addView(HyperSettingsUi.createSmallTitle(this, mPalette, "兼容性", 20));
        LinearLayout compatCard = HyperSettingsUi.createGroupCard(this, mPalette, 0);
        mNativeSummaryAppsRow = HyperSettingsUi.createSwitchRow(
                this, mPalette, "总结小米名单内的应用",
                "开启后由模块总结名单内的应用，也补齐被小米跳过的普通通知。关闭仅跳过这些应用，其他应用照常。",
                Config.DEFAULT_INCLUDE_NATIVE_SUMMARY_APPS, true, true);
        mNativeSummaryAppsRow.row.setOnClickListener(this::onNativeSummaryAppsClicked);
        compatCard.addView(mNativeSummaryAppsRow.row);
        content.addView(compatCard);

        content.addView(HyperSettingsUi.createSmallTitle(this, mPalette, "实验功能", 20));
        LinearLayout experimentCard = HyperSettingsUi.createGroupCard(this, mPalette, 0);
        mThinkingTestRow = HyperSettingsUi.createSwitchRow(this, mPalette, "MiMo 思考测试",
                "正在读取模型设置…", false, true, true);
        mThinkingTestRow.row.setOnClickListener(this::onThinkingTestClicked);
        mThinkingTestRow.row.setEnabled(false);
        mThinkingTestRow.row.setClickable(false);
        experimentCard.addView(mThinkingTestRow.row);
        content.addView(experimentCard);
        mThinkingComparison = HyperSettingsUi.createFooter(this, mPalette, "");
        mThinkingComparison.setVisibility(View.GONE);
        content.addView(mThinkingComparison);

        // Group 2: 项目信息
        content.addView(HyperSettingsUi.createSmallTitle(this, mPalette, "项目信息", 20));
        LinearLayout projectCard = HyperSettingsUi.createGroupCard(this, mPalette, 0);

        HyperSettingsUi.NavRowParts devRow = HyperSettingsUi.createNavRow(
                this, mPalette, "开发者", null, DEVELOPER_NAME, false, true, false);
        makeStaticInfoRow(devRow);
        projectCard.addView(devRow.row);
        projectCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        HyperSettingsUi.NavRowParts licenseRow = HyperSettingsUi.createNavRow(
                this, mPalette, "开源协议", null, "GPL-3.0", false, false, false);
        licenseRow.row.setOnClickListener(v -> showLicenseBottomSheet());
        projectCard.addView(licenseRow.row);
        projectCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        HyperSettingsUi.NavRowParts repoRow = HyperSettingsUi.createNavRow(
                this, mPalette, "GitHub 仓库", null, null, false, false, false);
        HyperSettingsUi.setWrappingPathValue(this, repoRow, ReleaseUpdate.REPOSITORY);
        repoRow.row.setOnClickListener(v -> openExternalUrl(REPO_URL));
        projectCard.addView(repoRow.row);
        projectCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        mUpdateRow = HyperSettingsUi.createNavRow(
                this, mPalette, "检查更新", "检查是否有新的正式版。", null, false, false, true);
        mUpdateRow.summary.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        mUpdateRow.row.setOnClickListener(view -> checkForUpdate());
        projectCard.addView(mUpdateRow.row);
        content.addView(projectCard);

        // Group 3: 运行环境
        content.addView(HyperSettingsUi.createSmallTitle(this, mPalette, "运行环境", 20));
        LinearLayout envCard = HyperSettingsUi.createGroupCard(this, mPalette, 0);

        mModuleStatusRow = HyperSettingsUi.createNavRow(
                this, mPalette, "LSPosed 模块状态", "正在检测模块激活状态…", "检测中", true, true, false);
        mModuleStatusRow.chevron.setVisibility(View.GONE);
        LinearLayout.LayoutParams statusValLp =
                (LinearLayout.LayoutParams) mModuleStatusRow.value.getLayoutParams();
        if (statusValLp != null) {
            statusValLp.setMarginEnd(0);
            mModuleStatusRow.value.setLayoutParams(statusValLp);
        }
        mModuleStatusRow.row.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            refreshConfigAndProbe(true);
            Toast.makeText(this, "正在重新检测模块状态…", Toast.LENGTH_SHORT).show();
        });
        envCard.addView(mModuleStatusRow.row);
        envCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        mDeviceRow = HyperSettingsUi.createNavRow(
                this, mPalette, "设备与系统", "", null, false, false, false);
        makeStaticInfoRow(mDeviceRow);
        envCard.addView(mDeviceRow.row);
        envCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        mModelStatusRow = HyperSettingsUi.createNavRow(
                this, mPalette, "当前模型与引擎", "正在检测模型状态…", "检测中", true, false, false);
        makeStaticInfoRow(mModelStatusRow);
        envCard.addView(mModelStatusRow.row);
        envCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        HyperSettingsUi.NavRowParts copyDiagRow = HyperSettingsUi.createNavRow(
                this, mPalette, "复制诊断信息", "汇总版本、模块状态、系统与模型信息，便于反馈问题。",
                "复制", false, false, false);
        copyDiagRow.value.setTextColor(mPalette.accent);
        copyDiagRow.row.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            copyToClipboard("LocalAiNotif 诊断信息", buildDiagnosticsText(), "已复制诊断信息");
        });
        envCard.addView(copyDiagRow.row);
        envCard.addView(HyperSettingsUi.createInsetDivider(this, mPalette));

        mExportLogRow = HyperSettingsUi.createNavRow(
                this, mPalette, "导出日志", DEFAULT_EXPORT_LOG_SUMMARY,
                "导出", false, false, true);
        mExportLogRow.value.setTextColor(mPalette.accent);
        mExportLogRow.summary.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        mExportLogRow.row.setOnClickListener(v -> onExportLogClicked());
        envCard.addView(mExportLogRow.row);
        content.addView(envCard);

        // Footer: Privacy & offline commitment
        content.addView(HyperSettingsUi.createFooter(
                this,
                mPalette,
                "所有通知分类与摘要均在设备本地通过端侧模型完成，不上传任何隐私数据，无需云端 API。"));

        return shell.root;
    }

    private View buildHeroHeader() {
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        heroLp.setMargins(dp(28), dp(68), dp(28), dp(20));
        hero.setLayoutParams(heroLp);

        Drawable appIcon = null;
        try {
            appIcon = getApplicationInfo().loadIcon(getPackageManager());
        } catch (RuntimeException ignored) {
        }
        SquircleIconView iconView = new SquircleIconView(this, appIcon, dpF(16f));
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(72), dp(72));
        hero.addView(iconView, iconLp);

        TextView appTitle = new TextView(this);
        appTitle.setText(HyperSettingsUi.resolveAppTitle(this));
        appTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f);
        appTitle.setTypeface(HyperSettingsUi.typeface(500));
        appTitle.setTextColor(mPalette.textPrimary);
        appTitle.setIncludeFontPadding(false);
        appTitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = dp(14);
        hero.addView(appTitle, titleLp);

        String versionPillText = resolveFullVersionLabel();
        TextView versionPill = new TextView(this);
        versionPill.setText(versionPillText);
        versionPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        versionPill.setTypeface(HyperSettingsUi.typeface(500));
        versionPill.setIncludeFontPadding(false);
        versionPill.setPadding(dp(11), dp(4.5f), dp(11), dp(4.5f));
        versionPill.setClickable(true);
        versionPill.setFocusable(true);
        HyperSettingsUi.applyCapsuleStyle(
                this, mPalette, versionPill, HyperSettingsUi.CapsuleStyle.SOFT_BLUE, 12f);
        versionPill.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            copyToClipboard("应用版本", HyperSettingsUi.resolveAppTitle(this) + " " + versionPillText, "已复制版本信息");
        });
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillLp.topMargin = dp(8);
        hero.addView(versionPill, pillLp);

        TextView tagline = new TextView(this);
        tagline.setText("本地端侧大模型驱动的 HyperOS 智能通知模块");
        tagline.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tagline.setTypeface(HyperSettingsUi.typeface(400));
        tagline.setTextColor(mPalette.textSecondary);
        tagline.setGravity(Gravity.CENTER);
        tagline.setLineSpacing(dp(3), 1.0f);
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tagLp.topMargin = dp(10);
        hero.addView(tagline, tagLp);

        return hero;
    }

    private void onSystemEntryClicked(View view) {
        if (mSystemEntryBusy) return;
        boolean target = !mSystemEntryRow.toggle.isChecked();
        if (!target && isLauncherIconHidden()) {
            HyperSettingsUi.showConfirmDialog(
                    this,
                    mPalette,
                    "关闭系统设置入口",
                    "当前已隐藏桌面图标。关闭系统设置入口后，后续仅能从「LSPosed 管理器」重新打开本应用。",
                    "仍要关闭",
                    true,
                    () -> commitSystemEntryToggle(false));
            return;
        }
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        commitSystemEntryToggle(target);
    }

    private void commitSystemEntryToggle(boolean target) {
        mSystemEntryBusy = true;
        if (mSystemEntryRow != null) {
            mSystemEntryRow.row.setClickable(false);
            mSystemEntryRow.toggle.setChecked(target, true);
        }
        Bundle input = new Bundle();
        input.putBoolean(Config.KEY_SHOW_IN_SYSTEM_SETTINGS, target);
        HyperSettingsUi.saveConfigAsync(this, null, "LocalAiNotif-save-system-entry", input,
                finalResult -> {
                    mSystemEntryBusy = false;
                    if (mSystemEntryRow != null) mSystemEntryRow.row.setClickable(true);
                    applyConfigBundle(finalResult, true);
                },
                () -> {
                    mSystemEntryBusy = false;
                    if (mSystemEntryRow != null) {
                        mSystemEntryRow.row.setClickable(true);
                        mSystemEntryRow.toggle.setChecked(!target, true);
                    }
                },
                "无法保存入口设置");
    }

    private void onNativeSummaryAppsClicked(View view) {
        if (mNativeSummaryAppsBusy) return;
        boolean target = !mNativeSummaryAppsRow.toggle.isChecked();
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        mNativeSummaryAppsBusy = true;
        mNativeSummaryAppsRow.row.setClickable(false);
        mNativeSummaryAppsRow.toggle.setChecked(target, true);
        Bundle input = new Bundle();
        input.putBoolean(Config.KEY_INCLUDE_NATIVE_SUMMARY_APPS, target);
        HyperSettingsUi.saveConfigAsync(this, null, "LocalAiNotif-save-native-summary-apps", input,
                result -> {
                    mNativeSummaryAppsBusy = false;
                    mNativeSummaryAppsRow.row.setClickable(true);
                    applyConfigBundle(result, true);
                },
                () -> {
                    mNativeSummaryAppsBusy = false;
                    mNativeSummaryAppsRow.row.setClickable(true);
                    mNativeSummaryAppsRow.toggle.setChecked(!target, true);
                },
                "无法保存总结范围");
    }

    private void onThinkingTestClicked(View view) {
        if (!mReceiversRegistered || !view.isEnabled() || !view.isClickable()) return;
        final long generation = ++mThinkingGeneration;
        boolean target = !mThinkingTestRow.toggle.isChecked();
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        view.setClickable(false);
        view.setEnabled(false);
        Bundle delta = new Bundle();
        delta.putBoolean(Config.KEY_MIMO_THINKING_TEST, target);
        HyperSettingsUi.saveConfigAsync(this, CONFIG_IO, null, delta,
                result -> {
                    if (!mReceiversRegistered || generation != mThinkingGeneration) return;
                    if (hasThinkingSnapshot(result)) {
                        // Backend may have changed during IPC. Never echo the requested target.
                        renderThinkingTest(result, true);
                    } else {
                        renderThinkingTest(null, false);
                        refreshConfigAndProbe(false);
                    }
                },
                () -> {
                    if (!mReceiversRegistered || generation != mThinkingGeneration) return;
                    Toast.makeText(this, "无法保存 MiMo 思考测试设置", Toast.LENGTH_SHORT).show();
                    renderThinkingTest(null, false);
                    refreshConfigAndProbe(false);
                }, null);
    }

    @SuppressWarnings("deprecation")
    private static boolean hasThinkingSnapshot(Bundle config) {
        return config != null && (!config.containsKey("status") || "0".equals(config.getString("status")))
                && config.get(Config.KEY_INFERENCE_BACKEND) instanceof String
                && config.get(Config.KEY_MIMO_THINKING_AVAILABLE) instanceof Boolean
                && config.get(Config.KEY_MIMO_THINKING_TEST) instanceof Boolean;
    }

    private void renderThinkingTest(Bundle config, boolean animate) {
        boolean known = hasThinkingSnapshot(config);
        boolean available = known
                && Config.INFERENCE_BACKEND_MIMO.equals(config.getString(Config.KEY_INFERENCE_BACKEND))
                && config.getBoolean(Config.KEY_MIMO_THINKING_AVAILABLE, false);
        mThinkingTestRow.toggle.setChecked(
                available && config.getBoolean(Config.KEY_MIMO_THINKING_TEST), animate);
        mThinkingTestRow.row.setEnabled(available);
        mThinkingTestRow.row.setClickable(available);
        mThinkingTestRow.row.setAlpha(available ? 1f : 0.62f);
        mThinkingTestRow.summary.setText(available ? THINKING_HINT : known
                ? "请先在设置中选择系统 MiMo，再开启测试。" : "暂时无法读取此项设置，请返回后重试。");
        // Only the provider's anonymous, in-memory timings; never display a request or model result.
        String comparison = available ? config.getString(Config.KEY_MIMO_THINKING_COMPARISON, "") : "";
        mThinkingComparison.setText(comparison);
        mThinkingComparison.setVisibility(comparison == null || comparison.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void onHideIconClicked(View view) {
        boolean currentlyHidden = isLauncherIconHidden();
        if (!currentlyHidden) {
            String message = mShowInSystemSettings
                    ? "隐藏后桌面将不再显示应用图标，你仍可从「系统设置 › 通知与状态栏 › 端侧AI通知总结」或「LSPosed 管理器」重新打开。"
                    : "当前未开启系统设置入口。隐藏桌面图标后，你仅能从「LSPosed 管理器」重新打开本应用。";
            HyperSettingsUi.showConfirmDialog(
                    this,
                    mPalette,
                    "隐藏桌面图标",
                    message,
                    "确认隐藏",
                    !mShowInSystemSettings,
                    () -> applyLauncherIconHidden(true));
        } else {
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            applyLauncherIconHidden(false);
        }
    }

    private void applyLauncherIconHidden(boolean hidden) {
        try {
            PackageManager pm = getPackageManager();
            ComponentName alias = new ComponentName(this, Config.LAUNCHER_ALIAS_CLASS);
            pm.setComponentEnabledSetting(
                    alias,
                    hidden
                            ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                            : PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
            renderLauncherIconState(true);
            Toast.makeText(this, hidden ? "已隐藏桌面图标" : "已恢复桌面图标", Toast.LENGTH_SHORT).show();
        } catch (RuntimeException e) {
            renderLauncherIconState(true);
            Toast.makeText(this, "切换桌面图标失败", Toast.LENGTH_SHORT).show();
        }
    }

    private boolean isLauncherIconHidden() {
        try {
            int state = getPackageManager().getComponentEnabledSetting(
                    new ComponentName(this, Config.LAUNCHER_ALIAS_CLASS));
            return state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void renderLauncherIconState(boolean animate) {
        if (mHideIconRow == null) return;
        mHideIconRow.toggle.setChecked(isLauncherIconHidden(), animate);
        mHideIconRow.summary.setText(buildHideIconSubtitle(mShowInSystemSettings));
    }

    private static String buildHideIconSubtitle(boolean systemEntryEnabled) {
        return systemEntryEnabled
                ? "隐藏桌面启动图标，可从「系统设置 › 通知与状态栏」或 LSPosed 管理器打开。"
                : "隐藏桌面启动图标，隐藏后可从「LSPosed 管理器」重新打开。";
    }

    private void refreshConfigAndProbe(boolean allowPing) {
        final long generation = ++mThinkingGeneration;
        mThinkingTestRow.row.setEnabled(false);
        mThinkingTestRow.row.setClickable(false);
        mThinkingComparison.setVisibility(View.GONE);
        CONFIG_IO.execute(() -> {
            Bundle config = null;
            ModelCatalog.ActiveSize scannedSize = null;
            try {
                config = getContentResolver().call(HyperSettingsUi.PROVIDER, "get_config", null, null);
                scannedSize = ModelCatalog.ActiveSize.read(config);
            } catch (RuntimeException ignored) {
            }
            Bundle finalConfig = config;
            ModelCatalog.ActiveSize size = scannedSize;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !mReceiversRegistered) return;
                if (generation == mThinkingGeneration) renderThinkingTest(finalConfig, false);
                if (finalConfig != null) {
                    mActiveSize = size;
                    applyConfigBundle(finalConfig, false);
                } else {
                    renderModuleStatus();
                    renderModelStatus();
                }
                if (allowPing && !isCurrentSystemHookVerified() && !mHookProbePending) {
                    triggerSystemHookProbe();
                }
            });
        });
    }

    private void triggerSystemHookProbe() {
        mHookProbePending = true;
        renderModuleStatus();
        try {
            sendBroadcast(new Intent(Config.ACTION_PING_SYSTEM_HOOK).setPackage("android"));
        } catch (RuntimeException ignored) {
        }
        mMainHandler.removeCallbacks(mHookProbeTimeout);
        mMainHandler.postDelayed(mHookProbeTimeout, HOOK_PROBE_TIMEOUT_MS);
    }

    private void applyConfigBundle(Bundle config, boolean animate) {
        mLastConfig = config;
        mShowInSystemSettings = config.getBoolean(
                Config.KEY_SHOW_IN_SYSTEM_SETTINGS, Config.DEFAULT_SHOW_IN_SYSTEM_SETTINGS);
        mSystemHookActive = config.getBoolean(Config.KEY_SYSTEM_HOOK_ACTIVE, false);
        mSystemHookVersionCode = config.getInt(Config.KEY_SYSTEM_HOOK_VERSION_CODE, 0);
        String fw = config.getString(Config.KEY_SYSTEM_HOOK_FRAMEWORK);
        mSystemHookFramework = fw != null ? fw : "";
        if (isCurrentSystemHookVerified()) {
            mMainHandler.removeCallbacks(mHookProbeTimeout);
            mHookProbePending = false;
        }
        if (!mSystemEntryBusy && mSystemEntryRow != null) {
            mSystemEntryRow.toggle.setChecked(mShowInSystemSettings, animate);
        }
        if (!mNativeSummaryAppsBusy && mNativeSummaryAppsRow != null) {
            mNativeSummaryAppsRow.toggle.setChecked(config.getBoolean(
                    Config.KEY_INCLUDE_NATIVE_SUMMARY_APPS, Config.DEFAULT_INCLUDE_NATIVE_SUMMARY_APPS), animate);
        }
        if (mHideIconRow != null) {
            mHideIconRow.summary.setText(buildHideIconSubtitle(mShowInSystemSettings));
        }
        renderModuleStatus();
        renderModelStatus();
    }

    private boolean isCurrentSystemHookVerified() {
        return mSystemHookActive && mSystemHookVersionCode == resolveCurrentVersionCode();
    }

    private String resolveFrameworkDisplay() {
        if (ModuleStatus.isSelfHooked()) {
            return ModuleStatus.formatFrameworkSummary();
        }
        if (mSystemHookFramework != null && !mSystemHookFramework.isEmpty()) {
            return mSystemHookFramework;
        }
        return "LSPosed";
    }

    private void renderModuleStatus() {
        if (mModuleStatusRow == null) return;
        boolean selfHooked = ModuleStatus.isSelfHooked();
        boolean currentSystemVerified = isCurrentSystemHookVerified();
        mModuleStatusRow.statusDot.setVisibility(View.VISIBLE);
        mModuleStatusRow.value.setVisibility(View.VISIBLE);
        mModuleStatusRow.summary.setVisibility(View.VISIBLE);

        if (currentSystemVerified) {
            mModuleStatusRow.statusDot.setColor(mPalette.statusReady);
            mModuleStatusRow.value.setTextColor(mPalette.statusReady);
            mModuleStatusRow.value.setText("已激活");
            mModuleStatusRow.summary.setText(resolveFrameworkDisplay() + " · 系统 Hook 运行中");
        } else if (mHookProbePending) {
            mModuleStatusRow.statusDot.setColor(mPalette.accent);
            mModuleStatusRow.value.setTextColor(mPalette.accent);
            mModuleStatusRow.value.setText("检测中");
            mModuleStatusRow.summary.setText("正在探测 LSPosed 与系统服务 Hook 状态…");
        } else if (mSystemHookActive) {
            mModuleStatusRow.statusDot.setColor(mPalette.statusWarn);
            mModuleStatusRow.value.setTextColor(mPalette.statusWarn);
            mModuleStatusRow.value.setText("需软重启");
            mModuleStatusRow.summary.setText("旧版系统 Hook 运行中，更新模块后请软重启使新版生效。");
        } else if (selfHooked) {
            mModuleStatusRow.statusDot.setColor(mPalette.statusWarn);
            mModuleStatusRow.value.setTextColor(mPalette.statusWarn);
            mModuleStatusRow.value.setText("需软重启");
            mModuleStatusRow.summary.setText(
                    ModuleStatus.formatFrameworkSummary() + " 已注入本应用，但系统服务尚未加载，请软重启设备。");
        } else {
            mModuleStatusRow.statusDot.setColor(mPalette.danger);
            mModuleStatusRow.value.setTextColor(mPalette.danger);
            mModuleStatusRow.value.setText("未激活");
            mModuleStatusRow.summary.setText("未检测到模块生效，请在 LSPosed 管理器中启用并软重启设备。");
        }
    }

    private void renderDeviceInfo() {
        if (mDeviceRow == null) return;
        mDeviceRow.summary.setText(buildDeviceSummary());
        mDeviceRow.summary.setVisibility(View.VISIBLE);
    }

    private void renderModelStatus() {
        if (mModelStatusRow == null) return;
        String modelPath = mLastConfig != null
                ? mLastConfig.getString(Config.KEY_MODEL_PATH, Config.DEFAULT_MODEL_PATH)
                : Config.DEFAULT_MODEL_PATH;
        File dir = new File(modelPath);
        boolean ready = mLastConfig != null && mLastConfig.getBoolean(Config.KEY_MODEL_READY);
        boolean loaded = mLastConfig != null && mLastConfig.getBoolean(Config.KEY_ENGINE_LOADED, false);
        boolean loading = mLastConfig != null && mLastConfig.getBoolean(Config.KEY_ENGINE_LOADING, false);
        ModelCatalog.ModelSpec matched = ModelCatalog.findByPath(this, modelPath);

        mModelStatusRow.statusDot.setVisibility(View.VISIBLE);
        mModelStatusRow.value.setVisibility(View.VISIBLE);
        mModelStatusRow.summary.setVisibility(View.VISIBLE);

        if (mLastConfig != null && Config.isMimoBackend(mLastConfig.getString(Config.KEY_INFERENCE_BACKEND))) {
            mModelStatusRow.value.setText("系统 MiMo");
            mModelStatusRow.statusDot.setColor(ready ? mPalette.statusReady : mPalette.statusWarn);
            mModelStatusRow.summary.setText(buildBackendDiagnosticsSummary());
            return;
        }
        if (ready) {
            String displayName = matched != null ? matched.displayName : dir.getName();
            String activeBackend = mLastConfig != null
                    ? mLastConfig.getString(Config.KEY_ACTIVE_BACKEND, "")
                    : "";
            int hexArch = mLastConfig != null ? mLastConfig.getInt(Config.KEY_HEXAGON_ARCH, 0) : 0;
            String activeLabel = Config.formatActiveBackendLabel(activeBackend, hexArch);
            String engineState = loading
                    ? "正在加载"
                    : (loaded
                            ? ("引擎已加载" + (activeLabel.isEmpty() ? "" : " · " + activeLabel))
                            : "引擎待机");
            mModelStatusRow.statusDot.setColor(mPalette.statusReady);
            mModelStatusRow.value.setTextColor(mPalette.textSecondary);
            mModelStatusRow.value.setText(displayName);
            String size = mActiveSize != null && modelPath.equals(mActiveSize.path())
                    ? "（" + ModelCatalog.formatBytes(mActiveSize.bytes()) + "）" : "";
            mModelStatusRow.summary.setText("已就绪" + size + " · " + engineState);
        } else {
            mModelStatusRow.statusDot.setColor(mPalette.statusWarn);
            mModelStatusRow.value.setTextColor(mPalette.statusWarn);
            mModelStatusRow.value.setText("未下载");
            mModelStatusRow.summary.setText("尚未下载或配置本地端侧模型。");
        }
    }

    private void showLicenseBottomSheet() {
        Dialog dialog = HyperSettingsUi.createBottomSheetDialog(this, mPalette);
        LinearLayout sheet = HyperSettingsUi.createDialogCard(this, mPalette);

        TextView title = new TextView(this);
        title.setText("GNU GPL v3.0 开源协议");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f);
        title.setTypeface(HyperSettingsUi.typeface(500));
        title.setTextColor(mPalette.textPrimary);
        title.setGravity(Gravity.CENTER);
        title.setIncludeFontPadding(false);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.setMargins(dp(22), dp(22), dp(22), dp(12));
        sheet.addView(title, titleLp);

        TextView body = new TextView(this);
        body.setText(
                "LocalAiNotif 依据 GNU General Public License v3.0 发布。\n\n"
                        + "• 你可以自由使用、学习、修改与再分发本项目源代码。\n"
                        + "• 基于本项目的修改或衍生作品须同样以 GPL-3.0 协议开放源码，并保留原作者版权与协议声明。\n"
                        + "• 本软件按「现状」提供，不附带任何明示或暗示的担保。");
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        body.setTypeface(HyperSettingsUi.typeface(400));
        body.setTextColor(mPalette.textSecondary);
        body.setLineSpacing(dp(4), 1.0f);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bodyLp.setMargins(dp(24), 0, dp(24), dp(20));
        sheet.addView(body, bodyLp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView closeBtn = HyperSettingsUi.createSheetButton(
                this, mPalette, "关闭", HyperSettingsUi.CapsuleStyle.SECONDARY_GRAY);
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        leftLp.setMarginEnd(dp(10));
        btnRow.addView(closeBtn, leftLp);

        TextView viewBtn = HyperSettingsUi.createSheetButton(
                this, mPalette, "在 GitHub 查看全文", HyperSettingsUi.CapsuleStyle.PRIMARY_BLUE);
        viewBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            dialog.dismiss();
            openExternalUrl(LICENSE_URL);
        });
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        btnRow.addView(viewBtn, rightLp);

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(dp(20), 0, dp(20), dp(20));
        sheet.addView(btnRow, rowLp);

        HyperSettingsUi.attachBottomSheetContent(this, dialog, sheet);
        dialog.show();
    }

    private void checkForUpdate() {
        mUpdateRow.row.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        setUpdateStatus("正在检查更新…", true);
        new Thread(() -> {
            try {
                PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
                String installed = info.versionName != null ? info.versionName : Config.MODULE_VERSION_NAME;
                ReleaseUpdate update = ReleaseUpdate.check(installed);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (update == null) {
                        setUpdateStatus("当前版本 v" + installed + " 无需更新。", false);
                        return;
                    }
                    setUpdateStatus("发现新版本 " + update.tag, false);
                    if (!hasWindowFocus()) return;
                    showUpdateDialog(update, installed);
                });
            } catch (IOException | JSONException | PackageManager.NameNotFoundException | RuntimeException failure) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setUpdateStatus("检查失败，点按重试。", false);
                    if (hasWindowFocus()) showUpdateFallback("暂时无法获取版本信息，可前往发布页查看。", RELEASES_URL);
                });
            }
        }, "LocalAiNotif-check-update").start();
    }

    private void showUpdateDialog(ReleaseUpdate update, String installedVersion) {
        if (mUpdateDialog != null && mUpdateDialog.isShowing()) {
            mUpdateDialog.dismiss();
        }
        boolean downloadable = update.downloadUrl != null;
        String releaseUrl = REPO_URL + "/releases/tag/" + update.tag;
        List<ReleaseUpdate.NoteBlock> blocks = ReleaseUpdate.parseNotes(update.notes);

        Dialog dialog = HyperSettingsUi.createBottomSheetDialog(this, mPalette);
        LinearLayout sheet = HyperSettingsUi.createDialogCard(this, mPalette);
        sheet.setPadding(dp(20), dp(22), dp(20), dp(20));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("发现新版本");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        title.setTypeface(HyperSettingsUi.typeface(500));
        title.setTextColor(mPalette.textPrimary);
        title.setIncludeFontPadding(false);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView versionTag = HyperSettingsUi.createInlineBadge(this, mPalette, update.tag, true);
        versionTag.setSingleLine(true);
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tagLp.setMarginStart(dp(8));
        titleRow.addView(versionTag, tagLp);
        sheet.addView(titleRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView meta = new TextView(this);
        meta.setText(downloadable
                ? "当前版本 v" + installedVersion + " · 安装包 " + ModelCatalog.formatBytes(update.size)
                : "当前版本 v" + installedVersion + " · 暂未提供直链安装包");
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        meta.setTypeface(HyperSettingsUi.typeface(400));
        meta.setTextColor(mPalette.textSecondary);
        meta.setLineSpacing(dp(2.5f), 1.0f);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        metaLp.topMargin = dp(8);
        sheet.addView(meta, metaLp);

        if (!blocks.isEmpty()) {
            FrameLayout notesCard = new FrameLayout(this);
            notesCard.setBackground(new HyperSettingsUi.SquircleDrawable(
                    mPalette.previewStageBg, dpF(14f), dpF(14f), mPalette.previewStageBorder, dpF(0.8f)));
            notesCard.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dpF(14f));
                }
            });
            notesCard.setClipToOutline(true);

            int screenH = getResources().getDisplayMetrics().heightPixels;
            int maxNotesH = Math.max(dp(110), Math.min(dp(360), Math.round(screenH * 0.42f)));
            MaxHeightScrollView scroll = new MaxHeightScrollView(this, maxNotesH);
            scroll.setVerticalScrollBarEnabled(true);
            scroll.setScrollBarStyle(View.SCROLLBARS_INSIDE_OVERLAY);
            scroll.setVerticalFadingEdgeEnabled(true);
            scroll.setFadingEdgeLength(dp(16));
            scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

            LinearLayout notesContent = new LinearLayout(this);
            notesContent.setOrientation(LinearLayout.VERTICAL);
            notesContent.setPadding(dp(14), dp(12), dp(14), dp(12));

            ReleaseUpdate.NoteBlockType prevType = null;
            if (blocks.get(0).type() != ReleaseUpdate.NoteBlockType.HEADING) {
                notesContent.addView(createNoteHeadingView("更新内容", 2, true));
                prevType = ReleaseUpdate.NoteBlockType.HEADING;
            }
            for (ReleaseUpdate.NoteBlock block : blocks) {
                addNoteBlockView(notesContent, block, prevType);
                prevType = block.type();
            }

            scroll.addView(notesContent, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            notesCard.addView(scroll, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cardLp.topMargin = dp(14);
            sheet.addView(notesCard, cardLp);
        } else {
            TextView emptyNotes = new TextView(this);
            emptyNotes.setText(downloadable
                    ? "此版本暂无更新说明。"
                    : "此版本暂未提供可下载的安装包，也暂无更新说明，可前往发布页查看。");
            emptyNotes.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            emptyNotes.setTypeface(HyperSettingsUi.typeface(400));
            emptyNotes.setTextColor(mPalette.textSecondary);
            emptyNotes.setLineSpacing(dp(3f), 1.0f);
            LinearLayout.LayoutParams emptyLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            emptyLp.topMargin = dp(12);
            sheet.addView(emptyNotes, emptyLp);
        }

        if (downloadable || !blocks.isEmpty()) {
            LinearLayout footRow = new LinearLayout(this);
            footRow.setOrientation(LinearLayout.HORIZONTAL);
            footRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView hint = new TextView(this);
            hint.setText(downloadable
                    ? "安装包将保存到系统「下载」文件夹。"
                    : "此版本暂未提供可下载的安装包，可前往发布页查看。");
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            hint.setTypeface(HyperSettingsUi.typeface(400));
            hint.setTextColor(mPalette.textSecondary);
            hint.setLineSpacing(dp(2f), 1.0f);
            footRow.addView(hint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (downloadable) {
                TextView pageLink = new TextView(this);
                pageLink.setText("查看发布页");
                pageLink.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                pageLink.setTypeface(HyperSettingsUi.typeface(500));
                pageLink.setTextColor(mPalette.accent);
                pageLink.setBackground(HyperSettingsUi.createPillDrawable(
                        this, 0, mPalette.accentSoftBg, 8f, true));
                pageLink.setPadding(dp(8), dp(6), dp(8), dp(6));
                pageLink.setClickable(true);
                pageLink.setFocusable(true);
                pageLink.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    dialog.dismiss();
                    openExternalUrl(releaseUrl);
                });
                LinearLayout.LayoutParams linkLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                linkLp.setMarginStart(dp(4));
                footRow.addView(pageLink, linkLp);
            }

            LinearLayout.LayoutParams footLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            footLp.topMargin = dp(8);
            sheet.addView(footRow, footLp);
        }

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView cancelBtn = HyperSettingsUi.createSheetButton(
                this, mPalette, "取消", HyperSettingsUi.CapsuleStyle.SECONDARY_GRAY);
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        leftLp.setMarginEnd(dp(10));
        btnRow.addView(cancelBtn, leftLp);

        TextView primaryBtn = HyperSettingsUi.createSheetButton(
                this, mPalette, downloadable ? "下载更新" : "查看发布页",
                HyperSettingsUi.CapsuleStyle.PRIMARY_BLUE);
        primaryBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            dialog.dismiss();
            if (downloadable) {
                downloadUpdate(update);
            } else {
                openExternalUrl(releaseUrl);
            }
        });
        btnRow.addView(primaryBtn, new LinearLayout.LayoutParams(0, dp(46), 1f));

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(16);
        sheet.addView(btnRow, rowLp);

        dialog.setOnDismissListener(d -> {
            if (mUpdateDialog == dialog) {
                mUpdateDialog = null;
            }
        });
        mUpdateDialog = dialog;
        HyperSettingsUi.attachBottomSheetContent(this, dialog, sheet);
        dialog.show();
    }

    private TextView createNoteHeadingView(CharSequence text, int level, boolean first) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, level <= 2 ? 14.5f : 13.5f);
        view.setTypeface(HyperSettingsUi.typeface(500));
        view.setTextColor(mPalette.textPrimary);
        view.setIncludeFontPadding(false);
        view.setLineSpacing(dp(2.5f), 1.0f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = first ? 0 : dp(14);
        lp.bottomMargin = dp(6);
        view.setLayoutParams(lp);
        return view;
    }

    private void addNoteBlockView(
            LinearLayout container,
            ReleaseUpdate.NoteBlock block,
            ReleaseUpdate.NoteBlockType prevType) {
        boolean first = container.getChildCount() == 0;
        switch (block.type()) {
            case HEADING -> container.addView(createNoteHeadingView(
                    formatNoteSpans(block.spans(), true), block.level(), first));
            case DIVIDER -> {
                View divider = new View(this);
                divider.setBackgroundColor(mPalette.divider);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.5f)));
                lp.topMargin = dp(10);
                lp.bottomMargin = dp(10);
                container.addView(divider, lp);
            }
            case QUOTE -> {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                View bar = new View(this);
                bar.setBackground(new HyperSettingsUi.SquircleDrawable(
                        HyperSettingsUi.withAlpha(mPalette.accent, 0.55f), dpF(1.5f), dpF(1.5f), 0, 0f));
                LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                        dp(2.5f), ViewGroup.LayoutParams.MATCH_PARENT);
                barLp.topMargin = dp(2);
                barLp.bottomMargin = dp(2);
                barLp.setMarginEnd(dp(10));
                row.addView(bar, barLp);

                TextView text = new TextView(this);
                text.setText(formatNoteSpans(block.spans(), false));
                text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                text.setTypeface(HyperSettingsUi.typeface(400));
                text.setTextColor(mPalette.textSecondary);
                text.setLineSpacing(dp(3f), 1.0f);
                row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (!first) {
                    rowLp.topMargin = prevType == ReleaseUpdate.NoteBlockType.QUOTE ? dp(4) : dp(8);
                }
                container.addView(row, rowLp);
            }
            case BULLET -> {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);

                int level = block.level();
                float textSp = level == 0 ? 13.5f : 13f;
                int lineSpacingPx = dp(level == 0 ? 3.5f : 3f);

                TextView marker = new TextView(this);
                String markerText = block.marker() != null
                        ? block.marker()
                        : (level == 0 ? "•" : "–");
                marker.setText(markerText);
                marker.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp);
                marker.setTypeface(HyperSettingsUi.typeface(500));
                marker.setTextColor(level == 0 ? mPalette.textSecondary : mPalette.textTertiary);
                marker.setLineSpacing(lineSpacingPx, 1.0f);
                marker.setMinWidth(dp(block.marker() != null ? 18 : 12));
                LinearLayout.LayoutParams markerLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                markerLp.setMarginEnd(dp(4));
                row.addView(marker, markerLp);

                TextView body = new TextView(this);
                body.setText(formatNoteSpans(block.spans(), false));
                body.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp);
                body.setTypeface(HyperSettingsUi.typeface(400));
                body.setTextColor(mPalette.textSecondary);
                body.setLineSpacing(lineSpacingPx, 1.0f);
                row.addView(body, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rowLp.setMarginStart(level == 0 ? 0 : (level == 1 ? dp(14) : dp(26)));
                if (!first && prevType != ReleaseUpdate.NoteBlockType.HEADING) {
                    rowLp.topMargin = level == 0 ? dp(7) : dp(4);
                }
                container.addView(row, rowLp);
            }
            case PARAGRAPH -> {
                TextView body = new TextView(this);
                body.setText(formatNoteSpans(block.spans(), false));
                body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                body.setTypeface(HyperSettingsUi.typeface(400));
                body.setTextColor(mPalette.textSecondary);
                body.setLineSpacing(dp(3.5f), 1.0f);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (!first && prevType != ReleaseUpdate.NoteBlockType.HEADING) {
                    lp.topMargin = dp(8);
                }
                if (block.level() > 0) {
                    lp.setMarginStart(dp(8));
                }
                container.addView(body, lp);
            }
        }
    }

    private CharSequence formatNoteSpans(List<ReleaseUpdate.InlineSpan> spans, boolean isHeading) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        int codeBg = mPalette.dark ? 0x1AFFFFFF : 0x0E000000;
        for (ReleaseUpdate.InlineSpan span : spans) {
            String text = span.text();
            if (text.isEmpty()) continue;
            if (span.style() == ReleaseUpdate.InlineStyle.CODE && text.length() >= 16) {
                text = text.replace("/", "/\u200B").replace("\\", "\\\u200B");
            } else if (span.style() == ReleaseUpdate.InlineStyle.PLAIN
                    && (text.contains("https://") || text.contains("http://"))) {
                text = text.replace("/", "/\u200B");
            }
            int start = sb.length();
            sb.append(text);
            int end = sb.length();
            if (span.style() == ReleaseUpdate.InlineStyle.BOLD) {
                sb.setSpan(new TypefaceSpan(HyperSettingsUi.typeface(isHeading ? 600 : 500)),
                        start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (!isHeading) {
                    sb.setSpan(new ForegroundColorSpan(mPalette.textPrimary),
                            start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            } else if (span.style() == ReleaseUpdate.InlineStyle.CODE) {
                sb.setSpan(new BackgroundColorSpan(codeBg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new ForegroundColorSpan(mPalette.textPrimary),
                        start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new RelativeSizeSpan(0.94f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (isAsciiPrintable(span.text())) {
                    sb.setSpan(new TypefaceSpan(Typeface.MONOSPACE),
                            start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
        }
        return sb;
    }

    private static boolean isAsciiPrintable(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch < 0x20 || ch > 0x7E) return false;
        }
        return !text.isEmpty();
    }

    private void downloadUpdate(ReleaseUpdate update) {
        setUpdateStatus("正在准备下载…", true);
        new Thread(() -> {
            try {
                ReleaseUpdate.DownloadState state = ReleaseUpdate.download(getApplicationContext(), update);
                String status = switch (state) {
                    case QUEUED -> "已开始下载 " + update.tag + "，可在系统「下载」中查看。";
                    case IN_PROGRESS -> "正在下载 " + update.tag + "，可在系统「下载」中查看。";
                    case ALREADY_DOWNLOADED -> "已下载 " + update.tag + "，可在系统「下载」中打开。";
                };
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setUpdateStatus(status, false);
                });
            } catch (IOException | RuntimeException failure) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setUpdateStatus("无法开始下载，点按重试。", false);
                    if (hasWindowFocus()) showUpdateFallback("系统下载服务不可用，可前往发布页下载。",
                            REPO_URL + "/releases/tag/" + update.tag);
                });
            }
        }, "LocalAiNotif-download-update").start();
    }

    private void setUpdateStatus(String text, boolean busy) {
        mUpdateRow.row.setEnabled(!busy);
        mUpdateRow.summary.setText(text);
    }

    private void showUpdateFallback(String message, String url) {
        HyperSettingsUi.showConfirmDialog(this, mPalette, "检查更新", message, "查看发布页", false,
                () -> openExternalUrl(url));
    }

    private void openExternalUrl(String url) {
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        intent.addCategory(Intent.CATEGORY_BROWSABLE);
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            copyToClipboard("链接", url, "未找到浏览器，已复制链接");
        }
    }

    private void copyToClipboard(String label, String text, String toastMessage) {
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(this, toastMessage, Toast.LENGTH_SHORT).show();
        }
    }

    private void onExportLogClicked() {
        if (mLogExportBusy || mExportLogRow == null) return;
        mExportLogRow.row.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        setExportLogStatus("正在汇总诊断信息与各进程运行日志…", "采集中…", true);
        String uiDiagnostics = buildDiagnosticsText();
        new Thread(() -> {
            try {
                LogExporter.ExportResult result =
                        LogExporter.collect(getApplicationContext(), uiDiagnostics);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    mPendingSaveLogPath = result.file.getAbsolutePath();
                    setExportLogStatus(DEFAULT_EXPORT_LOG_SUMMARY, "导出", false);
                    showExportLogDialog(result);
                });
            } catch (IOException | RuntimeException e) {
                DiagnosticLog.e("LocalAiNotif", "Failed to collect diagnostic logs", e);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setExportLogStatus("采集失败，点按重试。", "导出", false);
                    Toast.makeText(this, "导出日志失败", Toast.LENGTH_SHORT).show();
                });
            }
        }, "LocalAiNotif-export-log").start();
    }

    private void setExportLogStatus(String summaryText, String valueText, boolean busy) {
        mLogExportBusy = busy;
        if (mExportLogRow == null) return;
        mExportLogRow.row.setEnabled(!busy);
        mExportLogRow.summary.setText(summaryText);
        mExportLogRow.value.setText(valueText);
    }

    private void showExportLogDialog(LogExporter.ExportResult result) {
        if (mExportDialog != null && mExportDialog.isShowing()) {
            mExportDialog.dismiss();
        }
        Dialog dialog = HyperSettingsUi.createBottomSheetDialog(this, mPalette);
        LinearLayout sheet = HyperSettingsUi.createDialogCard(this, mPalette);
        sheet.setPadding(dp(20), dp(22), dp(20), dp(20));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("导出运行日志");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        title.setTypeface(HyperSettingsUi.typeface(500));
        title.setTextColor(mPalette.textPrimary);
        title.setIncludeFontPadding(false);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView sizeBadge = HyperSettingsUi.createInlineBadge(
                this, mPalette, ModelCatalog.formatBytes(result.sizeBytes), true);
        sizeBadge.setSingleLine(true);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.setMarginStart(dp(8));
        titleRow.addView(sizeBadge, badgeLp);
        sheet.addView(titleRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView fileMeta = new TextView(this);
        fileMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        fileMeta.setTypeface(HyperSettingsUi.typeface(400));
        fileMeta.setTextColor(mPalette.textSecondary);
        fileMeta.setLineSpacing(dp(2.5f), 1.0f);
        HyperSettingsUi.setPathText(fileMeta, result.fileName);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        metaLp.topMargin = dp(8);
        sheet.addView(fileMeta, metaLp);

        LinearLayout summaryCard = new LinearLayout(this);
        summaryCard.setOrientation(LinearLayout.VERTICAL);
        summaryCard.setBackground(new HyperSettingsUi.SquircleDrawable(
                mPalette.previewStageBg, dpF(14f), dpF(14f), mPalette.previewStageBorder, dpF(0.8f)));
        summaryCard.setPadding(dp(14), dp(12), dp(14), dp(12));

        addExportSummaryRow(
                summaryCard,
                "诊断与配置状态",
                result.providerResponded ? "已包含" : "部分（引擎未响应）",
                result.providerResponded ? mPalette.statusReady : mPalette.statusWarn,
                true);

        LogExporter.ProcessReport sysRep = result.reportOf(LogExporter.PROC_SYSTEM_SERVER);
        boolean sysOk = sysRep != null && sysRep.responded;
        addExportSummaryRow(
                summaryCard,
                "系统服务 Hook",
                sysOk ? ("已采集 " + sysRep.entryCount + " 条") : "未响应",
                sysOk ? mPalette.statusReady : mPalette.statusWarn,
                false);

        LogExporter.ProcessReport uiRep = result.reportOf(LogExporter.PROC_SYSTEM_UI);
        boolean uiOk = uiRep != null && uiRep.responded;
        addExportSummaryRow(
                summaryCard,
                "系统界面 Hook",
                uiOk ? ("已采集 " + uiRep.entryCount + " 条") : "未响应",
                uiOk ? mPalette.statusReady : mPalette.statusWarn,
                false);

        String inferenceText = result.inferenceHistoryLines > 0
                ? ("历史 " + result.inferenceHistoryLines + " 行 · 实时 " + result.appLogcatLines + " 行")
                : ("实时 " + result.appLogcatLines + " 行");
        addExportSummaryRow(
                summaryCard,
                "推理与原生日志",
                inferenceText,
                (result.inferenceHistoryLines > 0 || result.appLogcatLines > 0)
                        ? mPalette.statusReady
                        : mPalette.textSecondary,
                false);

        if (result.crashLines > 0) {
            addExportSummaryRow(
                    summaryCard,
                    "崩溃日志",
                    "捕获 " + result.crashLines + " 行",
                    mPalette.danger,
                    false);
        }
        LogExporter.ProcessReport settingsRep = result.reportOf(LogExporter.PROC_SETTINGS);
        LogExporter.ProcessReport miuiNotifRep = result.reportOf(LogExporter.PROC_MIUI_NOTIF);
        int extraEntries = (settingsRep != null && settingsRep.responded ? settingsRep.entryCount : 0)
                + (miuiNotifRep != null && miuiNotifRep.responded ? miuiNotifRep.entryCount : 0);
        if ((settingsRep != null && settingsRep.responded) || (miuiNotifRep != null && miuiNotifRep.responded)) {
            addExportSummaryRow(
                    summaryCard,
                    "其他系统 Hook",
                    "已采集 " + extraEntries + " 条",
                    mPalette.statusReady,
                    false);
        }

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = dp(14);
        sheet.addView(summaryCard, cardLp);

        LinearLayout footRow = new LinearLayout(this);
        footRow.setOrientation(LinearLayout.HORIZONTAL);
        footRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView hint = new TextView(this);
        hint.setText((!sysOk || !uiOk)
                ? "已隐藏通知标题。更新模块后软重启可采集完整 Hook 日志。"
                : "已自动隐藏通知标题，不含通知正文与摘要。");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        hint.setTypeface(HyperSettingsUi.typeface(400));
        hint.setTextColor(mPalette.textSecondary);
        hint.setLineSpacing(dp(2f), 1.0f);
        footRow.addView(hint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView saveAsLink = new TextView(this);
        saveAsLink.setText("另存为…");
        saveAsLink.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        saveAsLink.setTypeface(HyperSettingsUi.typeface(500));
        saveAsLink.setTextColor(mPalette.accent);
        saveAsLink.setBackground(HyperSettingsUi.createPillDrawable(
                this, 0, mPalette.accentSoftBg, 8f, true));
        saveAsLink.setPadding(dp(8), dp(6), dp(8), dp(6));
        saveAsLink.setClickable(true);
        saveAsLink.setFocusable(true);
        saveAsLink.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            dialog.dismiss();
            launchSaveLogAsPicker(result.fileName);
        });
        LinearLayout.LayoutParams linkLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        linkLp.setMarginStart(dp(6));
        footRow.addView(saveAsLink, linkLp);

        LinearLayout.LayoutParams footLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        footLp.topMargin = dp(10);
        sheet.addView(footRow, footLp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView shareBtn = HyperSettingsUi.createSheetButton(
                this, mPalette, "分享", HyperSettingsUi.CapsuleStyle.SECONDARY_GRAY);
        shareBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            dialog.dismiss();
            shareExportedLog(result);
        });
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        leftLp.setMarginEnd(dp(10));
        btnRow.addView(shareBtn, leftLp);

        TextView saveBtn = HyperSettingsUi.createSheetButton(
                this, mPalette, "保存到下载", HyperSettingsUi.CapsuleStyle.PRIMARY_BLUE);
        saveBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            dialog.dismiss();
            saveExportedLogToDownloads(result);
        });
        btnRow.addView(saveBtn, new LinearLayout.LayoutParams(0, dp(46), 1f));

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(16);
        sheet.addView(btnRow, rowLp);

        dialog.setOnDismissListener(d -> {
            if (mExportDialog == dialog) {
                mExportDialog = null;
            }
        });
        mExportDialog = dialog;
        HyperSettingsUi.attachBottomSheetContent(this, dialog, sheet);
        dialog.show();
    }

    private void addExportSummaryRow(
            LinearLayout container, String labelText, String statusText, int statusColor, boolean first) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView label = new TextView(this);
        label.setText(labelText);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        label.setTypeface(HyperSettingsUi.typeface(400));
        label.setTextColor(mPalette.textSecondary);
        label.setIncludeFontPadding(false);
        row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView status = new TextView(this);
        status.setText(statusText);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        status.setTypeface(HyperSettingsUi.typeface(500));
        status.setTextColor(statusColor);
        status.setIncludeFontPadding(false);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.setMarginStart(dp(12));
        row.addView(status, statusLp);

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (!first) {
            rowLp.topMargin = dp(9);
        }
        container.addView(row, rowLp);
    }

    private void saveExportedLogToDownloads(LogExporter.ExportResult result) {
        setExportLogStatus("正在保存到「下载」文件夹…", "保存中…", true);
        new Thread(() -> {
            try {
                String savedPath = LogExporter.saveToDownloads(
                        getApplicationContext(), result.file, result.fileName);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setExportLogStatus("已保存到 " + savedPath, "导出", false);
                    Toast.makeText(this, "已保存到「下载/LocalAiNotif」文件夹", Toast.LENGTH_LONG).show();
                });
            } catch (IOException | RuntimeException e) {
                DiagnosticLog.e("LocalAiNotif", "Failed to save log to Downloads", e);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    setExportLogStatus("保存失败，点按重试。", "导出", false);
                    Toast.makeText(this, "保存到下载失败，可尝试「另存为」", Toast.LENGTH_SHORT).show();
                });
            }
        }, "LocalAiNotif-save-log-downloads").start();
    }

    private void shareExportedLog(LogExporter.ExportResult result) {
        try {
            startActivity(LogExporter.createShareIntent(result.file, result.fileName));
        } catch (RuntimeException e) {
            DiagnosticLog.w("LocalAiNotif", "Failed to share exported log", e);
            Toast.makeText(this, "无法打开分享菜单，请使用「保存到下载」", Toast.LENGTH_SHORT).show();
        }
    }

    @SuppressWarnings("deprecation")
    private void launchSaveLogAsPicker(String fileName) {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TITLE, fileName);
        try {
            startActivityForResult(intent, REQUEST_CODE_SAVE_LOG_AS);
        } catch (RuntimeException e) {
            DiagnosticLog.w("LocalAiNotif", "Failed to launch SAF create document picker", e);
            Toast.makeText(this, "系统未提供文件选择器，请使用「保存到下载」", Toast.LENGTH_SHORT).show();
        }
    }

    private String buildDiagnosticsText() {
        StringBuilder sb = new StringBuilder();
        sb.append("LocalAiNotif 诊断信息\n");
        sb.append("版本: ").append(resolveFullVersionLabel()).append('\n');
        sb.append("LSPosed 框架: ").append(resolveFrameworkDisplay()).append('\n');
        sb.append("LSPosed 自注入: ").append(ModuleStatus.isSelfHooked() ? "已注入" : "未注入").append('\n');
        sb.append("system_server Hook: ")
                .append(isCurrentSystemHookVerified()
                        ? "运行中 (code=" + mSystemHookVersionCode + ")"
                        : (mSystemHookActive ? "旧版运行中（需软重启）" : "未检测到"))
                .append('\n');
        sb.append("设备与系统: ").append(buildDeviceSummary()).append('\n');
        if (mModelStatusRow != null) {
            sb.append("模型与引擎: ")
                    .append(mModelStatusRow.value.getText())
                    .append(" / ")
                    .append(mModelStatusRow.summary.getText())
                    .append('\n');
        }
        sb.append("推理后端: ").append(buildBackendDiagnosticsSummary()).append('\n');
        sb.append("系统设置入口: ").append(mShowInSystemSettings ? "开启" : "关闭").append('\n');
        sb.append("隐藏桌面图标: ").append(isLauncherIconHidden() ? "开启" : "关闭");
        return sb.toString();
    }

    private String buildBackendDiagnosticsSummary() {
        if (mLastConfig == null) return "未知";
        if (Config.isMimoBackend(mLastConfig.getString(Config.KEY_INFERENCE_BACKEND))) {
            return mLastConfig.getBoolean(Config.KEY_MODEL_READY) ? "系统 MiMo（推理已验证）"
                    : mLastConfig.getBoolean(MiMoProtocol.KEY_CONNECTED) ? "系统 MiMo（已连接，待验证）"
                    : "系统 MiMo（等待连接）";
        }
        String pref = Config.sanitizeMnnBackend(
                mLastConfig.getString(Config.KEY_MNN_BACKEND, Config.DEFAULT_MNN_BACKEND));
        String active = mLastConfig.getString(Config.KEY_ACTIVE_BACKEND, "");
        int hexArch = mLastConfig.getInt(Config.KEY_HEXAGON_ARCH, 0);
        String fallback = mLastConfig.getString(Config.KEY_BACKEND_FALLBACK_REASON, "");
        String activeLabel = Config.formatActiveBackendLabel(active, hexArch);
        StringBuilder sb = new StringBuilder();
        sb.append("偏好=").append(Config.backendShortLabel(pref));
        sb.append(", 当前=").append(activeLabel.isEmpty() ? "未加载" : activeLabel);
        sb.append(", DSP=").append(hexArch > 0 ? String.format(java.util.Locale.ROOT, "v%02x", hexArch) : "无");
        if (fallback != null && !fallback.isEmpty()) {
            sb.append(" (").append(fallback).append(')');
        }
        return sb.toString();
    }

    private String buildDeviceSummary() {
        String market = getSystemProperty("ro.product.marketname");
        String device = !market.isEmpty() ? market : Build.MODEL;
        String osInc = getSystemProperty("ro.mi.os.version.incremental");
        String osName = getSystemProperty("ro.mi.os.version.name");
        String hyperOs = !osInc.isEmpty() ? osInc : osName;

        StringBuilder sb = new StringBuilder();
        if (device != null && !device.isEmpty()) {
            sb.append(device).append(" · ");
        }
        sb.append("Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(')');
        if (!hyperOs.isEmpty()) {
            sb.append(" · HyperOS ").append(hyperOs.startsWith("OS") ? hyperOs.substring(2) : hyperOs);
        }
        return sb.toString();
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

    private int resolveCurrentVersionCode() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            return (int) info.getLongVersionCode();
        } catch (PackageManager.NameNotFoundException ignored) {
            return Config.MODULE_VERSION_CODE;
        }
    }

    private String resolveFullVersionLabel() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            String name = info.versionName != null ? info.versionName : Config.MODULE_VERSION_NAME;
            return "v" + name + " (" + info.getLongVersionCode() + ")";
        } catch (PackageManager.NameNotFoundException ignored) {
            return "v" + Config.MODULE_VERSION_NAME;
        }
    }

    private void makeStaticInfoRow(HyperSettingsUi.NavRowParts parts) {
        parts.chevron.setVisibility(View.GONE);
        parts.row.setClickable(false);
        parts.row.setFocusable(false);
        parts.row.setBackground(null);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) parts.value.getLayoutParams();
        if (lp != null) {
            lp.setMarginEnd(0);
            parts.value.setLayoutParams(lp);
        }
    }

    private int dp(float value) {
        return HyperSettingsUi.dp(this, value);
    }

    private float dpF(float value) {
        return HyperSettingsUi.dpF(this, value);
    }

    private static final class SquircleIconView extends View {
        private final Drawable mDrawable;
        private final float mRadiusPx;
        private final Path mClipPath = new Path();
        private final RectF mBoundsF = new RectF();

        SquircleIconView(Context context, Drawable drawable, float radiusPx) {
            super(context);
            mDrawable = drawable != null ? drawable.mutate() : null;
            mRadiusPx = radiusPx;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            mBoundsF.set(0f, 0f, w, h);
            HyperSettingsUi.buildSquirclePath(mBoundsF, mRadiusPx, mClipPath);
            if (mDrawable != null) {
                mDrawable.setBounds(0, 0, w, h);
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (mDrawable == null || mClipPath.isEmpty()) return;
            int save = canvas.save();
            canvas.clipPath(mClipPath);
            mDrawable.draw(canvas);
            canvas.restoreToCount(save);
        }
    }

    private static final class MaxHeightScrollView extends ScrollView {
        private final int mMaxHeightPx;

        MaxHeightScrollView(Context context, int maxHeightPx) {
            super(context);
            mMaxHeightPx = maxHeightPx;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int mode = MeasureSpec.getMode(heightMeasureSpec);
            int size = MeasureSpec.getSize(heightMeasureSpec);
            int maxHeight = mode == MeasureSpec.UNSPECIFIED ? mMaxHeightPx : Math.min(size, mMaxHeightPx);
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST));
        }
    }
}
