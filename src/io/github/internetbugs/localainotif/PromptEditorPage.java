package io.github.internetbugs.localainotif;

import android.app.Activity;
import android.app.Dialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

import io.github.internetbugs.localainotif.LivePrompts.Profile;

/** Internal AboutActivity pages. Only a profile and item ID travel in the Intent, never prompt text. */
final class PromptEditorPage {
    static final String EXTRA_PAGE = "io.github.internetbugs.localainotif.extra.PROMPT_PAGE";
    private static final String EXTRA_PROFILE = "io.github.internetbugs.localainotif.extra.PROMPT_PROFILE";
    private static final String LIST = "prompt_live_list", SAVE = "prompt_live_save",
            RESET = "prompt_live_reset", RESET_ALL = "prompt_live_reset_all";
    private static final String TAB_HELP = "切换标签只影响编辑，不会切换推理方式。";
    private static final String ONLINE_PRIVACY = "发起在线请求时，提示词会发给所选服务。请勿填写密钥等敏感信息。";
    private static final String EFFECT = "更改只对使用这套提示词的新请求生效，旧卡片不会自动重算。";
    private static final String STATE = "prompt_editor_state";
    private static final String OTHER_STATE = "other";
    private static final int ITEM_COUNT = 6;
    // Never put the whole catalog (or an unbounded paste) in an Activity state transaction.
    private static final int MAX_STATE_CHARS = 32 * 1024;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final Executor IO = Executors.newSingleThreadExecutor(r -> new Thread(r, "LocalAiNotif-prompt-io"));
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    static void open(Activity host, String id) {
        open(host, id, Profile.LOCAL);
    }

    private static void open(Activity host, String id, Profile profile) {
        host.startActivity(new Intent(host, AboutActivity.class)
                .putExtra(EXTRA_PAGE, id).putExtra(EXTRA_PROFILE, profile.wire));
    }

    private record Item(String id, String group, String title, String hint, String builtin,
                        String value, boolean custom) {}
    private record Reply(long revision, Map<String, Item> items, String error) {
        static Reply failed(String error) { return new Reply(-1, null, error); }
        boolean ok() { return error == null; }
    }

    private static Reply call(ContentResolver resolver, Profile profile, String method, String id, Bundle input) {
        try {
            input.putString(PromptEditorRpc.PROFILE, profile.wire);
            Bundle b = resolver.call(HyperSettingsUi.PROVIDER, method, id, input);
            if (b == null) return Reply.failed("提示词服务没有返回结果");
            if (!profile.wire.equals(b.getString(PromptEditorRpc.PROFILE))) {
                return Reply.failed("无法确认提示词配置，请重新核对");
            }
            if (!b.getBoolean("ok")) {
                String error = b.getString("error");
                return Reply.failed(TextUtils.isEmpty(error) ? "提示词服务未能完成操作" : error);
            }
            long revision = b.getLong("revision", -1L);
            if (revision < 0) return Reply.failed("未能确认提示词版本");
            if (!LIST.equals(method)) return new Reply(revision, null, null);
            ArrayList<Bundle> rows = b.getParcelableArrayList("items", Bundle.class);
            if (rows == null || rows.size() != ITEM_COUNT) return Reply.failed("提示词目录不完整");
            Map<String, Item> items = new LinkedHashMap<>();
            for (Bundle row : rows) {
                String key = row.getString("id"), builtin = row.getString("builtin"), value = row.getString("value");
                if (TextUtils.isEmpty(key) || builtin == null || value == null || items.containsKey(key)) {
                    return Reply.failed("提示词目录不完整");
                }
                items.put(key, new Item(key, row.getString("group", "其他"), row.getString("title", key),
                        row.getString("hint", ""), builtin, value, row.getBoolean("custom")));
            }
            return new Reply(revision, items, null);
        } catch (RuntimeException unavailable) {
            // Binder may have died after committing. Never log the request or replay a write.
            return Reply.failed("无法确认服务结果，请核对当前生效文本");
        }
    }

    /** Main-thread state retained over configuration changes; never retains an Activity while stopped. */
    private static final class Session {
        final ContentResolver resolver;
        final String id; // empty = list
        final Profile profile;
        Map<String, Item> items = new LinkedHashMap<>();
        long revision = -1, draftRevision = -1;
        String draft; // null = following provider value; empty string is a real draft
        String pending, notice = "", lastWrite = "", recovery = "";
        boolean verified, error, writeFailed, showBuiltin;
        int selectionStart, selectionEnd, scrollY;
        Runnable observer;

