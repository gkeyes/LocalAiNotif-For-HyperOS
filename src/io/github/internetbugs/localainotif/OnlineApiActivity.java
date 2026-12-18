package io.github.internetbugs.localainotif;

import android.app.Activity;
import android.app.Dialog;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.method.PasswordTransformationMethod;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** Independent online settings. The local backend is never changed here. */
public final class OnlineApiActivity extends Activity {
    // Serialize calls across recreation so a new page cannot read before an outstanding save.
    private static final Executor IO = Executors.newSingleThreadExecutor();
    private static final String DISCLOSURE = "发送到你配置的服务。请求可能包含通知标题、正文、应用名和在线提示词，分类还会包含包名和通道。本地提示词不会发送。"
            + "同一通知可能分别请求分类和摘要。服务可能收费并记录请求。敏感识别可能遗漏。";
    private static final String ORIGIN_CHANGE = "更换服务主机或端口会删除原密钥并暂停在线推理，需重新填写密钥并开启。";

    private HyperSettingsUi.Palette mPalette;
    private HyperSettingsUi.SwitchRowParts mOnlineRow;
    private HyperSettingsUi.SwitchRowParts mSensitiveRow;
    private HyperSettingsUi.NavRowParts mUrlRow;
    private HyperSettingsUi.NavRowParts mModelRow;
    private HyperSettingsUi.NavRowParts mEffortRow;
    private HyperSettingsUi.NavRowParts mKeyRow;
    private HyperSettingsUi.NavRowParts mDeleteRow;
    private HyperSettingsUi.NavRowParts mTestRow;
    private LinearLayout mRetryCard;
    private TextView mBackendStatus;
    private TextView mTestStatus;
    private Settings mSettings;
    private Dialog mDialog;
    private EditText mSecretInput;
    private boolean mBusy;
    private boolean mTesting;
    private boolean mReadFailed;
    private boolean mResumed;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        boolean dark = HyperSettingsUi.applyTheme(this);
        super.onCreate(savedInstanceState);
        mPalette = HyperSettingsUi.Palette.of(dark);
        HyperSettingsUi.configureEdgeToEdge(this, mPalette);
        setContentView(buildView());
    }

    @Override
    protected void onResume() {
        super.onResume();
        mResumed = true;
        if (!mBusy) request(OnlineApi.GET, null);
    }

    @Override
    protected void onPause() {
        mResumed = false;
        // No editor drafts survive leaving the foreground, especially an unsubmitted secret.
        if (mSecretInput != null) mSecretInput.getText().clear();
        if (mDialog != null) mDialog.dismiss();
        super.onPause();
    }

    private View buildView() {
        HyperSettingsUi.PageShell shell = HyperSettingsUi.buildPageShell(this, mPalette, "在线 API", true);
        LinearLayout content = shell.content;

        mRetryCard = HyperSettingsUi.createGroupCard(this, mPalette, 12);
        mRetryCard.addView(nav("重新读取设置", "暂时无法读取在线 API 设置。", null,
                true, true, v -> request(OnlineApi.GET, null)).row);
        mRetryCard.setVisibility(View.GONE);
        content.addView(mRetryCard);

        content.addView(HyperSettingsUi.createSmallTitle(this, mPalette, "推理与隐私", 4));
        LinearLayout policy = HyperSettingsUi.createGroupCard(this, mPalette, 0);
        mOnlineRow = HyperSettingsUi.createSwitchRow(this, mPalette, "启用在线 API",
                "符合条件的通知优先在线处理，出错时回退本地。", false, true, false);
        mOnlineRow.row.setOnClickListener(v -> changePolicy(v, true));
        policy.addView(mOnlineRow.row);
        policy.addView(HyperSettingsUi.createInsetDivider(this, mPalette));
        mSensitiveRow = HyperSettingsUi.createSwitchRow(this, mPalette, "敏感通知仅本地处理",
                "识别为敏感的通知不外发；识别可能遗漏。", true, false, true);
        mSensitiveRow.row.setOnClickListener(v -> changePolicy(v, false));
        policy.addView(mSensitiveRow.row);
        content.addView(policy);
        mBackendStatus = HyperSettingsUi.createFooter(this, mPalette, "正在读取设置…");
        ((LinearLayout.LayoutParams) mBackendStatus.getLayoutParams()).bottomMargin = 0;
        content.addView(mBackendStatus);

        content.addView(HyperSettingsUi.createSmallTitle(this, mPalette, "服务配置", 20));
        LinearLayout service = HyperSettingsUi.createGroupCard(this, mPalette, 0);
        mUrlRow = nav("HTTPS 地址", "使用支持 OpenAI 接口的 HTTPS 服务，也支持 OpenCode。", "未填写",
                true, false, v -> {
                    if (canChange()) edit(OnlineApi.URL, "HTTPS 地址", "https://api.example.com/v1",
                            mSettings.keySet() ? ORIGIN_CHANGE
                                    : "可填域名或 /v1；OpenCode 可填 /inference 或 /inference/go，会自动补全接口路径。其他路径请填完整接口地址。");
                });
        mUrlRow.summary.setTextDirection(View.TEXT_DIRECTION_LTR);
        mUrlRow.summary.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_SIMPLE);
        mUrlRow.summary.setMaxLines(3);
        mUrlRow.summary.setEllipsize(TextUtils.TruncateAt.END);
        service.addView(mUrlRow.row);
        service.addView(HyperSettingsUi.createInsetDivider(this, mPalette));
        mModelRow = nav("模型名称", "填写服务商提供的模型名。", "未填写",
                false, false, v -> edit(OnlineApi.MODEL, "模型名称", "服务商提供的模型名", null));
        mModelRow.summary.setMaxLines(2);
        mModelRow.summary.setEllipsize(TextUtils.TruncateAt.END);
        service.addView(mModelRow.row);
        service.addView(HyperSettingsUi.createInsetDivider(this, mPalette));
        mEffortRow = nav("思考强度", "仅影响在线 API。关闭最快，低、中、高逐级增加思考深度。", "—",
                false, false, v -> chooseEffort());
        service.addView(mEffortRow.row);
        service.addView(HyperSettingsUi.createInsetDivider(this, mPalette));
        mKeyRow = nav("API 密钥", "先保存 HTTPS 地址。已保存的密钥不会显示。", "未设置",
                false, false, v -> {
                    if (canChange()) edit(OnlineApi.KEY, mSettings.keySet() ? "更换 API 密钥" : "设置 API 密钥",
                            "输入新的密钥", "已保存的密钥不会显示。");
                });
        service.addView(mKeyRow.row);
        service.addView(HyperSettingsUi.createInsetDivider(this, mPalette));
        mDeleteRow = nav("删除 API 密钥", "删除后暂停在线推理。", null,
                false, true, v -> confirmDelete());
        service.addView(mDeleteRow.row);
        content.addView(service);

        content.addView(HyperSettingsUi.createSmallTitle(this, mPalette, "连接检查", 20));
        LinearLayout test = HyperSettingsUi.createGroupCard(this, mPalette, 0);
        mTestRow = nav("测试连接", "无需启用在线 API。只发送虚构内容，不含真实通知或自定义提示词，不回退本地。服务可能收费。",
                "测试", true, true, v -> startTest());
        test.addView(mTestRow.row);
        content.addView(test);
        mTestStatus = HyperSettingsUi.createFooter(this, mPalette, "正在读取最近一次调用状态…");
        mTestStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(mTestStatus);
        render(false);
        return shell.root;
    }

    private HyperSettingsUi.NavRowParts nav(String title, String summary, String value, boolean top,
                                            boolean bottom, View.OnClickListener listener) {
        HyperSettingsUi.NavRowParts parts = HyperSettingsUi.createNavRow(this, mPalette,
                title, summary, value, false, top, bottom);
        parts.row.setOnClickListener(listener);
        return parts;
    }

    private void render(boolean animate) {
        Settings settings = mSettings;
        boolean loaded = settings != null;
        boolean ready = loaded && settings.configured();
        String unavailable = mReadFailed ? "状态未知，请重新读取设置。" : "正在读取设置…";
        mOnlineRow.toggle.setVisibility(loaded ? View.VISIBLE : View.INVISIBLE);
        mSensitiveRow.toggle.setVisibility(loaded ? View.VISIBLE : View.INVISIBLE);
        mOnlineRow.toggle.setChecked(loaded && settings.enabled(), animate);
        mOnlineRow.summary.setText(!loaded ? unavailable : ready
                ? "符合条件的通知优先在线处理，出错时回退本地。"
                : "需先填写 HTTPS 地址、模型名称和 API 密钥。");
        mSensitiveRow.toggle.setChecked(!loaded || settings.sensitiveLocal(), animate);
        mSensitiveRow.summary.setText(!loaded ? unavailable : settings.sensitiveLocal()
                ? "识别为敏感的通知不外发，例如验证码、取件码和支付提醒。识别可能遗漏。"
                : "在线 API 开启时，所有符合任务条件的通知都可在线处理。");
        if (loaded) {
            String backend = Config.isMimoBackend(settings.backend()) ? "系统 MiMo" : "MNN 本地模型";
            mBackendStatus.setText("当前本地后端：" + backend + (settings.localAvailable()
                    ? "。" : "（暂不可用）。仅本地处理的通知不会因此外发，此时相应的 AI 推理可能无法完成。"));
        } else {
            mBackendStatus.setText(mReadFailed ? "本地后端状态未读取。" : "正在读取设置…");
        }
        boolean hasUrl = loaded && !settings.url().isEmpty();
        boolean hasModel = loaded && !settings.model().isEmpty();
        boolean hasKey = loaded && settings.keySet();
        mUrlRow.value.setText(!loaded ? "—" : hasUrl ? "已填写" : "未填写");
        mUrlRow.summary.setText(hasUrl ? settings.url() : "使用支持 OpenAI 接口的 HTTPS 服务，也支持 OpenCode。");
        mModelRow.value.setText(!loaded ? "—" : hasModel ? "已填写" : "未填写");
        mModelRow.summary.setText(hasModel ? settings.model() : "填写服务商提供的模型名。");
        mEffortRow.value.setVisibility(View.VISIBLE);
        mEffortRow.value.setText(loaded ? effortLabel(settings.effort()) : "—");
        mKeyRow.value.setText(!loaded ? "—" : hasKey ? "已设置" : "未设置");
        mKeyRow.summary.setText(!hasUrl ? "先保存 HTTPS 地址。"
                : hasKey ? "点按更换。已保存的密钥不会显示。" : "点按输入密钥，不会回显。");
        mTestStatus.setText(mTesting ? "正在测试在线连接…" : !loaded
                ? (mReadFailed ? "最近一次调用：状态未读取" : "正在读取最近一次调用状态…")
                : "最近一次调用：" + (settings.last().isEmpty() ? "暂无记录" : settings.last()));
        mTestRow.value.setText(mTesting ? "测试中" : !loaded ? "—" : ready ? "测试" : "待配置");
        renderActions();
    }

    private void renderActions() {
        boolean editable = mSettings != null && !mReadFailed;
        actionable(mOnlineRow.row, editable && (mSettings.enabled() || mSettings.configured()));
        actionable(mSensitiveRow.row, editable);
        actionable(mUrlRow.row, editable);
        actionable(mModelRow.row, editable);
        actionable(mEffortRow.row, editable);
        actionable(mKeyRow.row, editable && !mSettings.url().isEmpty());
        actionable(mDeleteRow.row, editable && mSettings.keySet());
        actionable(mTestRow.row, editable && mSettings.configured());
        mRetryCard.setVisibility(mReadFailed && !mBusy ? View.VISIBLE : View.GONE);
    }

    private void actionable(View row, boolean allowed) {
        row.setClickable(allowed && !mBusy);
        row.setEnabled(allowed && !mBusy);
        // Distinguish missing prerequisites, not a short IPC round-trip, from actionable rows.
        row.setAlpha(allowed ? 1f : 0.65f);
    }

    private boolean canChange() {
        return mResumed && !isFinishing() && !isDestroyed() && !mBusy && !mReadFailed && mSettings != null;
    }

    private void changePolicy(View view, boolean online) {
        if (!canChange() || mDialog != null) return;
        boolean target = online ? !mSettings.enabled() : !mSettings.sensitiveLocal();
        if (online && target && !mSettings.configured()) return;
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        if (online && target) {
            String scope = mSettings.sensitiveLocal() ? "未被识别为敏感且符合任务条件的通知会"
                    : "所有符合任务条件的通知（包括敏感通知）都可能";
            confirm("启用在线 API", scope + DISCLOSURE, "确认启用", false,
                    () -> savePolicy(true, true, true));
        } else if (!online && !target) {
            confirm("允许敏感通知外发？", "关闭保护后，启用在线 API 时，所有符合任务条件的通知（包括敏感通知）都可能"
                    + DISCLOSURE, "关闭保护", true, () -> savePolicy(false, false, true));
        } else {
            savePolicy(online, target, false);
        }
    }

    private void savePolicy(boolean online, boolean target, boolean confirmed) {
        if (!canChange()) return;
        Bundle delta = new Bundle();
        delta.putBoolean(online ? OnlineApi.ENABLED : OnlineApi.SENSITIVE_LOCAL, target);
        if (confirmed) delta.putBoolean(OnlineApi.CONFIRMED, true);
        (online ? mOnlineRow : mSensitiveRow).toggle.setChecked(target, true);
        save(delta);
    }

    private void confirmDelete() {
        if (!canChange() || mDialog != null || !mSettings.keySet()) return;
        confirm("删除 API 密钥？", "删除后暂停在线推理，仍保留地址和模型名称。", "删除密钥", true, () -> {
            Bundle delta = new Bundle();
            delta.putString(OnlineApi.KEY, "");
            save(delta);
        });
    }

    private void chooseEffort() {
        if (!canChange() || mDialog != null) return;
        Dialog dialog = HyperSettingsUi.createBottomSheetDialog(this, mPalette);
        LinearLayout card = HyperSettingsUi.createDialogCard(this, mPalette);
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(20), dp(18), dp(20), dp(12));
        TextView heading = new TextView(this);
        heading.setText("思考强度");
        heading.setTextSize(17.5f);
        heading.setTypeface(HyperSettingsUi.typeface(500));
        heading.setTextColor(mPalette.textPrimary);
        sheet.addView(heading);
        TextView info = new TextView(this);
        info.setText("仅影响在线 API。关闭最快；不同服务商会按自身支持的档位映射，被拒绝时自动去掉该参数重试。");
        info.setTextSize(13.5f);
        info.setLineSpacing(dp(3), 1.0f);
        info.setTextColor(mPalette.textSecondary);
        info.setPadding(0, dp(6), 0, 0);
        sheet.addView(info);
        for (OnlineStore.Effort effort : OnlineStore.Effort.values()) {
            TextView choice = HyperSettingsUi.createSheetButton(this, mPalette, effortLabel(effort),
                    mSettings.effort() == effort ? HyperSettingsUi.CapsuleStyle.PRIMARY_BLUE
                            : HyperSettingsUi.CapsuleStyle.SECONDARY_GRAY);
            choice.setMinHeight(dp(46));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.topMargin = dp(8);
            choice.setOnClickListener(v -> {
                if (!canChange() || mDialog != dialog || !dialog.isShowing()) return;
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                dialog.dismiss();
                Bundle delta = new Bundle();
                delta.putString(OnlineApi.EFFORT, effort.wire);
                save(delta);
            });
            sheet.addView(choice, params);
        }
        TextView cancel = HyperSettingsUi.createSheetButton(this, mPalette, "取消",
                HyperSettingsUi.CapsuleStyle.SECONDARY_GRAY);
        cancel.setMinHeight(dp(46));
        cancel.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cancelParams.topMargin = dp(12);
        sheet.addView(cancel, cancelParams);
        card.addView(sheet);
        HyperSettingsUi.attachBottomSheetContent(this, dialog, card);
        trackDialog(dialog, null);
        dialog.show();
    }

    private static String effortLabel(OnlineStore.Effort effort) {
        return switch (effort) {
            case OFF -> "关闭";
            case LOW -> "低";
            case MEDIUM -> "中";
            case HIGH -> "高";
        };
    }

    private void confirm(String title, String body, String button, boolean destructive, Runnable action) {
        trackDialog(HyperSettingsUi.showConfirmDialog(this, mPalette, title, body, button, destructive, action), null);
    }

    private void edit(String field, String title, String hint, String helper) {
        if (!canChange() || mDialog != null) return;
        boolean secret = OnlineApi.KEY.equals(field);
        boolean endpoint = OnlineApi.URL.equals(field);
        if (secret && mSettings.url().isEmpty()) return;
        Dialog dialog = HyperSettingsUi.createBottomSheetDialog(this, mPalette);
        LinearLayout card = HyperSettingsUi.createDialogCard(this, mPalette);
        ScrollView scroll = new ScrollView(this);
        scroll.setSmoothScrollingEnabled(false);
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(20), dp(18), dp(20), dp(12));
        scroll.addView(sheet, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scroll);

        TextView heading = new TextView(this);
        heading.setText(title);
        heading.setTextSize(17.5f);
        heading.setTypeface(HyperSettingsUi.typeface(500));
        heading.setTextColor(mPalette.textPrimary);
        sheet.addView(heading);

        // Leave the field adjacent to its actions when a short viewport scrolls past the help.
        TextView info = new TextView(this);
        info.setTextSize(13.5f);
        info.setLineSpacing(dp(3), 1.0f);
        info.setPadding(0, dp(6), 0, 0);
        info.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        showHint(info, helper, false);
        sheet.addView(info);

        EditText input = new EditText(this);
        input.setId(View.generateViewId());
        heading.setLabelFor(input.getId());
        input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD : endpoint ? InputType.TYPE_TEXT_VARIATION_URI : 0));
        input.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_ACTION_DONE);
        input.setSaveEnabled(false);
        input.setSaveFromParentEnabled(false);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setBackground(new HyperSettingsUi.SquircleDrawable(mPalette.secondaryBtnBg,
                dp(12), dp(12), mPalette.accent, dp(1)));
        input.setPadding(dp(12), dp(8), dp(12), dp(8));
        input.setMinHeight(dp(48));
        input.setTextSize(16f);
        input.setTextColor(mPalette.textPrimary);
        input.setHintTextColor(mPalette.textSecondary);
        input.setHint(hint);
        if (endpoint || secret) input.setTextDirection(View.TEXT_DIRECTION_LTR);
        if (secret) {
            input.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO);
            input.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES);
            input.setTransformationMethod(new PasswordTransformationMethod() {
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    // Keep all characters masked, even if the system previews the last password character.
                }
            });
        } else {
            input.setText(endpoint ? mSettings.url() : mSettings.model());
            input.setSelection(input.length());
        }
        LinearLayout.LayoutParams fieldParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fieldParams.topMargin = dp(8);
        sheet.addView(input, fieldParams);

        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) {
                if (info.isActivated()) showHint(info, helper, false);
            }
        });
        Runnable reveal = () -> {
            if (input.hasFocus() && scroll.getHeight() > 0) {
                scroll.scrollTo(0, editorScrollY(scroll.getHeight(), sheet.getHeight(), input.getTop(),
                        input.getBottom(), info.isActivated() ? info.getTop() : -1));
            }
        };
        View.OnLayoutChangeListener resized = (v, l, t, r, b, oldL, oldT, oldR, oldB) -> reveal.run();
        scroll.addOnLayoutChangeListener(resized);
        sheet.addOnLayoutChangeListener(resized);

        LinearLayout buttons = new LinearLayout(this);
        TextView cancel = HyperSettingsUi.createSheetButton(this, mPalette, "取消",
                HyperSettingsUi.CapsuleStyle.SECONDARY_GRAY);
        cancel.setOnClickListener(v -> dialog.dismiss());
        cancel.setMinHeight(dp(48));
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        left.setMarginEnd(dp(10));
        buttons.addView(cancel, left);
        TextView commit = HyperSettingsUi.createSheetButton(this, mPalette, "保存",
                HyperSettingsUi.CapsuleStyle.PRIMARY_BLUE);
        commit.setMinHeight(dp(48));
        commit.setOnClickListener(v -> {
            if (!canChange() || mDialog != dialog || !dialog.isShowing()) return;
            String value = input.getText().toString();
            if (!secret) value = value.trim();
            String error = editorError(field, value);
            if (error != null) {
                input.requestFocus();
                showHint(info, error, true);
                info.post(reveal); // An error can replace a same-height hint without a new layout.
                return;
            }
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            Bundle delta = new Bundle();
            delta.putString(field, value);
            if (secret) {
                input.getText().clear();
                dialog.dismiss();
                save(delta);
            } else if (endpoint && !mSettings.url().isEmpty() && (mSettings.keySet() || mSettings.enabled())
                    && !OnlineClient.sameOrigin(mSettings.url(), value)) {
                dialog.dismiss();
                confirm("更换服务地址？", ORIGIN_CHANGE, "更换地址", true, () -> save(delta));
            } else {
                // Keep only non-secret drafts editable on a failed write. Revalidate on retry.
                commit.setText("保存中…");
                commit.setEnabled(false);
                cancel.setText("关闭");
                input.setEnabled(false);
                save(delta, failure -> {
                    if (mDialog != dialog || !dialog.isShowing()) return;
                    if (failure == null || mReadFailed) {
                        dialog.dismiss();
                        return;
                    }
                    commit.setText("保存");
                    commit.setEnabled(true);
                    cancel.setText("取消");
                    input.setEnabled(true);
                    input.requestFocus();
                    showHint(info, failure, true);
                    info.post(reveal);
                });
            }
        });
        input.setOnEditorActionListener((view, action, event) -> {
            boolean enter = event != null && (event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    || event.getKeyCode() == KeyEvent.KEYCODE_NUMPAD_ENTER) && event.hasNoModifiers();
            if (action != EditorInfo.IME_ACTION_DONE && !enter) return false;
            if (event == null || (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled())) commit.performClick();
            return true;
        });
        buttons.addView(commit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionParams.topMargin = dp(10);
        sheet.addView(buttons, actionParams);
        HyperSettingsUi.attachBottomSheetContent(this, dialog, card, input);
        Window window = dialog.getWindow();
        if (secret && window != null) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        trackDialog(dialog, secret ? input : null);
        dialog.show();
    }

    private void showHint(TextView info, String text, boolean error) {
        info.setActivated(error);
        info.setTextColor(error ? mPalette.danger : mPalette.textSecondary);
        info.setText(text);
        info.setVisibility(TextUtils.isEmpty(text) ? View.GONE : View.VISIBLE);
    }

    // Favor the field over the buttons if even those two rows cannot fit. Everything stays scrollable.
    static int editorScrollY(int viewport, int content, int fieldTop, int fieldBottom, int errorTop) {
        if (viewport < fieldBottom - fieldTop) return (fieldTop + fieldBottom) / 2 - viewport / 2;
        int y = Math.min(fieldTop, Math.max(0, content - viewport));
        if (errorTop >= 0) y = Math.min(y, Math.max(errorTop, fieldBottom - viewport));
        return y;
    }

    private void trackDialog(Dialog dialog, EditText secretInput) {
        mDialog = dialog;
        mSecretInput = secretInput;
        dialog.setOnDismissListener(ignored -> {
            if (secretInput != null) secretInput.getText().clear();
            if (mDialog == dialog) {
                mDialog = null;
                mSecretInput = null;
            }
        });
    }

    static String editorError(String field, String value) {
        return switch (field) {
            case OnlineApi.URL -> urlError(value);
            case OnlineApi.MODEL -> modelError(value);
            case OnlineApi.KEY -> keyError(value);
            default -> throw new IllegalArgumentException("Unknown API field");
        };
    }

    private static String keyError(String value) {
        if (value.isEmpty() || value.length() > 4096) return "请输入不超过 4096 个字符的密钥。";
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) < 0x21 || value.charAt(i) > 0x7e) return "密钥须使用可见 ASCII 字符，不含空格。";
        }
        return null;
    }

    private static String modelError(String value) {
        if (value.isEmpty() || value.length() > 256) return "请输入不超过 256 个字符的模型名称。";
        return value.chars().anyMatch(Character::isISOControl) ? "模型名称不能包含换行或控制字符。" : null;
    }

    private static String urlError(String value) {
        try {
            if (value.length() > 2048 || OnlineClient.validateUrl(value).length() > 2048)
                return "地址不可超过 2048 个字符。";
            return null;
        } catch (IllegalArgumentException invalid) {
            return "请输入有效的 HTTPS 地址，不含账号、密码、查询参数或片段。";
        }
    }

    private void save(Bundle delta) {
        save(delta, null);
    }

    private void save(Bundle delta, Consumer<String> editorResult) {
        if (!canChange()) {
            delta.remove(OnlineApi.KEY);
            return;
        }
        delta.putLong(OnlineApi.REVISION, mSettings.revision());
        request(OnlineApi.SET, delta, editorResult);
    }

    private void startTest() {
        if (!canChange() || mDialog != null || !mSettings.configured()) return;
        mTestRow.row.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        Bundle input = new Bundle();
        input.putLong(OnlineApi.REVISION, mSettings.revision());
        request(OnlineApi.TEST, input);
    }

    private void request(String method, Bundle input) {
        request(method, input, null);
    }

    private void request(String method, Bundle input, Consumer<String> editorResult) {
        if (!mResumed || mBusy || isFinishing() || isDestroyed()) return;
        boolean reading = OnlineApi.GET.equals(method);
        boolean testing = OnlineApi.TEST.equals(method);
        mBusy = true;
        mTesting = testing;
        // Leave an optimistic switch animation running until the provider answers.
        if (testing) render(false); else renderActions();
        IO.execute(() -> {
            Bundle reply;
            try {
                reply = call(method, input);
            } finally {
                if (input != null) input.remove(OnlineApi.KEY);
            }
            Settings committed = testing ? null : Settings.read(reply);
            boolean success = testing ? ok(reply) : committed != null;
            String message = success && !testing ? null : reason(reply, testing
                    ? (success ? "连接测试成功" : "连接测试失败")
                    : reading ? "无法读取在线 API 设置" : "无法保存在线 API 设置");
            // Re-read after an explicit test (process-local status) or a rejected/unknown save.
            Settings latest = !reading && committed == null ? Settings.read(call(OnlineApi.GET, null)) : committed;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                mBusy = false;
                mTesting = false;
                mReadFailed = latest == null;
                mSettings = latest;
                render(!reading && !testing);
                if (editorResult != null) editorResult.accept(message);
                boolean reported = testing && reply != null && reply.containsKey(OnlineApi.TEST_REQUEST);
                if (reported) showTestReport(reply);
                if (!reported && message != null && mResumed
                        && (editorResult == null || mDialog == null || mReadFailed))
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void showTestReport(Bundle reply) {
        if (!mResumed || isFinishing() || isDestroyed() || mDialog != null || mSettings == null) return;
        String request = reply.getString(OnlineApi.TEST_REQUEST, "");
        String reasoning = reply.getString(OnlineApi.TEST_REASONING, "");
        String answer = reply.getString(OnlineApi.TEST_ANSWER, "");
        StringBuilder body = new StringBuilder()
                .append("地址：").append(mSettings.url()).append('\n')
                .append("模型：").append(mSettings.model()).append('\n')
                .append("思考强度：").append(effortLabel(mSettings.effort())).append('\n')
                .append("耗时：").append(reply.getLong(OnlineApi.TEST_ELAPSED)).append(" 毫秒\n")
                .append("结果：").append(reply.getString(OnlineApi.TEST_STATUS, "")).append("\n\n")
                .append("【发送的内容】\n").append(request.isEmpty() ? "（无）" : request).append("\n\n")
                .append("【模型的思考】\n").append(reasoning.isEmpty() ? "（未返回）" : reasoning).append("\n\n")
                .append("【最终回答】\n").append(answer.isEmpty() ? "（空）" : answer);
        Dialog report = HyperSettingsUi.showConfirmDialog(this, mPalette, "测试详情",
                body.toString(), "关闭", false, () -> {});
        trackDialog(report, null);
    }

    private Bundle call(String method, Bundle input) {
        try {
            return getContentResolver().call(HyperSettingsUi.PROVIDER, method, null, input);
        } catch (RuntimeException ignored) {
            // Provider errors, including binder exceptions, are never logged from this page.
            return null;
        }
    }

    private static String reason(Bundle result, String fallback) {
        String reason = result != null ? result.getString("reason") : null;
        return reason == null || reason.isEmpty() ? fallback : reason;
    }

    private static boolean ok(Bundle result) {
        return result != null && "0".equals(result.getString("status"));
    }

    private int dp(float value) {
        return HyperSettingsUi.dp(this, value);
    }

    private record Settings(boolean enabled, boolean sensitiveLocal, String url, String model, boolean keySet,
                            String last, long revision, String backend, boolean localAvailable,
                            OnlineStore.Effort effort) {
        boolean configured() {
            return !url.isEmpty() && !model.isEmpty() && keySet;
        }

        static Settings read(Bundle payload) {
            if (!ok(payload) || !payload.containsKey(OnlineApi.REVISION)) return null;
            return new Settings(payload.getBoolean(OnlineApi.ENABLED), payload.getBoolean(OnlineApi.SENSITIVE_LOCAL, true),
                    payload.getString(OnlineApi.URL, ""), payload.getString(OnlineApi.MODEL, ""),
                    payload.getBoolean(OnlineApi.KEY_SET), payload.getString(OnlineApi.LAST, ""),
                    payload.getLong(OnlineApi.REVISION), payload.getString(Config.KEY_INFERENCE_BACKEND),
                    payload.getBoolean(OnlineApi.LOCAL_AVAILABLE), effort(payload.getString(OnlineApi.EFFORT)));
        }

        private static OnlineStore.Effort effort(String wire) {
            try { return OnlineStore.Effort.parse(wire); }
            catch (IllegalArgumentException invalid) { return OnlineStore.Effort.OFF; }
        }
    }
}