        Session(ContentResolver resolver, String id, Profile profile, Bundle state) {
            this.resolver = resolver;
            this.id = id;
            this.profile = profile;
            if (state == null || !profile.wire.equals(state.getString(PromptEditorRpc.PROFILE))
                    || !id.equals(state.getString("id"))) return;
            draft = state.getString("draft");
            draftRevision = state.getLong("base", -1L);
            selectionStart = state.getInt("start");
            selectionEnd = state.getInt("end");
            scrollY = state.getInt("scroll");
            showBuiltin = state.getBoolean("builtin");
            if (state.getBoolean("oversize")) recovery = "上次草稿过长，系统回收进程后未能恢复。";
            if (state.getBoolean("writing")) recovery += "上次操作的结果需重新核对，不会自动重试。";
        }

        Bundle state() {
            Bundle b = new Bundle();
            b.putString(PromptEditorRpc.PROFILE, profile.wire);
            b.putString("id", id);
            if (draft != null && draft.length() > MAX_STATE_CHARS) b.putBoolean("oversize", true);
            else b.putString("draft", draft);
            b.putLong("base", draftRevision);
            b.putInt("start", selectionStart);
            b.putInt("end", selectionEnd);
            b.putInt("scroll", scrollY);
            b.putBoolean("builtin", showBuiltin);
            b.putBoolean("writing", writing());
            return b;
        }

        Item item() { return items.get(id); }
        boolean list() { return id.isEmpty(); }
        boolean writing() { return pending != null && !LIST.equals(pending); }
        boolean conflict() { return draft != null && revision >= 0 && draftRevision != revision; }
        boolean writable() { return verified && pending == null && (list() || item() != null); }
        void publish() { if (observer != null) observer.run(); }

        void edit(CharSequence text) {
            Item item = item();
            if (item != null && TextUtils.equals(text, item.value())) {
                draft = null;
            } else {
                if (draft == null) draftRevision = revision;
                draft = text.toString();
            }
        }

        void request(String method) {
            boolean read = LIST.equals(method);
            if (pending != null || (!read && !writable())) return;
            if (SAVE.equals(method) && (draft == null || draft.length() > LivePrompts.MAX_CHARS)) return;
            Bundle input = new Bundle();
            if (!read) input.putLong("revision", revision);
            if (SAVE.equals(method)) input.putString("text", draft);
            String arg = read || RESET_ALL.equals(method) ? null : id;
            String submitted = read ? null : draft;
            pending = method;
            publish();
            IO.execute(() -> {
                Reply write = read ? null : call(resolver, profile, method, arg, input);
                // Always read a fresh snapshot, even after CAS failure, unknown delivery or rotation.
                Reply snapshot = call(resolver, profile, LIST, null, read ? input : new Bundle());
                MAIN.post(() -> complete(method, submitted, write, snapshot));
            });
        }

        private void complete(String method, String submitted, Reply write, Reply snapshot) {
            pending = null;
            verified = snapshot.ok();
            if (verified) {
                items = snapshot.items();
                revision = snapshot.revision();
            }
            // The write may finish in the background. A foreground LIST must not erase its feedback.
            if (write != null) {
                writeFailed = !write.ok();
                lastWrite = writeFailed ? write.error() : SAVE.equals(method) ? "上次修改已保存。" : "已还原默认值。";
            }
            error = writeFailed;
            notice = lastWrite;
            if (!verified || (!list() && item() == null)) {
                error = true;
                verified = false;
                notice = join(notice, snapshot.ok() ? "当前目录中没有这一项。" : "读取失败：" + snapshot.error());
            } else if (!list()) {
                // Clear only a matching draft or an explicitly acknowledged write. A concurrent
                // writer between SAVE and LIST must not silently replace different submitted text.
                if (item().value().equals(draft) || (write != null && write.ok() && TextUtils.equals(submitted, draft)
                        && (RESET.equals(method) || write.revision() == revision))) draft = null;
                if (draft == null) draftRevision = revision;
            }
            publish();
        }
    }

    private record Retained(Session active, Session inactive) {}

    private final Activity activity;
    private final HyperSettingsUi.Palette palette;
    private final HyperSettingsUi.PageShell shell;
    private Session session, inactive; // only the list has two sessions; the editor never switches profile
    private final Runnable observer = this::render;
    private final OnBackInvokedCallback back;
    private TextView localTab, onlineTab, listHelp, status, retry, scope, counter, save, reset, storedText, builtinText;
    private EditText editor;
    private LinearLayout groups, storedCard;
    private HyperSettingsUi.NavRowParts resetAll, builtinRow;
    private Map<String, Item> displayedItems;
    private Dialog dialog;
    private boolean started, allowFinish, binding, editorBound, restoreScroll = true;

    PromptEditorPage(Activity activity, HyperSettingsUi.Palette palette, Bundle saved) {
        this.activity = activity;
        this.palette = palette;
        String extra = activity.getIntent().getStringExtra(EXTRA_PAGE);
        String id = extra == null ? "" : extra;
        Bundle state = saved == null ? null : saved.getBundle(STATE);
        Profile profile = id.isEmpty() && state != null
                ? Profile.parse(state.getString(PromptEditorRpc.PROFILE))
                : Profile.parse(activity.getIntent().getStringExtra(EXTRA_PROFILE));
        Object retained = activity.getLastNonConfigurationInstance();
        if (retained instanceof Retained r && r.active().id.equals(id)
                && (id.isEmpty() || r.active().profile == profile)) {
            session = r.active();
            inactive = r.inactive();
        } else {
            ContentResolver resolver = activity.getApplicationContext().getContentResolver();
            session = new Session(resolver, id, profile, state);
            if (session.list()) inactive = new Session(resolver, id,
                    profile == Profile.LOCAL ? Profile.ONLINE : Profile.LOCAL,
                    state == null ? null : state.getBundle(OTHER_STATE));
        }
        back = this::systemBack;
        shell = HyperSettingsUi.buildPageShell(activity, palette, session.list() ? "提示词设置" : "编辑提示词", true);
        if (!session.list()) shell.collapsedTitle.setText(tabLabel(session.profile) + " · 编辑提示词");
        shell.content.setFocusableInTouchMode(true);
        shell.root.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        if (!session.list()) {
            activity.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
            // The shell handles system bars/cutouts on its root. Include the keyboard on the scroll area.
            shell.scrollView.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(i.left, i.top, i.right, i.bottom);
                return insets;
            });
        }
        status = note(0, 8);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        retry = button("重新读取", HyperSettingsUi.CapsuleStyle.SOFT_BLUE, () -> request(LIST));
        if (session.list()) buildList(); else buildEditor();
        activity.setContentView(shell.root);
    }

    void start() {
        started = true;
        session.observer = observer;
        if (!session.list()) activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
    }

    void resume() {
        // A list can return from its editor without onStop (e.g. multi-window).
        if (session.pending == null) request(LIST); else render();
    }

    void stop() {
        if (!started) return;
        rememberPosition();
        started = false;
        if (session.observer == observer) session.observer = null;
        if (!session.list()) activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
        if (dialog != null) dialog.dismiss();
    }

    void destroy() { stop(); }
    Object retainState() { rememberPosition(); return new Retained(session, inactive); }

    void saveState(Bundle b) {
        rememberPosition();
        Bundle state = session.state();
        if (inactive != null) state.putBundle(OTHER_STATE, inactive.state());
        b.putBundle(STATE, state);
    }

    private void rememberPosition() {
        if (!restoreScroll) session.scrollY = shell.scrollView.getScrollY();
        if (editorBound && editor != null && editor.getSelectionStart() >= 0) {
            session.selectionStart = editor.getSelectionStart();
            session.selectionEnd = editor.getSelectionEnd();
        }
    }

    boolean systemBack() {
        if (!started || session.list()) return false;
        WindowInsets insets = shell.root.getRootWindowInsets();
        if (insets != null && insets.isVisible(WindowInsets.Type.ime()) && shell.root.getWindowInsetsController() != null) {
            shell.root.getWindowInsetsController().hide(WindowInsets.Type.ime());
        } else activity.finish();
        return true;
    }

    boolean confirmLeave() {
        if (!started || allowFinish || session.list() || (session.draft == null && !session.writing())) return false;
        boolean writing = session.writing();
        confirm(writing ? "离开编辑页？" : "放弃未保存的修改？",
                writing ? "操作已提交。离开不会撤销操作；若操作失败，将无法返回这份草稿。"
                        : "离开后，这份草稿不会保存。取消可继续编辑。",
                writing ? "仍然离开" : "放弃并返回", true, () -> { allowFinish = true; activity.finish(); });
        return true;
    }

    private void addFeedback() {
        shell.content.addView(status);
        shell.content.addView(retry, margins(28, 0, 8));
    }

    private void request(String method) {
        if (!started || activity.isFinishing() || activity.isDestroyed()) return;
        if (session.list()) {
            rememberPosition();
            restoreScroll = true;
        }
        session.request(method);
    }

    private void selectProfile(Profile profile) {
        if (!started || inactive == null || inactive.profile != profile) return;
        rememberPosition();
        if (dialog != null) dialog.dismiss();
        session.observer = null;
        Session previous = session;
        session = inactive;
        inactive = previous;
        session.observer = observer;
        restoreScroll = true;
        shell.scrollView.scrollTo(0, 0);
        resume(); // swap in this Activity; each in-flight request still owns its original Session
    }

    private void buildList() {
        LinearLayout segments = new LinearLayout(activity);
        segments.setOrientation(LinearLayout.HORIZONTAL);
        segments.setBaselineAligned(false);
        segments.setBackground(HyperSettingsUi.createPillDrawable(activity,
                palette.secondaryBtnBg, palette.secondaryBtnBg, 23f, false));
        segments.setPadding(dp(4), dp(4), dp(4), dp(4));
        localTab = profileTab(Profile.LOCAL);
        onlineTab = profileTab(Profile.ONLINE);
        LinearLayout.LayoutParams first = new LinearLayout.LayoutParams(0, MATCH, 1f);
        first.setMarginEnd(dp(4));
        segments.addView(localTab, first);
        segments.addView(onlineTab, new LinearLayout.LayoutParams(0, MATCH, 1f));
        shell.content.addView(segments, margins(12, 0, 12));
        listHelp = note(0, 12);
        shell.content.addView(listHelp);
        addFeedback();
        LinearLayout card = HyperSettingsUi.createGroupCard(activity, palette, 0);
        resetAll = HyperSettingsUi.createNavRow(activity, palette, "还原本页默认值", null, null, false, true, true);
        resetAll.row.setOnClickListener(v -> {
            String tab = "「" + tabLabel(session.profile) + "」";
            confirmWrite(RESET_ALL, "还原" + tab + "的全部提示词？",
                    "仅将" + tab + "（版本 " + session.revision + "）的已修改项替换为默认值。"
                            + "另一标签不受影响。此操作无法撤销。", "还原本标签");
        });
        card.addView(resetAll.row);
        shell.content.addView(card);
        groups = new LinearLayout(activity);
        groups.setOrientation(LinearLayout.VERTICAL);
        shell.content.addView(groups);
    }

    private TextView profileTab(Profile profile) {
        TextView tab = HyperSettingsUi.createSheetButton(activity, palette, tabLabel(profile),
                HyperSettingsUi.CapsuleStyle.SECONDARY_GRAY);
        tab.setMinimumHeight(dp(48));
        tab.setPadding(dp(8), dp(8), dp(8), dp(8)); // SP text may wrap and grow the whole segment row
        tab.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        tab.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName("android.widget.Button");
                info.setSelected(host.isSelected());
            }
        });
        tab.setOnClickListener(v -> {
            if (session.profile == profile) return;
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            selectProfile(profile);
        });
        return tab;
    }

    private void renderTab(TextView tab, boolean selected) {
        tab.setSelected(selected);
        HyperSettingsUi.applyCapsuleStyle(activity, palette, tab, selected
                ? HyperSettingsUi.CapsuleStyle.PRIMARY_BLUE : HyperSettingsUi.CapsuleStyle.SECONDARY_GRAY, 20f);
        tab.setTypeface(HyperSettingsUi.typeface(selected ? 600 : 500));
    }

    private void renderList() {
        Session shown = session;
        boolean local = shown.profile == Profile.LOCAL;
        renderTab(localTab, local);
        renderTab(onlineTab, !local);
        listHelp.setText(join(TAB_HELP, local
                ? "MNN、系统 MiMo 和在线失败后的本地重试都使用这套提示词。旧版自定义只保留在这里。"
                : ONLINE_PRIVACY));

        // No row, modified count or revision from a previously rendered tab is usable while loading.
        Map<String, Item> visible = shown.writable() ? shown.items : null;
        int changed = 0;
        if (visible != null) for (Item item : visible.values()) if (item.custom()) changed++;
        resetAll.title.setText("还原" + tabLabel(shown.profile) + "默认值");
        resetAll.value.setText(changed + " 项已修改");
        resetAll.value.setVisibility(visible != null ? View.VISIBLE : View.GONE);
        enabled(resetAll.row, visible != null && changed != 0);
        if (displayedItems == visible) return;
        displayedItems = visible;
        groups.removeAllViews();
        if (visible == null) return;
        Map<String, ArrayList<Item>> sections = new LinkedHashMap<>();
        for (Item item : visible.values()) {
            sections.computeIfAbsent(item.group(), k -> new ArrayList<>()).add(item);
        }
        for (Map.Entry<String, ArrayList<Item>> section : sections.entrySet()) {
            groups.addView(HyperSettingsUi.createSmallTitle(activity, palette, section.getKey(), 16));
            LinearLayout card = HyperSettingsUi.createGroupCard(activity, palette, 0);
            ArrayList<Item> items = section.getValue();
            for (int n = 0; n < items.size(); n++) {
                Item item = items.get(n);
                if (n != 0) card.addView(HyperSettingsUi.createInsetDivider(activity, palette));
                HyperSettingsUi.NavRowParts row = HyperSettingsUi.createNavRow(activity, palette,
                        item.title(), item.hint(), item.custom() ? "已修改" : "默认", false, n == 0, n == items.size() - 1);
                row.summary.setMaxLines(2);
                row.summary.setEllipsize(TextUtils.TruncateAt.END);
                if (item.custom()) row.value.setTextColor(palette.accent);
                row.row.setOnClickListener(v -> {
                    if (started && session == shown && shown.writable() && shown.items == visible) {
                        open(activity, item.id(), shown.profile);
                    }
                });
                card.addView(row.row);
            }
            groups.addView(card);
        }
        groups.addView(HyperSettingsUi.createFooter(activity, palette,
                tabLabel(shown.profile) + " · 共 " + visible.size() + " 项 · 版本 " + shown.revision));
    }

    private void buildEditor() {
        scope = note(0, 12);
        scope.setText("正在编辑：" + profileLabel(session.profile));
        shell.content.addView(scope);
        if (session.profile == Profile.ONLINE) {
            TextView privacy = note(0, 12);
            privacy.setText(ONLINE_PRIVACY);
            shell.content.addView(privacy);
        }
        shell.content.addView(HyperSettingsUi.createSmallTitle(activity, palette, "编辑文本", 0));
        LinearLayout card = HyperSettingsUi.createGroupCard(activity, palette, 0);
        editor = new EditText(activity);
        editor.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        editor.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        editor.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        editor.setSaveEnabled(false); // our bounded state only, never a duplicate view-state parcel
        editor.setTypeface(HyperSettingsUi.typeface(400));
        editor.setTextSize(15);
        editor.setTextColor(palette.textPrimary);
        editor.setHintTextColor(palette.textTertiary);
        editor.setHint("输入提示词，可换行");
        editor.setGravity(Gravity.TOP | Gravity.START);
        editor.setHorizontallyScrolling(false);
        editor.setMinLines(5);
        editor.setMaxLines(12);
        editor.setVerticalScrollBarEnabled(true);
        editor.setPadding(dp(16), dp(14), dp(16), dp(14));
        editor.setOnTouchListener(new View.OnTouchListener() {
            float y;
            @Override public boolean onTouch(View v, MotionEvent event) {
                int action = event.getActionMasked();
                boolean inside = action == MotionEvent.ACTION_DOWN && (v.canScrollVertically(1) || v.canScrollVertically(-1));
                if (action == MotionEvent.ACTION_MOVE) inside = v.canScrollVertically(event.getY() < y ? 1 : -1);
                v.getParent().requestDisallowInterceptTouchEvent(inside);
                y = event.getY();
                return false; // EditText still receives taps, selection and scrolling.
            }
        });
        editor.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void afterTextChanged(Editable s) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (!binding) { session.edit(s); editorActions(); }
            }
        });
        card.addView(editor, new LinearLayout.LayoutParams(MATCH, WRAP));
        shell.content.addView(card);
        counter = note(7, 10);
        shell.content.addView(counter);

        LinearLayout buttons = new LinearLayout(activity);
        reset = button("还原此项", HyperSettingsUi.CapsuleStyle.SECONDARY_GRAY, () -> confirmWrite(RESET,
                "还原这项提示词？", profileLabel(session.profile) + "的这一项将使用默认值。"
                        + "还原成功后，本页草稿也会被替换。", "还原此项"));
        save = button("保存修改", HyperSettingsUi.CapsuleStyle.PRIMARY_BLUE, () -> {
            if (session.conflict()) confirmWrite(SAVE, "用草稿覆盖当前版本？",
                    profileLabel(session.profile) + "的版本已更新。请先核对下方的当前生效原文，确认后将使用你的草稿。", "确认保存");
            else request(SAVE);
        });
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, WRAP, 1);
        left.setMarginEnd(dp(10));
        buttons.addView(reset, left);
        buttons.addView(save, new LinearLayout.LayoutParams(0, WRAP, 1));
        shell.content.addView(buttons, margins(12, 0, 12));
        addFeedback(); // keep the human-readable save result next to the action, even with the IME open

        storedCard = HyperSettingsUi.createGroupCard(activity, palette, 12);
        storedText = referenceText();
        storedCard.addView(storedText);
        shell.content.addView(storedCard);
        LinearLayout ref = HyperSettingsUi.createGroupCard(activity, palette, 0);
        builtinRow = HyperSettingsUi.createNavRow(activity, palette, "内置原文", null, "展开", false, true, true);
        builtinRow.row.setOnClickListener(v -> { session.showBuiltin = !session.showBuiltin; renderReference(); });
        builtinText = referenceText();
        ref.addView(builtinRow.row);
        ref.addView(builtinText);
        shell.content.addView(ref);
        shell.content.addView(HyperSettingsUi.createFooter(activity, palette, EFFECT));
    }

    private void render() {
        if (!started || activity.isFinishing() || activity.isDestroyed()) return;
        String message = session.pending == null ? session.notice
                : (LIST.equals(session.pending) ? "正在读取提示词…" : "正在提交并核对结果…");
        message = join(session.recovery, message);
        status.setText(message);
        status.setTextColor(session.pending == null && session.error ? palette.danger : palette.textSecondary);
        status.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
        retry.setVisibility(!session.verified && session.pending == null ? View.VISIBLE : View.GONE);
        if (session.list()) renderList(); else renderEditor();
        restoreScrollAfterLayout();
    }

    private void restoreScrollAfterLayout() {
        Session shown = session;
        if (!restoreScroll || shown.pending != null || (shown.list() && !shown.verified)) return;
        if (shown.scrollY <= 0) {
            restoreScroll = false;
            return;
        }
        shell.scrollView.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                shell.scrollView.getViewTreeObserver().removeOnPreDrawListener(this);
                // Restore only the selected tab, after its rows have been measured.
                if (started && session == shown && restoreScroll && shown.pending == null
                        && (!shown.list() || shown.verified)) {
                    shell.scrollView.scrollTo(0, shown.scrollY);
                    restoreScroll = false;
                }
                return true;
            }
        });
    }

    private void renderEditor() {
        Item item = session.item();
        if (item != null) {
            shell.largeTitle.setText(item.title());
            shell.collapsedTitle.setText(tabLabel(session.profile) + " · " + item.title());
            // Required {{slots}} are listed in the provider's hint; none are invented by the UI.
            String hint = item.builtin().contains("{{") ? item.hint() : join(item.hint(), "此项无占位符。");
            String version = (session.writable() ? "版本 " : "上次读取版本 ") + session.revision;
            scope.setText(join("正在编辑：" + profileLabel(session.profile), join(item.group() + " · "
                    + (item.custom() ? "已修改" : "默认") + " · " + version, hint)));
        }
        if (item != null || session.draft != null) {
            String value = session.draft != null ? session.draft : item.value();
            if (!editorBound || !TextUtils.equals(editor.getText(), value)) {
                int start = editorBound ? editor.getSelectionStart() : session.selectionStart;
                int end = editorBound ? editor.getSelectionEnd() : session.selectionEnd;
                binding = true;
                editor.setText(value);
                editor.setSelection(clamp(start, value.length()), clamp(end, value.length()));
                binding = false;
            }
            editorBound = true;
        }
        editor.setEnabled(!session.writing() && editorBound);
        builtinRow.row.setEnabled(item != null);
        renderReference();
        editorActions();
    }

    private void renderReference() {
        Item item = session.item();
        boolean shown = item != null && session.showBuiltin;
        builtinRow.value.setText(shown ? "收起" : "展开");
        if (shown) builtinText.setText(item.builtin());
        builtinText.setVisibility(shown ? View.VISIBLE : View.GONE);
    }

    private void editorActions() {
        int len = editor.length();
        boolean over = len > LivePrompts.MAX_CHARS;
        boolean conflict = session.conflict();
        String count = len + " / " + LivePrompts.MAX_CHARS;
        if (over) count += " · 超出上限，请缩短后保存";
        else if (session.draft != null) count += len == 0 ? " · 内容不能为空" : " · 未保存";
        if (len > MAX_STATE_CHARS) count += "\n系统回收进程后将无法恢复这么长的草稿。";
        if (conflict) count += "\n版本已变化，草稿已保留。请与下方当前生效原文核对。";
        counter.setText(count);
        counter.setTextColor(over || conflict ? palette.statusWarn : palette.textSecondary);
        save.setText(conflict ? "保存到当前版本" : "保存修改");
        enabled(save, session.writable() && session.draft != null && len != 0 && !over);
        Item item = session.item();
        enabled(reset, session.writable() && item != null && (item.custom() || session.draft != null));
        if (conflict && item != null && storedCard.getVisibility() != View.VISIBLE) {
            storedCard.setVisibility(View.VISIBLE);
        } else if (!conflict || item == null) storedCard.setVisibility(View.GONE);
        if (conflict && item != null && !TextUtils.equals((CharSequence) storedText.getTag(), item.value())) {
            storedText.setTag(item.value());
            storedText.setText("当前生效原文\n\n" + item.value());
        }
    }

    private void confirmWrite(String method, String title, String message, String label) {
        if (!session.writable()) return;
        Session target = session;
        long seen = target.revision;
        confirm(title, message, label, !SAVE.equals(method), () -> {
            if (session == target && target.writable() && seen == target.revision) request(method);
        });
    }

    private void confirm(String title, String message, String label, boolean destructive, Runnable action) {
        if (!started || activity.isFinishing() || activity.isDestroyed() || (dialog != null && dialog.isShowing())) return;
        dialog = HyperSettingsUi.showConfirmDialog(activity, palette, title, message, label, destructive, action);
        dialog.setOnDismissListener(d -> { if (dialog == d) dialog = null; });
    }

    private TextView referenceText() {
        TextView v = new TextView(activity);
        v.setTypeface(HyperSettingsUi.typeface(400));
        v.setTextSize(14);
        v.setTextColor(palette.textSecondary);
        v.setLineSpacing(dp(3), 1f);
        v.setPadding(dp(16), dp(14), dp(16), dp(14));
        v.setTextIsSelectable(true);
        return v;
    }

    private TextView note(int top, int bottom) {
        TextView v = HyperSettingsUi.createFooter(activity, palette, "");
        v.setLayoutParams(margins(28, top, bottom));
        return v;
    }

    private TextView button(String text, HyperSettingsUi.CapsuleStyle style, Runnable click) {
        TextView v = HyperSettingsUi.createSheetButton(activity, palette, text, style);
        v.setMinimumHeight(dp(46));
        v.setOnClickListener(view -> click.run());
        return v;
    }

    private LinearLayout.LayoutParams margins(int horizontal, int top, int bottom) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.setMargins(dp(horizontal), dp(top), dp(horizontal), dp(bottom));
        return lp;
    }

    private int dp(float n) { return HyperSettingsUi.dp(activity, n); }
    private static String tabLabel(Profile profile) { return profile == Profile.LOCAL ? "本地" : "在线 API"; }
    private static String profileLabel(Profile profile) {
        return profile == Profile.LOCAL ? "本地 MNN / 系统 MiMo" : "在线 API";
    }
    private static int clamp(int i, int len) { return Math.max(0, Math.min(i, len)); }
    private static void enabled(View v, boolean yes) { v.setEnabled(yes); v.setAlpha(yes ? 1f : 0.5f); }
    private static String join(String a, String b) { return a.isEmpty() ? b : b.isEmpty() ? a : a + "\n" + b; }
}
