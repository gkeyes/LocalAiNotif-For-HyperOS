package io.github.internetbugs.localainotif;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

final class NotificationSummaries {
    private static final String TAG = "LocalAiNotif";
    // 分类开关:key 与默认值统一放 Config,与 provider get_config 透出的一致。
    private static final boolean DEFAULT_CLASSIFY_ENABLED = Config.DEFAULT_CLASSIFY_ENABLED;
    private static final Comparator<Entry> REQUEST_ORDER =
            Comparator.comparingLong((Entry entry) -> entry.when)
                    .thenComparing(entry -> entry.sbn.getKey());
    private final ExecutorService executor = Executors.newFixedThreadPool(3);
    private final Context context;
    private final Handler handler;
    private final Object service;
    private final Object lock;
    private final Object listeners;
    private final Field records;
    private final Map<?, ?> recordsByKey;
    private final Method getSbn;
    private final Method notifyPosted;

    private final AsyncConfig config;
    private final PowerManager power;
    private final Map<String, NotificationPresentation.Placement> presented = new HashMap<>();
    private static final long TRANSIENT_RETRY_DELAY_MS = 15_000L;

    // Only the trusted get_config snapshot advances the generation. The first snapshot at
    // revision zero is valid. The local epoch also separates generations after a provider reset.
    record PromptVersion(long revision, long epoch, long onlineRevision) {
        PromptVersion(long revision, long epoch) { this(revision, epoch, 0); }
        PromptVersion observe(long next) {
            return observe(next, onlineRevision);
        }
        PromptVersion observe(long next, long online) {
            return next < 0 || online < 0 || (next == revision && online == onlineRevision)
                    ? this : new PromptVersion(next, epoch + 1, online);
        }
        boolean accepts(PromptVersion started, boolean hasReply, long replyRevision) {
            return this == started && (!hasReply || replyRevision == revision);
        }
        Delivery delivery(Delivery seen, boolean sameEnvelope, long postTime) {
            return sameEnvelope && seen != null && seen.postTime == postTime ? seen : new Delivery(postTime, this);
        }
        String itemToken(String key, String rawFingerprint) { return epoch + ":" + key + ":" + rawFingerprint; }
        String groupToken(String memberFingerprint) { return memberFingerprint + "@" + epoch; }
    }
    private volatile PromptVersion promptVersion = new PromptVersion(0, 0);

    // Identity object reused only for this NMS delivery, not for equal text posted again.
    // This is private scheduler state, never part of a notification key, extras or DND identity.
    static final class Delivery {
        final long postTime;
        final PromptVersion prompts;
        private boolean offeredClassification, offeredRecap;
        private String offeredGroup;
        private Delivery(long postTime, PromptVersion prompts) {
            this.postTime = postTime;
            this.prompts = prompts;
        }

        // Consume the offer before IPC. An uncertain completion must never re-send the same
        // notification on the scheduler's transient retry, even if :inference was restarted.
        synchronized long offerItem(PromptVersion current, boolean classify) {
            if (current.onlineRevision == 0 || current.onlineRevision != prompts.onlineRevision
                    || (classify ? offeredClassification : offeredRecap)) return 0;
            if (classify) offeredClassification = true;
            else offeredRecap = true;
            return postTime;
        }

        synchronized boolean offerGroup(PromptVersion current, String fingerprint) {
            if (current.onlineRevision == 0 || fingerprint.equals(offeredGroup)) return false;
            offeredGroup = fingerprint;
            return true;
        }
    }

    private record PendingTransientRetry(long dueUptimeMillis, PromptVersion prompts, Runnable unlock) {}

    private final Map<String, Entry> entriesByKey = new HashMap<>();
    private final Map<String, String> attempted = new HashMap<>();
    private final Map<String, String> submittedItems = new HashMap<>();
    private final Map<String, Batch> inFlight = new HashMap<>();
    private final Map<String, CachedGroup> cachedGroups = new HashMap<>();
    private final Map<String, PriorityDecision> priorityDecisions = new HashMap<>();
    private final Set<String> classificationInFlight = new HashSet<>();
    private final Map<String, Delivery> promotionAttempts = new HashMap<>();
    private final Map<String, Delivery> recapAttempts = new HashMap<>();
    private final Map<String, String> retriedTransientBatches = new HashMap<>();
    private final Map<String, Delivery> retriedTransientRecaps = new HashMap<>();
    private final Map<String, Delivery> retriedTransientPromotions = new HashMap<>();
    private final ArrayDeque<PendingTransientRetry> pendingTransientRetries = new ArrayDeque<>();
    private final Runnable delayedTransientRetryRunner = this::drainTransientRetries;
    private String recapModelPath;
    private long recapGeneration;
    private boolean recapInFlight;
    private String recapInFlightKey;
    private Delivery recapInFlightDelivery;
    private boolean promotionEnabled;
    private boolean modelReady;
    private final SummaryScheduler scheduler;
    private final PriorityGroups priorityGroups;
    private final ReduceInterruptionsController reduceController;
    private final String frameworkSummary;
    private final AtomicBoolean refreshPending = new AtomicBoolean();
    private final AtomicLong listRevision = new AtomicLong();
    private volatile boolean priorityEnabled = Config.DEFAULT_PRIORITY_ENABLED;
    private volatile NativeSummaryScope summaryScope = new NativeSummaryScope(
            Set.of(), Config.DEFAULT_INCLUDE_NATIVE_SUMMARY_APPS);
    private boolean configReady;
    private boolean keepAliveBound;
    private final Runnable retryKeepAlive = () -> {
        if (configReady) updateModelKeepAlive(shouldKeepModelAlive(settings()));
    };
    private final ServiceConnection keepAliveConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            DiagnosticLog.i(TAG, "Model keep-alive service connected");
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            DiagnosticLog.w(TAG, "Model keep-alive service disconnected; waiting for reconnect");
        }

        @Override
        public void onBindingDied(ComponentName name) {
            handler.post(() -> {
                if (keepAliveBound) {
                    keepAliveBound = false;
                    try {
                        context.unbindService(this);
                    } catch (Throwable ignored) {
                    }
                }
                DiagnosticLog.w(TAG, "Model keep-alive binding died; scheduling rebind");
                handler.removeCallbacks(retryKeepAlive);
                if (configReady && shouldKeepModelAlive(settings())) {
                    handler.postDelayed(retryKeepAlive, 2000L);
                }
            });
        }

        @Override
        public void onNullBinding(ComponentName name) {
            handler.post(() -> {
                if (keepAliveBound) {
                    keepAliveBound = false;
                    try {
                        context.unbindService(this);
                    } catch (Throwable ignored) {
                    }
                }
            });
        }
    };

    NotificationSummaries(ModuleMain module, Context context, Object service,
            ClassLoader loader, Supplier<Bundle> config) throws Exception {
        this.context = context;
        this.service = service;
        this.frameworkSummary = formatFrameworkSummary(module);
        power = context.getSystemService(PowerManager.class);
        Class<?> nms = service.getClass();
        Class<?> record = loader.loadClass("com.android.server.notification.NotificationRecord");
        lock = ModuleMain.findField(nms, "mNotificationLock").get(service);
        records = ModuleMain.findField(nms, "mNotificationList");
        recordsByKey = (Map<?, ?>) ModuleMain.findField(nms, "mNotificationsByKey").get(service);
        listeners = ModuleMain.findField(nms, "mListeners").get(service);

        getSbn = ModuleMain.findMethod(record, "getSbn");
        notifyPosted = ModuleMain.findMethod(listeners.getClass(), "notifyPostedLocked", record, record);
        PriorityGroups grouping = null;
        try {
            grouping = new PriorityGroups(module, service, lock, record, getSbn, listeners, notifyPosted);
        } catch (Exception e) {
            DiagnosticLog.w(TAG, "Failed to set up native priority groups", e);
        }
        priorityGroups = grouping;
        HandlerThread worker = new HandlerThread("LocalAiNotif-notifications");
        worker.start();
        handler = new Handler(worker.getLooper());
        ReduceInterruptionsController reduce = null;
        try {
            reduce = new ReduceInterruptionsController(module, context, service, loader,
                    lock, records, recordsByKey, listeners, getSbn, notifyPosted,
                    handler, this::dispatchPendingClassifications, this::onReduceStateMirrored);
        } catch (Exception e) {
            DiagnosticLog.w(TAG, "Failed to initialize Reduce Interruptions controller", e);
        }
        reduceController = reduce;
        this.config = new AsyncConfig(handler, Executors.newSingleThreadExecutor(), config,
                this::onAsyncConfigUpdated);
        scheduler = new SummaryScheduler(context, handler, this.config, this::prepareDispatch);
        android.content.IntentFilter filter = new android.content.IntentFilter();
        filter.addAction(android.content.Intent.ACTION_SCREEN_ON);
        filter.addAction(android.content.Intent.ACTION_SCREEN_OFF);
        filter.addAction(android.content.Intent.ACTION_USER_UNLOCKED);
        filter.addAction(Config.ACTION_CONFIG_CHANGED);
        filter.addAction(Config.ACTION_PING_SYSTEM_HOOK);
        context.registerReceiver(new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context context, android.content.Intent intent) {
                String action = intent.getAction();
                if (Config.ACTION_PING_SYSTEM_HOOK.equals(action)) {
                    reportHookActiveAsync();
                } else if (Config.ACTION_CONFIG_CHANGED.equals(action)
                        || Intent.ACTION_USER_UNLOCKED.equals(action)) {
                    NotificationSummaries.this.config.refresh();
                    if (Intent.ACTION_USER_UNLOCKED.equals(action)) {
                        reportHookActiveAsync();
                    }
                } else {
                    refresh();
                }
            }
        }, filter, null, handler, Context.RECEIVER_EXPORTED);
        context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ignored, Intent intent) {
                ArrayList<String> keys = intent.getStringArrayListExtra(NotificationPresentation.KEYS);
                long[] times = intent.getLongArrayExtra(NotificationPresentation.TIMES);
                if (keys == null || times == null || keys.size() != times.length) return;
                ArrayList<String> groups = intent.getStringArrayListExtra(NotificationPresentation.GROUPS);
                boolean hasGroups = groups != null && groups.size() == times.length;
                synchronized (lock) {
                    try {
                        for (int index = 0; index < keys.size(); index++) {
                            String key = keys.get(index);
                            Object record = recordsByKey.get(key);
                            if (record != null && ((StatusBarNotification) getSbn.invoke(record)).getPostTime() == times[index]) {
                                presented.put(key, new NotificationPresentation.Placement(
                                        times[index], hasGroups ? groups.get(index) : null));
                            }
                        }
                    } catch (ReflectiveOperationException e) {
                        DiagnosticLog.w(TAG, "Failed to match rendered notifications", e);
                    }
                }
                refresh();
            }
        }, new IntentFilter(NotificationPresentation.ACTION), "android.permission.STATUS_BAR_SERVICE",
                handler, Context.RECEIVER_EXPORTED);
        handler.post(this.config::refresh);
        reportHookActiveAsync();
    }

    private void reportHookActiveAsync() {
        executor.execute(() -> {
            try {
                Bundle info = new Bundle();
                info.putInt(Config.KEY_SYSTEM_HOOK_VERSION_CODE, Config.MODULE_VERSION_CODE);
                info.putString(Config.KEY_SYSTEM_HOOK_FRAMEWORK, frameworkSummary);
                context.getContentResolver().call(
                        Uri.parse("content://" + Config.AUTHORITY),
                        Config.METHOD_REPORT_HOOK_ACTIVE,
                        "system",
                        info);
            } catch (Throwable ignored) {
            }
        });
    }

    private static String formatFrameworkSummary(ModuleMain module) {
        try {
            String name = module.getFrameworkName();
            String ver = module.getFrameworkVersion();
            int api = module.getApiVersion();
            StringBuilder sb = new StringBuilder();
            sb.append(name != null && !name.isEmpty() ? name.trim() : "LSPosed");
            if (ver != null && !ver.isEmpty()) {
                sb.append(' ').append(ver.trim());
            }
            if (api > 0) {
                sb.append(" (API ").append(api).append(')');
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "LSPosed";
        }
    }

    void refresh() {
        listRevision.incrementAndGet();
        if (reduceController != null) reduceController.onNotificationListChanged();
        if (refreshPending.compareAndSet(false, true)) {
            handler.postDelayed(() -> {
                refreshPending.set(false);
                schedulerRefresh();
            }, 150);
        }
    }

    private Bundle settings() {
        return config.get();
    }

    private Runnable onReduceStateMirrored(boolean active) {
        return config != null ? config.putBooleanLocal(Config.KEY_REDUCE_ENABLED, active) : null;
    }

    private void onAsyncConfigUpdated() {
        Bundle current = settings();
        long revision = current.getLong(Config.KEY_PROMPT_LIVE_REVISION, 0L);
        PromptVersion previous = promptVersion;
        PromptVersion next = previous.observe(revision, current.getLong(OnlineApi.REVISION, 0L));
        if (next != previous) {
            // Do not flush published cards, attempts, DND state, or another job's flight lock.
            // Serialize the cut with the worker's guarded in-flight indicator publication.
            synchronized (lock) { promptVersion = next; }
        }
        configReady = true;
        if (reduceController != null) {
            reduceController.onConfigUpdated(settings());
        }
        schedulerRefresh();
    }

    private void schedulerRefresh() {
        if (!configReady) return;
        Bundle currentSettings = settings();
        NativeSummaryScope scope = new NativeSummaryScope(ModuleMain.nativeSummaryApps(),
                currentSettings.getBoolean(Config.KEY_INCLUDE_NATIVE_SUMMARY_APPS,
                        Config.DEFAULT_INCLUDE_NATIVE_SUMMARY_APPS));
        if (!scope.equals(summaryScope)) {
            summaryScope = scope;
            listRevision.incrementAndGet();
        }
        updateModelKeepAlive(shouldKeepModelAlive(currentSettings));
        boolean enabled = currentSettings.getBoolean(Config.KEY_PRIORITY_ENABLED, Config.DEFAULT_PRIORITY_ENABLED);
        boolean ready = canAttemptInference(currentSettings);
        if ((enabled && !priorityEnabled) || (ready && !modelReady)) {
            attempted.clear();
            submittedItems.clear();
            retriedTransientBatches.clear();
        }
        modelReady = ready;
        priorityEnabled = enabled;
        boolean filter = currentSettings.getBoolean(Config.KEY_PROMOTION_FILTER);
        if (promotionEnabled != filter) {
            promotionAttempts.clear();
            retriedTransientPromotions.clear();
            promotionEnabled = filter;
            if (!filter) clearPromotions();
        }
        scheduler.refresh();
    }

    // Never advance from an inference reply (or broadcast extras). A legacy success without
    // a revision is usable only for the original revision zero. Null is an ordinary failure.
    private boolean currentReceipt(PromptVersion started, Bundle reply) {
        return promptVersion.accepts(started, reply != null,
                reply == null ? 0L : reply.getLong(Config.KEY_PROMPT_LIVE_REVISION, 0L))
                && (reply == null || reply.getLong(OnlineApi.REVISION, 0L) == started.onlineRevision);
    }

    private static boolean canAttemptInference(Bundle settings) {
        // A cold MiMo host is started *by* a committed first job. Connected/verified are
        // observations, not prerequisites for enqueue. Older providers only have those two bits.
        return settings.getBoolean(OnlineApi.AVAILABLE) || settings.getBoolean(MiMoProtocol.KEY_CAN_ENQUEUE)
                || settings.getBoolean(Config.KEY_MODEL_READY) || settings.getBoolean(MiMoProtocol.KEY_CONNECTED);
    }

    private static boolean shouldKeepModelAlive(Bundle settings) {
        return settings != null
                && !Config.INFERENCE_BACKEND_MIMO.equals(settings.getString(Config.KEY_INFERENCE_BACKEND))
                && settings.getBoolean(Config.KEY_ALWAYS_LOAD_MODEL, Config.DEFAULT_ALWAYS_LOAD_MODEL)
                && settings.getBoolean(Config.KEY_MODEL_READY, false);
    }

    private void updateModelKeepAlive(boolean enabled) {
        handler.removeCallbacks(retryKeepAlive);
        if (enabled == keepAliveBound) return;
        if (enabled) {
            Intent intent = new Intent();
            intent.setClassName("io.github.internetbugs.localainotif", "io.github.internetbugs.localainotif.ModelKeepAliveService");
            try {
                boolean ok = context.bindService(
                        intent,
                        keepAliveConnection,
                        Context.BIND_AUTO_CREATE | Context.BIND_NOT_FOREGROUND);
                keepAliveBound = ok;
                DiagnosticLog.i(TAG, "Model keep-alive bind " + (ok ? "active" : "failed"));
                if (!ok) {
                    try {
                        context.unbindService(keepAliveConnection);
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable t) {
                keepAliveBound = false;
                DiagnosticLog.w(TAG, "Failed to bind model keep-alive service", t);
            }
        } else {
            keepAliveBound = false;
            try {
                context.unbindService(keepAliveConnection);
                DiagnosticLog.i(TAG, "Model keep-alive unbound");
            } catch (Throwable t) {
                DiagnosticLog.w(TAG, "Failed to unbind model keep-alive service", t);
            }
        }
    }

    private boolean isPriorityEligible(StatusBarNotification sbn, Bundle currentSettings) {
        return PriorityNotification.isEligible(sbn.getNotification());
    }

    private boolean hasPriorityDecision(Entry entry) {
        PriorityDecision decision = priorityDecisions.get(entry.sbn.getKey());
        return decision != null
                && decision.matches(entry.classificationToken, entry.channelId);
    }

    private List<Entry> unclassifiedItems(List<Entry> items, boolean classifyEnabled, boolean priorityGroup) {
        if (!classifyEnabled || priorityGroup) return List.of();
        ArrayList<Entry> pending = new ArrayList<>();
        for (Entry entry : items) {
            if (entry.eligible
                    && (!entry.title.isBlank() || !entry.text.isBlank())
                    && !hasPriorityDecision(entry)) {
                pending.add(entry);
            }
        }
        return pending;
    }

    private void updatePriority(Entry entry) throws ReflectiveOperationException {
        Notification notification = entry.sbn.getNotification();
        PriorityDecision decision = priorityDecisions.get(entry.sbn.getKey());
        boolean important = priorityEnabled && entry.eligible && decision != null
                && decision.important()
                && decision.matches(entry.classificationToken, notification.getChannelId());
        if (PriorityNotification.setMarked(entry.sbn, important)) {
            PriorityNotification.notifyUpdated(listeners, notifyPosted, entry.record, entry.sbn);
            refresh();
        }
    }

    private List<Batch> collect(Bundle settings) throws Exception {
        NativeSummaryScope scope = summaryScope;
        boolean interactive = power.isInteractive();
        List<Entry> snapshot = new ArrayList<>();
        List<Object> priorityRecords = new ArrayList<>();
        long revision;
        synchronized (lock) {
            revision = listRevision.get();
            for (Object record : (List<?>) records.get(service)) {
                StatusBarNotification sbn = (StatusBarNotification) getSbn.invoke(record);
                boolean eligible = isPriorityEligible(sbn, settings);
                if (eligible) GroupSummaryData.rememberOriginal(sbn.getNotification());
                snapshot.add(entryFor(record, sbn, eligible));
                if (PriorityNotification.isMarked(sbn) || PriorityNotification.isGroupSummary(sbn)) {
                    priorityRecords.add(record);
                }
            }
            if (priorityGroups != null) priorityGroups.reconcile(priorityRecords, priorityEnabled);
        }
        for (Entry entry : snapshot) entry.prepareFingerprint();
        Map<String, List<Entry>> groups = new LinkedHashMap<>();
        Map<String, Entry> summaries = new HashMap<>();
        Map<String, List<Entry>> priorityMembers = new HashMap<>();
        Set<String> liveItems = new HashSet<>();
        Set<String> activeKeys = new HashSet<>();
        Set<String> awaitingGroups = new HashSet<>();
        Set<String> awaitingOrdinaryGroups = new HashSet<>();
        int minimum = settings.getInt(Config.KEY_MIN_LENGTH, Config.DEFAULT_MIN_LENGTH);
        boolean enabled = settings.getBoolean(Config.KEY_GROUP_SUMMARY, true);
        boolean classifyEnabled = isClassifyEnabled(settings);
        List<Entry> pending = new ArrayList<>();
        try {
            synchronized (lock) {
                if (listRevision.get() != revision) return List.of();
                boolean reducePending = reduceController != null && reduceController.hasPendingNotifications();
                for (Entry entry : snapshot) {
                    StatusBarNotification sbn = entry.sbn;
                    String key = sbn.getKey();
                    if (recordsByKey.get(key) != entry.record) return List.of();
                    if (reducePending || (promotionEnabled && modelReady)) collectPending(entry, reducePending, pending);
                    long postTime = sbn.getPostTime();
                    NotificationPresentation.Placement placement = presented.get(key);
                    boolean visible = placement != null && placement.postTime() == postTime;
                    if (!interactive && !visible) {
                        // Preserve the original screen-off behavior without claiming a render group.
                        presented.put(key, new NotificationPresentation.Placement(postTime, null));
                        visible = true;
                    }
                    if (visible && (sbn.getNotification().flags & Notification.FLAG_GROUP_SUMMARY) == 0) {
                        updatePriority(entry);
                    }
                    entry.captureGrouping(visible);
                }
                if (listRevision.get() != revision) return List.of();
            }
        } finally {
            submitPending(pending);
        }
        reconcileRecaps(snapshot, settings, scope, revision, interactive);
        for (Entry entry : snapshot) {
            String key = entry.sbn.getKey();
            activeKeys.add(key);
            boolean skipOrdinary = GroupSummaryData.skipsOrdinarySummary(entry.flags);
            if (!entry.visible) {
                awaitingGroups.add(entry.groupKey);
                if (!skipOrdinary) awaitingOrdinaryGroups.add(entry.groupKey);
            }
            if ((entry.flags & Notification.FLAG_GROUP_SUMMARY) != 0) {
                if (!scope.allowsPackage(entry.sbn.getPackageName())) {
                    // Clear stale module text even if this group is not currently rendered.
                    clearSummaryState(entry, revision, true, true);
                } else if (entry.visible) {
                    summaries.put(entry.groupKey, entry);
                }
                continue;
            }
            liveItems.add(key);
            // A service child still belongs to the display group while its update is
            // awaiting a render callback. It must not gate or change ordinary inference.
            if ((!entry.visible && !skipOrdinary) || (promotionEnabled && entry.promotion)) continue;
            if (!(priorityEnabled && entry.priority && !entry.priorityGrouped)) {
                groups.computeIfAbsent(entry.groupKey, unused -> new ArrayList<>()).add(entry);
            }
            if (entry.visible && enabled && priorityEnabled && entry.priority
                    && scope.allowsPackage(entry.sbn.getPackageName())
                    && PriorityNotification.canGroup(entry.sbn)) {
                priorityMembers.computeIfAbsent(priorityBatchId(entry.sbn), unused -> new ArrayList<>()).add(entry);
            }
        }
        if (listRevision.get() != revision) return List.of();
            promotionAttempts.keySet().retainAll(activeKeys);
            retriedTransientPromotions.keySet().retainAll(activeKeys);
            submittedItems.keySet().retainAll(liveItems);
            priorityDecisions.keySet().retainAll(liveItems);
            presented.keySet().retainAll(activeKeys);
            entriesByKey.keySet().retainAll(activeKeys);
            synchronized (lock) {
                if (reduceController != null && listRevision.get() == revision) reduceController.retainActiveKeys(activeKeys);
            }
            ArrayList<Batch> batches = new ArrayList<>();
            Set<String> liveGroups = new HashSet<>();
            for (Map.Entry<String, List<Entry>> group : groups.entrySet()) {
                List<Entry> serverChildren = group.getValue();
                Entry summary = summaries.get(group.getKey());
                boolean priorityGroup = summary != null && summary.prioritySummary;
                List<Entry> displayChildren = serverChildren;
                if (summary != null && !priorityGroup) {
                    // The shade can present a focus notification as a separate card while
                    // the notification service still reports the original group key.
                    displayChildren = NotificationPresentation.shadeGroupChildren(serverChildren,
                            group.getKey(), child -> child.sbn.getPostTime(),
                            child -> presented.get(child.sbn.getKey()));
                }
                List<Entry> children = summary == null || priorityGroup ? displayChildren
                        : GroupSummaryData.ordinarySummaryChildren(displayChildren, child -> child.flags);
                Set<String> awaiting = priorityGroup ? awaitingGroups : awaitingOrdinaryGroups;
                boolean eligible = enabled && modelReady && summary != null && children.size() >= 2
                        && !awaiting.contains(group.getKey());
                GroupSummaryData.SummarySource source = eligible
                        ? new GroupSummaryData.SummarySource(summary.sbn) : null;
                int total = 0;
                for (Entry child : children) {
                    eligible &= scope.allowsPackage(child.sbn.getPackageName())
                            && source != null && source.accepts(child.sbn)
                            && scope.allowsPackage(GroupSummaryData.summaryPackage(child.sbn))
                            && (priorityGroup ? child.priority : child.eligible && !child.text.isEmpty());
                    total += child.text.trim().length();
                }
                eligible &= priorityGroup || total > minimum;
                if (eligible) {
                    String id = priorityGroup ? priorityBatchId(summary.sbn) : "g:" + group.getKey();
                    Batch batch = new Batch(id, summary, children, displayChildren, classifyEnabled);
                    batches.add(batch);
                    liveGroups.add(batch.id);
                    if (priorityGroup) {
                        priorityMembers.remove(id);
                        if (!batch.fingerprint.equals(attempted.get(id))) attempted.remove(id);
                    }
                    if (classifyEnabled && !priorityGroup) {
                        Set<Entry> requested = new HashSet<>(batch.requested);
                        for (Entry child : serverChildren) {
                            if (!requested.contains(child) && child.visible && child.eligible
                                    && (!child.title.isBlank() || !child.text.isBlank())
                                    && !hasPriorityDecision(child)) {
                                batches.add(new Batch("s:" + child.sbn.getKey(), null,
                                        List.of(child), true));
                            }
                        }
                    }
                    CachedGroup cached = cachedGroups.get(batch.id);
                    if (cached != null && (!cached.fingerprint.equals(batch.fingerprint)
                            || (cached.pendingPresentation && cached.produced != promptVersion))) {
                        cachedGroups.remove(batch.id);
                        cached = null;
                    }
                    if (cached != null) {
                        if (!cached.pendingPresentation || !interactive || settings.getBoolean(
                                Config.KEY_SUMMARIZE_SCREEN_ON, Config.DEFAULT_SUMMARIZE_SCREEN_ON)) {
                            synchronized (lock) {
                                if (!isCurrentSummary(summary, revision)) continue;
                                setGroup(summary, batch.versionFingerprint, cached.summary);
                                if (cached.pendingPresentation) DiagnosticLog.i(TAG, "Applied group summary");
                                cached.pendingPresentation = false;
                            }
                        } else {
                            clearSummaryState(summary, revision, false, true);
                        }
                    } else {
                        clearSummaryState(summary, revision, true, !inFlight.containsKey(batch.id));
                    }
                } else {
                    if (summary != null) {
                        clearSummaryState(summary, revision, true, true);
                    }
                    for (Entry child : serverChildren) {
                        if (classifyEnabled && child.visible && child.eligible
                                && (!child.title.isBlank() || !child.text.isBlank())
                                && (child.flags & GroupSummaryData.AI_FLAG) == 0
                                && !hasPriorityDecision(child)) {
                            batches.add(new Batch("s:" + child.sbn.getKey(), null,
                                    List.of(child), true));
                        }
                    }
                }
            }
            for (Map.Entry<String, Entry> summary : summaries.entrySet()) {
                if (!groups.containsKey(summary.getKey())) {
                    clearSummaryState(summary.getValue(), revision, true, true);
                }
            }
            Set<String> liveBatches = new HashSet<>();
            for (Batch batch : batches) liveBatches.add(batch.id);
            for (Map.Entry<String, List<Entry>> priority : priorityMembers.entrySet()) {
                String id = priority.getKey();
                String previousAttempt = attempted.get(id);
                CachedGroup cached = cachedGroups.get(id);
                if (priority.getValue().size() < 2 || (previousAttempt == null && cached == null)) continue;
                String fingerprint = groupFingerprint(priority.getValue());
                // The synthetic priority summary may temporarily be absent. Retain only
                // entries for these same members; the next envelope must also match its epoch.
                if (previousAttempt != null && previousAttempt.startsWith(fingerprint + "@")) liveBatches.add(id);
                if (cached != null && cached.fingerprint.startsWith(fingerprint + "@")) liveGroups.add(id);
            }
            if (listRevision.get() != revision) return List.of();
            for (Entry entry : snapshot) {
                if ((entry.flags & Notification.FLAG_GROUP_SUMMARY) == 0
                        || !scope.allowsPackage(entry.sbn.getPackageName())) continue;
                Set<String> awaiting = entry.prioritySummary ? awaitingGroups : awaitingOrdinaryGroups;
                if (awaiting.contains(entry.groupKey)) {
                    String id = entry.prioritySummary ? priorityBatchId(entry.sbn) : "g:" + entry.groupKey;
                    liveGroups.add(id);
                    liveBatches.add(id);
                }
            }
            cachedGroups.keySet().retainAll(liveGroups);
            attempted.keySet().retainAll(liveBatches);
            retriedTransientBatches.keySet().retainAll(liveBatches);
            return listRevision.get() == revision ? batches : List.of();
    }

    private boolean allowsPendingRecap(NativeSummaryScope start, StatusBarNotification sbn) {
        NativeSummaryScope current = summaryScope;
        String pkg = sbn.getPackageName();
        return current.allowsPending(start, pkg) && current.allowsRecap(pkg, sbn.getNotification().flags)
                && current.allowsPending(start, GroupSummaryData.summaryPackage(sbn));
    }

    private void reconcileRecaps(List<Entry> snapshot, Bundle settings, NativeSummaryScope scope,
            long revision, boolean interactive) throws ReflectiveOperationException {
        boolean recapEnabled = settings.getBoolean(Config.KEY_NOTIFICATION_RECAP, Config.DEFAULT_NOTIFICATION_RECAP);
        boolean recapScreenOn = settings.getBoolean(Config.KEY_RECAP_SCREEN_ON, Config.DEFAULT_RECAP_SCREEN_ON);
        int recapMinLength = Config.sanitizeRecapMinLength(
                settings.getInt(Config.KEY_RECAP_MIN_LENGTH, Config.DEFAULT_RECAP_MIN_LENGTH));
        String modelPath = recapEnabled && modelReady
                ? settings.getString(Config.KEY_MODEL_PATH, Config.DEFAULT_MODEL_PATH) : null;
        boolean allowNewRecap = !interactive || recapScreenOn;
        Entry requested = null;
        String body = "";
        long generation;
        synchronized (lock) {
            if (listRevision.get() != revision) return;
            boolean resetRecaps = !java.util.Objects.equals(modelPath, recapModelPath);
            if (resetRecaps) {
                recapModelPath = modelPath;
                recapGeneration++;
                recapAttempts.clear();
                retriedTransientRecaps.clear();
            }
            recapAttempts.keySet().retainAll(recordsByKey.keySet());
            retriedTransientRecaps.keySet().retainAll(recordsByKey.keySet());
            Entry next = null;
            String nextBody = "";
            for (Entry entry : snapshot) {
                String key = entry.sbn.getKey();
                if (recordsByKey.get(key) != entry.record) continue;
                Notification notification = entry.sbn.getNotification();
                boolean baseEligible = modelPath != null
                        && scope.allowsRecap(entry.sbn.getPackageName(), notification.flags)
                        && scope.allowsPackage(GroupSummaryData.summaryPackage(entry.sbn))
                        && !(promotionEnabled && entry.promotion);
                String entryBody = NotificationRecap.body(notification);
                boolean qualifies = baseEligible && NotificationRecap.isLong(entryBody, recapMinLength);
                if (!qualifies) recapAttempts.remove(key);

                boolean isActiveInFlight = recapInFlight && key.equals(recapInFlightKey)
                        && entry.delivery == recapInFlightDelivery;
                Delivery previousAttempt = recapAttempts.get(key);
                boolean replacedAcrossEdit = previousAttempt != null
                        && previousAttempt.prompts != entry.delivery.prompts;
                if (notification.extras != null) {
                    boolean changed = false;
                    if ((!qualifies || resetRecaps || replacedAcrossEdit)
                            && notification.extras.containsKey(NotificationRecap.EXTRA)) {
                        notification.extras.remove(NotificationRecap.EXTRA);
                        changed = true;
                    }
                    if ((!qualifies || resetRecaps || !isActiveInFlight)
                            && notification.extras.containsKey(NotificationRecap.EXTRA_IN_FLIGHT)) {
                        notification.extras.remove(NotificationRecap.EXTRA_IN_FLIGHT);
                        changed = true;
                    }
                    changed |= NotificationRecap.clearUnusedSkipCompatibility(notification.extras);
                    if (changed) {
                        PriorityNotification.notifyUpdated(listeners, notifyPosted, entry.record, entry.sbn);
                    }
                }
                if (!qualifies || !allowNewRecap || recapInFlight || !entry.visible
                        || recapAttempts.get(key) == entry.delivery
                        || (next != null && next.sbn.getPostTime() > entry.sbn.getPostTime())) continue;
                next = entry;
                nextBody = entryBody;
            }
            if (next == null) return;
            requested = next;
            body = nextBody;
            generation = recapGeneration;
            String reqKey = requested.sbn.getKey();
            recapInFlight = true;
            recapInFlightKey = reqKey;
            recapInFlightDelivery = requested.delivery;
            recapAttempts.put(reqKey, requested.delivery);
            Notification reqNotif = requested.sbn.getNotification();
            if (reqNotif.extras != null) {
                reqNotif.extras.putString(NotificationRecap.EXTRA_IN_FLIGHT, NotificationRecap.bodyFingerprint(body));
                NotificationRecap.markSkipCompatibility(reqNotif);
                PriorityNotification.notifyUpdated(listeners, notifyPosted, requested.record, requested.sbn);
            }
        }
        Entry target = requested;
        String targetBody = body;
        int targetMinLength = recapMinLength;
        long targetGeneration = generation;
        PromptVersion started = promptVersion;
        executor.execute(() -> {
            Bundle reply = null;
            boolean transientFailure = false;
            try {
                Bundle input = new Bundle();
                input.putString(NotificationRecap.TITLE, LlmEngine.clip(GroupSummaryData.summaryTitle(target.sbn, target.title), 120));
                input.putString(NotificationRecap.BODY, LlmEngine.clip(targetBody, NotificationRecap.MAX_INPUT_LENGTH));
                input.putString("appLabel", appLabel(target.sbn.getPackageName()));
                input.putInt(NotificationRecap.MIN_LENGTH, targetMinLength);
                input.putLong(OnlineApi.REVISION, started.onlineRevision);
                long posted = target.delivery.offerItem(started, false);
                if (posted > 0) {
                    input.putLongArray(OnlineApi.POSTED, new long[] {posted});
                    // Check before truncation, including the channel. Send only a hint, never extra text.
                    input.putBoolean(OnlineApi.SENSITIVE_SOURCE, SensitiveNotification.matches(
                            target.title, targetBody, target.text, target.channelId, target.sbn.getPackageName(),
                            GroupSummaryData.summaryPackage(target.sbn)));
                }
                reply = ModuleMain.callProvider(context, NotificationRecap.METHOD, input,
                        () -> promptVersion == started && allowsPendingRecap(scope, target.sbn));
                transientFailure = (reply == null);
            } catch (Throwable t) {
                transientFailure = true;
                DiagnosticLog.e(TAG, "Recap request failed", t);
            } finally {
                Bundle result = reply;
                boolean finalTransient = transientFailure;
                handler.post(() -> finishRecap(target, targetBody, targetGeneration, scope, started, result, finalTransient));
            }
        });
    }

    private void finishRecap(Entry requested, String body, long generation, NativeSummaryScope scope,
            PromptVersion started, Bundle reply, boolean transientFailure) {
        // Serialized across edits; never clear this slot in the config callback.
        if (recapInFlightDelivery != requested.delivery) return;
        recapInFlight = false;
        recapInFlightKey = null;
        recapInFlightDelivery = null;
        try {
            boolean accepted = currentReceipt(started, reply);
            String recap = accepted && reply != null && "0".equals(reply.getString("status"))
                    ? reply.getString(NotificationRecap.EXTRA, "") : "";
            Bundle currentSettings = settings();
            boolean canApply = !recap.isBlank()
                    && generation == recapGeneration
                    && currentSettings.getBoolean(Config.KEY_NOTIFICATION_RECAP, Config.DEFAULT_NOTIFICATION_RECAP)
                    && canAttemptInference(currentSettings)
                    && java.util.Objects.equals(recapModelPath, currentSettings.getString(
                            Config.KEY_MODEL_PATH, Config.DEFAULT_MODEL_PATH));
            int currentMinLength = Config.sanitizeRecapMinLength(
                    currentSettings.getInt(Config.KEY_RECAP_MIN_LENGTH, Config.DEFAULT_RECAP_MIN_LENGTH));
            synchronized (lock) {
                String key = requested.sbn.getKey();
                if (recordsByKey.get(key) != requested.record) return;
                StatusBarNotification sbn = (StatusBarNotification) getSbn.invoke(requested.record);
                if (sbn != requested.sbn || sbn.getPostTime() != requested.delivery.postTime) return;
                Notification notification = sbn.getNotification();
                boolean changed = false;
                if (notification.extras != null && notification.extras.containsKey(NotificationRecap.EXTRA_IN_FLIGHT)) {
                    notification.extras.remove(NotificationRecap.EXTRA_IN_FLIGHT);
                    changed = true;
                }
                String latestBody = NotificationRecap.body(notification);
                if (!body.equals(latestBody)
                        || !requested.title.equals(GroupSummaryData.title(notification))) {
                    recapAttempts.remove(key, requested.delivery);
                    retriedTransientRecaps.remove(key, requested.delivery);
                } else if (!NotificationRecap.isLong(latestBody, currentMinLength) || !allowsPendingRecap(scope, sbn)) {
                    recapAttempts.remove(key, requested.delivery);
                    retriedTransientRecaps.remove(key, requested.delivery);
                } else if (canApply
                        && !(promotionEnabled && PromotionNotification.isMarked(sbn))
                        && notification.extras != null) {
                    retriedTransientRecaps.remove(key);
                    notification.extras.putString(NotificationRecap.EXTRA, recap);
                    NotificationRecap.markSkipCompatibility(notification);
                    changed = true;
                } else if (accepted && transientFailure && retriedTransientRecaps.get(key) != requested.delivery) {
                    retriedTransientRecaps.put(key, requested.delivery);
                    scheduleTransientRetry(() -> {
                        synchronized (lock) {
                            recapAttempts.remove(key, requested.delivery);
                        }
                    });
                }
                changed |= NotificationRecap.clearUnusedSkipCompatibility(notification.extras);
                if (changed) {
                    PriorityNotification.notifyUpdated(listeners, notifyPosted, requested.record, sbn);
                }
            }
        } catch (Exception exception) {
            DiagnosticLog.w(TAG, "Failed to apply notification recap", exception);
        } finally {
            scheduler.refresh();
        }
    }

    private boolean isCurrentSummary(Entry summary, long revision) {
        return listRevision.get() == revision && recordsByKey.get(summary.sbn.getKey()) == summary.record;
    }

    private void clearSummaryState(Entry summary, long revision, boolean clearText, boolean clearIndicator)
            throws Exception {
        synchronized (lock) {
            if (!isCurrentSummary(summary, revision) || summary.sbn.getNotification().extras == null) return;
            if (clearText) clearGroup(summary);
            if (clearIndicator) clearSummarizing(summary);
        }
    }

    private static String priorityBatchId(StatusBarNotification sbn) {
        return "vip:" + PriorityNotification.groupKey(sbn);
    }

    private static String groupFingerprint(List<Entry> children) {
        ArrayList<String> items = new ArrayList<>(children.size());
        for (Entry child : children) items.add(child.classificationToken);
        return GroupSummaryData.groupFingerprint(items, children.get(0).sbn);
    }

    private static String groupVersionFingerprint(List<Entry> children, boolean ordinaryGroup) {
        ArrayList<String> items = new ArrayList<>(children.size());
        for (Entry child : children) {
            items.add(GroupSummaryData.groupVersionPart(child.sbn.getKey(), child.sbn.getPostTime(),
                    child.flags, ordinaryGroup));
        }
        return GroupSummaryData.groupFingerprint(items, children.get(0).sbn);
    }

    private int unsent(Batch batch) {
        if (batch.started != promptVersion || inFlight.containsKey(batch.id)
                || batch.fingerprint.equals(attempted.get(batch.id))) return 0;
        if (batch.summary != null && batch.toClassify.isEmpty() && cachedGroups.containsKey(batch.id)) return 0;
        if (!classificationInFlight.isEmpty()) {
            for (Entry entry : batch.toClassify) {
                if (classificationInFlight.contains(entry.classificationToken)) return 0;
            }
        }
        if (batch.summary != null) {
            return batch.children.size();
        }
        int count = 0;
        for (Entry child : batch.children) {
            if (!child.classificationToken.equals(submittedItems.get(child.sbn.getKey()))) count++;
        }
        return count;
    }

    private Runnable prepareDispatch(int threshold) {
        try {
            Bundle settings = settings();
            List<Batch> batches = collect(settings);
            int count = 0;
            for (Batch batch : batches) {
                count += unsent(batch);
                if (count >= threshold) {
                    return () -> dispatch(batches);
                }
            }
        } catch (Exception e) {
            DiagnosticLog.e(TAG, "Failed to collect active notifications", e);
        }
        return null;
    }

    private void dispatch(List<Batch> batches) {
        try {
            for (Batch batch : batches) {
                if (unsent(batch) == 0) continue;
                attempted.put(batch.id, batch.fingerprint);
                inFlight.put(batch.id, batch);
                // Only items actually queued for classification count as submitted; older group children keep their fallback batches.
                for (Entry entry : batch.toClassify) {
                    submittedItems.put(entry.sbn.getKey(), entry.classificationToken);
                    classificationInFlight.add(entry.classificationToken);
                }
                boolean needsSummary = batch.summary != null && !cachedGroups.containsKey(batch.id);
                executor.execute(() -> request(batch, needsSummary));
            }
        } catch (Exception e) {
            DiagnosticLog.e(TAG, "Failed to dispatch summaries", e);
        }
    }

    private boolean isClassifyEnabled(Bundle settings) {
        boolean reduceActive = reduceController != null && reduceController.isActive();
        return (priorityEnabled || reduceActive) && settings != null && canAttemptInference(settings)
                && settings.getBoolean(Config.KEY_CLASSIFY_ENABLED, DEFAULT_CLASSIFY_ENABLED);
    }

    private void clearPromotions() {
        synchronized (lock) {
            try {
                for (Object record : (List<?>) records.get(service)) {
                    try {
                        StatusBarNotification item = (StatusBarNotification) getSbn.invoke(record);
                        updatePromotion(record, item, false);
                    } catch (ReflectiveOperationException | RuntimeException error) {
                        DiagnosticLog.w(TAG, "Could not restore promotion notification", error);
                    }
                }
            } catch (ReflectiveOperationException error) {
                DiagnosticLog.w(TAG, "Could not restore promotion notifications", error);
            }
        }
    }

    private void updatePromotion(Object record, StatusBarNotification item, boolean promotion)
            throws ReflectiveOperationException {
        if (PromotionNotification.setMarked(item, promotion)) {
            PriorityNotification.notifyUpdated(listeners, notifyPosted, record, item);
        }
    }

    private void dispatchPendingClassifications() {
        if (!configReady || reduceController == null || !reduceController.hasPendingNotifications()) return;
        ArrayList<Entry> pendingEntries = new ArrayList<>();
        ArrayList<Entry> snapshot = new ArrayList<>();
        synchronized (lock) {
            try {
                for (String key : reduceController.pendingKeys()) {
                    Object record = recordsByKey.get(key);
                    if (record == null) continue;
                    StatusBarNotification sbn = (StatusBarNotification) getSbn.invoke(record);
                    snapshot.add(entryFor(record, sbn, isPriorityEligible(sbn, settings())));
                }
            } catch (Exception e) {
                DiagnosticLog.e(TAG, "Failed to scan pending Reduce Interruptions notifications", e);
            }
        }
        try {
            for (Entry entry : snapshot) {
                entry.prepareFingerprint();
                synchronized (lock) {
                    if (recordsByKey.get(entry.sbn.getKey()) == entry.record) collectPending(entry, true, pendingEntries);
                }
            }
        } finally {
            submitPending(pendingEntries);
        }
    }

    private void collectPending(Entry entry, boolean reducePending, List<Entry> pendingEntries) {
        StatusBarNotification sbn = entry.sbn;
        Notification notification = sbn.getNotification();
        if ((notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
        String key = sbn.getKey();
        boolean reduce = reducePending && reduceController.isPending(key, entry.fingerprint);
        if (reduce && entry.delivery.prompts != promptVersion) {
            // Was pending before this edit. Settle only that original pending item silently;
            // never reset resolvedFingerprints or grant a new breakthrough on a config change.
            reduceController.onClassifiedLocked(key, entry.fingerprint, false, false, entry.record, sbn);
            reduce = false;
        }
        boolean checkPromotion = promotionEnabled && modelReady
                && PromotionNotification.isCandidate(notification)
                && promotionAttempts.get(key) != entry.delivery;
        if (!reduce && !checkPromotion) return;
        if (!modelReady || (entry.title.isBlank() && entry.text.isBlank())) {
            if (reduce) reduceController.onClassifiedLocked(key, entry.fingerprint, false, false, entry.record, sbn);
            return;
        }
        PriorityDecision cached = priorityDecisions.get(key);
        if (cached != null && cached.matches(entry.classificationToken, notification.getChannelId())) {
            if (checkPromotion) {
                try {
                    updatePromotion(entry.record, sbn, cached.promotion());
                    promotionAttempts.put(key, entry.delivery);
                } catch (ReflectiveOperationException error) {
                    DiagnosticLog.w(TAG, "Failed to update promotion", error);
                }
            }
            if (reduce) reduceController.onClassifiedLocked(key, entry.fingerprint, true, cached.important(), entry.record, sbn);
            return;
        }
        if (!classificationInFlight.add(entry.classificationToken)) return;
        if (checkPromotion) promotionAttempts.put(key, entry.delivery);
        pendingEntries.add(entry);
    }

    private void submitPending(List<Entry> pendingEntries) {
        if (pendingEntries.isEmpty()) return;
        PromptVersion started = promptVersion;
        executor.execute(() -> {
            for (int start = 0; start < pendingEntries.size(); start += GroupSummaryData.MAX_ITEMS) {
                int end = Math.min(start + GroupSummaryData.MAX_ITEMS, pendingEntries.size());
                List<Entry> requested = pendingEntries.subList(start, end);
                Bundle classification = null;
                try {
                    classification = classify(requested, started);
                } catch (Throwable t) {
                    DiagnosticLog.e(TAG, "Pending classification failed", t);
                } finally {
                    Bundle finalClassification = classification;
                    handler.post(() -> finishPendingClassification(requested, started, finalClassification));
                }
            }
        });
    }

    private void finishPendingClassification(List<Entry> items, PromptVersion started, Bundle classification) {
        boolean accepted = currentReceipt(started, classification);
        boolean transientFailure = accepted && classification == null;
        boolean ok = accepted && classification != null && "0".equals(classification.getString("status"));
        ArrayList<String> classes = ok ? classification.getStringArrayList(PriorityNotification.CLASS_LIST) : null;
        ArrayList<String> vips = ok ? classification.getStringArrayList(PriorityNotification.VIP_LIST) : null;
        ArrayList<String> errors = ok ? classification.getStringArrayList(InferenceProvider.OUT_ERRORS) : null;
        int count = items.size();
        boolean validShape = ok && classes != null && vips != null && errors != null
                && classes.size() == count && vips.size() == count && errors.size() == count;

        synchronized (lock) {
            for (int index = 0; index < count; index++) {
                Entry requested = items.get(index);
                String key = requested.sbn.getKey();
                classificationInFlight.remove(requested.classificationToken);
                try {
                    boolean itemClassified = validShape && "0".equals(errors.get(index));
                    boolean vip = itemClassified && PriorityNotification.isImportant(
                            classes.get(index), vips.get(index));

                    Object record = recordsByKey.get(key);
                    StatusBarNotification sbn = record != null
                            ? (StatusBarNotification) getSbn.invoke(record)
                            : null;
                    boolean sameContent = sameNotification(requested, record, sbn);

                    if (itemClassified && sameContent) {
                        retriedTransientPromotions.remove(key);
                        boolean promotion = Classifier.CLASS_NOISE.equals(classes.get(index));
                        priorityDecisions.put(key, new PriorityDecision(
                                requested.classificationToken, requested.channelId, vip, promotion));
                        submittedItems.put(key, requested.classificationToken);
                        attempted.put("s:" + key, groupFingerprint(List.of(requested)));
                        boolean important = priorityEnabled && vip && isPriorityEligible(sbn, settings());
                        boolean changed = PriorityNotification.setMarked(sbn, important);
                        changed |= PromotionNotification.setMarked(sbn, promotionEnabled && promotion
                                && PromotionNotification.isCandidate(sbn.getNotification()));
                        boolean breakthroughPending = vip && reduceController != null
                                && reduceController.isPending(key, requested.fingerprint);
                        if (changed && !breakthroughPending) {
                            PriorityNotification.notifyUpdated(listeners, notifyPosted, record, sbn);
                        }
                    } else if (transientFailure && sameContent) {
                        Delivery delivered = requested.delivery;
                        if (promotionAttempts.get(key) == delivered
                                && retriedTransientPromotions.get(key) != delivered) {
                            retriedTransientPromotions.put(key, delivered);
                            scheduleTransientRetry(() -> {
                                synchronized (lock) {
                                    promotionAttempts.remove(key, delivered);
                                }
                            });
                        }
                    }

                    if (reduceController != null && sameContent) {
                        // Never consume a replacement's pending DND entry, even if its raw
                        // fingerprint is identical. A stale reply for the original is silent.
                        boolean actionable = itemClassified && requested.delivery.prompts == promptVersion;
                        reduceController.onClassifiedLocked(key, requested.fingerprint,
                                actionable, actionable && vip, record, sbn);
                    }
                } catch (Exception e) {
                    DiagnosticLog.e(TAG, "Failed to apply Reduce Interruptions classification", e);
                }
            }
        }
        refresh();
    }

    private static boolean sameNotification(Entry requested, Object record, StatusBarNotification sbn) {
        return record == requested.record && sbn != null && sbn == requested.sbn
                && sbn.getPostTime() == requested.delivery.postTime
                && requested.fingerprint.equals(GroupSummaryData.itemFingerprint(sbn))
                && java.util.Objects.equals(requested.channelId, sbn.getNotification().getChannelId());
    }

    private boolean allowsPendingGroupSummary(Batch batch) {
        if (batch.summary == null || batch.started != promptVersion) return false;
        NativeSummaryScope current = summaryScope;
        if (!current.allowsPending(batch.scope, batch.summary.sbn.getPackageName())) return false;
        for (Entry child : batch.children) {
            if (!current.allowsPending(batch.scope, child.sbn.getPackageName())
                    || !current.allowsPending(batch.scope, GroupSummaryData.summaryPackage(child.sbn))) return false;
        }
        return true;
    }

    private void request(Batch batch, boolean needsSummary) {
        if (needsSummary) {
            markSummarizing(batch);
        }
        Bundle reply = null;
        boolean skipGroupSummaryForNewVip = false;
        boolean classifyTransientFailure = false;
        boolean summaryTransientFailure = false;
        try {
            // Pass1:仅对尚未分类的条目做一次分类;已分类条目与重要通知组不再重复分类,避免耗时与模型抖动导致退出重要通知。
            Bundle classes = null;
            try {
                classes = classify(batch.toClassify, batch.started);
            } finally {
                if (!batch.toClassify.isEmpty()) {
                    classifyTransientFailure = (classes == null);
                    Bundle finalClasses = classes;
                    handler.post(() -> {
                        try {
                            if (finalClasses != null && currentReceipt(batch.started, finalClasses)) {
                                applyPriorityClassification(batch.toClassify, finalClasses);
                            }
                        } finally {
                            for (Entry entry : batch.toClassify) {
                                classificationInFlight.remove(entry.classificationToken);
                            }
                            if (reduceController != null && reduceController.hasPendingNotifications()) {
                                dispatchPendingClassifications();
                            }
                        }
                    });
                }
            }
            skipGroupSummaryForNewVip = batch.summary != null && !batch.priorityGroup
                    && priorityEnabled && currentReceipt(batch.started, classes) && containsImportantVip(classes);
            // 对齐 iOS 语义:单条通知不摘要、原文完整显示;只有成组批次才请求组摘要。
            // 分类照常执行(单条噪音治理仍然生效),单条时 reply 为 null,finish() 只走静默路径。
            if (needsSummary && !skipGroupSummaryForNewVip && allowsPendingGroupSummary(batch)) {
                try {
                    Bundle input = new Bundle();
                    ArrayList<String> messages = new ArrayList<>();
                    ArrayList<String> titles = new ArrayList<>();
                    for (Entry entry : batch.requested) {
                        messages.add(entry.text);
                        titles.add(GroupSummaryData.summaryTitle(entry.sbn, entry.title));
                    }
                    input.putStringArrayList("messageList", messages);
                    input.putStringArrayList("titles", titles);
                    String packageName = GroupSummaryData.summaryPackage(batch.children.get(0).sbn);
                    input.putString("package", packageName);
                    input.putString("appLabel", appLabel(packageName));
                    input.putInt("totalCount", batch.children.size());
                    input.putInt("distinctTitles", countDistinctTitles(batch.children));
                    input.putBoolean(Config.KEY_INCLUDE_ITEM_SUMMARIES, false);
                    input.putLong(OnlineApi.REVISION, batch.started.onlineRevision);
                    if (batch.summary.delivery.offerGroup(batch.started, batch.fingerprint)) {
                        long[] posted = new long[batch.requested.size()];
                        boolean sensitiveSource = false;
                        for (int i = 0; i < posted.length; i++) {
                            Entry child = batch.requested.get(i);
                            Delivery delivery = child.delivery;
                            sensitiveSource |= SensitiveNotification.matches(child.channelId, child.sbn.getPackageName(),
                                    GroupSummaryData.summaryPackage(child.sbn), child.title, child.text);
                            if (delivery.prompts.onlineRevision == batch.started.onlineRevision) {
                                posted[i] = delivery.postTime;
                            }
                        }
                        input.putLongArray(OnlineApi.POSTED, posted);
                        input.putBoolean(OnlineApi.SENSITIVE_SOURCE, sensitiveSource);
                    }
                    DiagnosticLog.i(TAG, "Requesting group summary: " + batch.requested.size() + " notification(s)");
                    reply = ModuleMain.callProvider(context, "summarize_group", input,
                            () -> allowsPendingGroupSummary(batch));
                    summaryTransientFailure = (reply == null);
                } catch (Exception e) {
                    summaryTransientFailure = true;
                    DiagnosticLog.e(TAG, "Summary request failed", e);
                }
            }
        } finally {
            Bundle result = reply;
            boolean skippedSummary = skipGroupSummaryForNewVip;
            boolean finalClassifyTransient = classifyTransientFailure;
            boolean finalSummaryTransient = summaryTransientFailure;
            handler.post(() -> finish(batch, result, skippedSummary,
                    finalClassifyTransient, finalSummaryTransient));
        }
    }

    private static int countDistinctTitles(List<Entry> children) {
        if (children == null || children.isEmpty()) return 0;
        Set<String> seen = new HashSet<>();
        for (Entry child : children) {
            String title = GroupSummaryData.summaryTitle(child.sbn, child.title)
                    .trim().toLowerCase(java.util.Locale.ROOT);
            if (!title.isEmpty()) seen.add(title);
        }
        return seen.size();
    }

    /** User-visible app name for summary prompts; empty on failure so the provider falls back. */
    private String appLabel(String packageName) {
        try {
            android.content.pm.PackageManager pm = context.getPackageManager();
            CharSequence label = pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0));
            return label == null ? "" : label.toString().trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean containsImportantVip(Bundle classification) {
        if (classification == null || !"0".equals(classification.getString("status"))) return false;
        ArrayList<String> classes = classification.getStringArrayList(PriorityNotification.CLASS_LIST);
        ArrayList<String> vips = classification.getStringArrayList(PriorityNotification.VIP_LIST);
        ArrayList<String> errors = classification.getStringArrayList(InferenceProvider.OUT_ERRORS);
        if (classes == null || vips == null || errors == null
                || classes.size() != vips.size() || classes.size() != errors.size()) return false;
        for (int i = 0; i < classes.size(); i++) {
            if ("0".equals(errors.get(i)) && PriorityNotification.isImportant(classes.get(i), vips.get(i))) {
                return true;
            }
        }
        return false;
    }

    private void applyPriorityClassification(List<Entry> items, Bundle classification) {
        if (!"0".equals(classification.getString("status"))) return;
        ArrayList<String> classes = classification.getStringArrayList(PriorityNotification.CLASS_LIST);
        ArrayList<String> vips = classification.getStringArrayList(PriorityNotification.VIP_LIST);
        ArrayList<String> errors = classification.getStringArrayList(InferenceProvider.OUT_ERRORS);
        int count = items.size();
        if (classes == null || vips == null || errors == null
                || classes.size() != count || vips.size() != count || errors.size() != count) return;
        Bundle currentSettings = settings();
        synchronized (lock) {
            try {
                for (int index = 0; index < count; index++) {
                    if (!"0".equals(errors.get(index))) continue;
                    Entry requested = items.get(index);
                    Object record = recordsByKey.get(requested.sbn.getKey());
                    if (record == null) continue;
                    StatusBarNotification sbn = (StatusBarNotification) getSbn.invoke(record);
                    boolean sameDelivery = sameNotification(requested, record, sbn);
                    // Preserve the existing same-content cache hit for a replacement only
                    // within the SAME prompt generation; never apply its UI/DND side effects.
                    if (!sameDelivery && (requested.delivery.prompts != promptVersion || sbn == null
                            || !requested.fingerprint.equals(GroupSummaryData.itemFingerprint(sbn))
                            || !java.util.Objects.equals(requested.channelId, sbn.getNotification().getChannelId()))) continue;
                    PriorityDecision decision = new PriorityDecision(requested.classificationToken,
                            requested.channelId,
                            PriorityNotification.isImportant(classes.get(index), vips.get(index)),
                            Classifier.CLASS_NOISE.equals(classes.get(index)));
                    PriorityDecision existing = priorityDecisions.get(sbn.getKey());
                    if (existing != null && existing.matches(requested.classificationToken,
                            requested.channelId)) {
                        continue;
                    }
                    priorityDecisions.put(sbn.getKey(), decision);
                    if (!sameDelivery) continue;
                    boolean changed = PriorityNotification.setMarked(sbn, priorityEnabled
                            && isPriorityEligible(sbn, currentSettings) && decision.important());
                    changed |= PromotionNotification.setMarked(sbn, promotionEnabled && decision.promotion()
                            && PromotionNotification.isCandidate(sbn.getNotification()));
                    if (changed) {
                        PriorityNotification.notifyUpdated(listeners, notifyPosted, record, sbn);
                    }
                    if (reduceController != null) {
                        boolean actionable = requested.delivery.prompts == promptVersion;
                        reduceController.onClassifiedLocked(sbn.getKey(), requested.fingerprint,
                                actionable, actionable && decision.important(), record, sbn);
                    }
                }
            } catch (Exception e) {
                DiagnosticLog.e(TAG, "Failed to apply priority classification", e);
            }
        }
    }

    /** Pass1 分类调用:对未分类条目一次;任何异常都返回 null,让调用方全批按 normal 继续,不抛错。 */
    private Bundle classify(List<Entry> items, PromptVersion started) {
        if (items == null || items.isEmpty() || promptVersion != started) return null;
        try {
            Bundle input = new Bundle();
            ArrayList<String> messages = new ArrayList<>(items.size());
            ArrayList<String> titles = new ArrayList<>(items.size());
            ArrayList<String> packages = new ArrayList<>(items.size());
            ArrayList<String> channels = new ArrayList<>(items.size());
            for (Entry entry : items) {
                messages.add(entry.text);
                titles.add(GroupSummaryData.summaryTitle(entry.sbn, entry.title));
                packages.add(GroupSummaryData.summaryPackage(entry.sbn));
                channels.add(entry.channelId);
            }
            input.putStringArrayList("messageList", messages);
            input.putStringArrayList("titles", titles);
            input.putStringArrayList("packages", packages);
            input.putStringArrayList("channels", channels);
            long[] posted = new long[items.size()];
            for (int i = 0; i < items.size(); i++) posted[i] = items.get(i).delivery.offerItem(started, true);
            input.putLong(OnlineApi.REVISION, started.onlineRevision);
            input.putLongArray(OnlineApi.POSTED, posted);
            DiagnosticLog.i(TAG, "Requesting classification for " + items.size() + " notification(s)");
            return ModuleMain.callProvider(context, "classify", input, () -> promptVersion == started);
        } catch (Exception e) {
            DiagnosticLog.e(TAG, "Classification request failed; batch treated as normal", e);
            return null;
        }
    }

    private void finish(Batch requested, Bundle reply, boolean skippedSummary,
            boolean classifyTransientFailure, boolean summaryTransientFailure) {
        // inFlight is serialized by logical id and never cleared on an edit. Release only
        // in this terminal callback. A newer same-id dispatch cannot already own the slot.
        if (!inFlight.remove(requested.id, requested)) return;
        if (!currentReceipt(requested.started, reply)) {
            // Reconcile the indicator against the current delivery rather than editing a
            // replacement here; leave old attempts as tombstones for untouched old cards.
            refresh();
            return;
        }
        String summary = reply != null && "0".equals(reply.getString("status"))
                ? reply.getString("group_summary", "") : "";
        boolean scopeChanged = requested.summary != null && !allowsPendingGroupSummary(requested);
        if (requested.summary != null && !scopeChanged && !summary.isBlank()) {
            cachedGroups.put(requested.id, new CachedGroup(requested.fingerprint, summary, requested.started));
        } else {
            boolean screenDeferred = requested.summary != null && !settings().getBoolean(
                    Config.KEY_SUMMARIZE_SCREEN_ON, Config.DEFAULT_SUMMARIZE_SCREEN_ON) && power.isInteractive();
            if (skippedSummary || screenDeferred || scopeChanged) {
                attempted.remove(requested.id, requested.fingerprint);
            }
            clearSummarizing(requested);
        }
        if ((classifyTransientFailure || summaryTransientFailure) && !skippedSummary) {
            if (!requested.fingerprint.equals(retriedTransientBatches.get(requested.id))) {
                retriedTransientBatches.put(requested.id, requested.fingerprint);
                boolean retryClassify = classifyTransientFailure;
                scheduleTransientRetry(() -> {
                    attempted.remove(requested.id, requested.fingerprint);
                    if (retryClassify) {
                        for (Entry entry : requested.toClassify) {
                            submittedItems.remove(entry.sbn.getKey(), entry.classificationToken);
                        }
                    }
                });
            }
        } else if (!classifyTransientFailure && !summaryTransientFailure) {
            retriedTransientBatches.remove(requested.id);
        }
        refresh();
    }

    private void scheduleTransientRetry(Runnable unlock) {
        boolean wasEmpty = pendingTransientRetries.isEmpty();
        long due = SystemClock.uptimeMillis() + TRANSIENT_RETRY_DELAY_MS;
        pendingTransientRetries.addLast(new PendingTransientRetry(due, promptVersion, unlock));
        if (wasEmpty) {
            handler.postDelayed(delayedTransientRetryRunner, TRANSIENT_RETRY_DELAY_MS);
        }
    }

    private void drainTransientRetries() {
        long now = SystemClock.uptimeMillis();
        boolean unlocked = false;
        while (!pendingTransientRetries.isEmpty()
                && pendingTransientRetries.peekFirst().dueUptimeMillis <= now) {
            PendingTransientRetry item = pendingTransientRetries.removeFirst();
            if (item.prompts == promptVersion) {
                item.unlock.run();
                unlocked = true;
            }
        }
        if (!pendingTransientRetries.isEmpty()) {
            long delay = Math.max(1L, pendingTransientRetries.peekFirst().dueUptimeMillis - now);
            handler.postDelayed(delayedTransientRetryRunner, delay);
        }
        if (unlocked) {
            refresh();
        }
    }

    private Entry entryFor(Object record, StatusBarNotification sbn, boolean eligible) {
        String key = sbn.getKey();
        String title = GroupSummaryData.title(sbn.getNotification());
        String text = GroupSummaryData.text(sbn.getNotification());
        Entry cached = entriesByKey.get(key);
        boolean sameContent = cached != null && cached.title.equals(title) && cached.text.equals(text);
        boolean sameEnvelope = sameContent && cached.record == record && cached.sbn == sbn
                && java.util.Objects.equals(cached.channelId, sbn.getNotification().getChannelId());
        Delivery delivery = promptVersion.delivery(cached == null ? null : cached.delivery, sameEnvelope, sbn.getPostTime());
        if (cached != null && delivery == cached.delivery && cached.eligible == eligible
                && cached.when == sbn.getNotification().when) return cached;
        String fingerprint = sameContent ? cached.fingerprint : null;
        Entry entry = new Entry(record, sbn, eligible, title, text, fingerprint, delivery);
        entriesByKey.put(key, entry);
        return entry;
    }

    private void setGroup(Entry entry, String versionFingerprint, String summary) throws Exception {
        Bundle extras = entry.sbn.getNotification().extras;
        boolean hadSummarizing = extras.containsKey(GroupSummaryData.SUMMARIZING_FP);
        if (!hadSummarizing && versionFingerprint.equals(extras.getString(GroupSummaryData.FINGERPRINT))
                && summary.equals(extras.getString(GroupSummaryData.SUMMARY))) return;
        extras.remove(GroupSummaryData.SUMMARIZING_FP);
        extras.putString(GroupSummaryData.FINGERPRINT, versionFingerprint);
        extras.putString(GroupSummaryData.SUMMARY, summary);
        PriorityNotification.notifyUpdated(listeners, notifyPosted, entry.record, entry.sbn);
    }

    private void clearGroup(Entry entry) throws Exception {
        Bundle extras = entry.sbn.getNotification().extras;
        if (!extras.containsKey(GroupSummaryData.SUMMARY)
                && !extras.containsKey(GroupSummaryData.FINGERPRINT)) return;
        extras.remove(GroupSummaryData.FINGERPRINT);
        extras.remove(GroupSummaryData.SUMMARY);
        PriorityNotification.notifyUpdated(listeners, notifyPosted, entry.record, entry.sbn);
    }

    private void markSummarizing(Batch batch) {
        if (batch == null || batch.summary == null) return;
        String summaryKey = batch.summary.sbn.getKey();
        synchronized (lock) {
            try {
                Object record = recordsByKey.get(summaryKey);
                if (record != batch.summary.record || !allowsPendingGroupSummary(batch)) return;
                StatusBarNotification sbn = (StatusBarNotification) getSbn.invoke(record);
                if (sbn == null) return;
                Bundle extras = sbn.getNotification().extras;
                // Do not show thinking indicator if this exact version already has a finished summary.
                String existingSummary = extras.getString(GroupSummaryData.SUMMARY);
                if (existingSummary != null && !existingSummary.isBlank()
                        && batch.versionFingerprint.equals(extras.getString(GroupSummaryData.FINGERPRINT))) {
                    return;
                }
                if (batch.versionFingerprint.equals(extras.getString(GroupSummaryData.SUMMARIZING_FP))) return;
                extras.putString(GroupSummaryData.SUMMARIZING_FP, batch.versionFingerprint);
                PriorityNotification.notifyUpdated(listeners, notifyPosted, record, sbn);
            } catch (Exception e) {
                DiagnosticLog.w(TAG, "Failed to mark summarizing state", e);
            }
        }
    }

    private void clearSummarizing(Entry entry) throws Exception {
        if (entry == null) return;
        Bundle extras = entry.sbn.getNotification().extras;
        if (!extras.containsKey(GroupSummaryData.SUMMARIZING_FP)) return;
        extras.remove(GroupSummaryData.SUMMARIZING_FP);
        PriorityNotification.notifyUpdated(listeners, notifyPosted, entry.record, entry.sbn);
    }

    private void clearSummarizing(Batch batch) {
        if (batch == null || batch.summary == null) return;
        String summaryKey = batch.summary.sbn.getKey();
        synchronized (lock) {
            try {
                Object record = recordsByKey.get(summaryKey);
                if (record == null) return;
                StatusBarNotification sbn = (StatusBarNotification) getSbn.invoke(record);
                if (sbn == null) return;
                Bundle extras = sbn.getNotification().extras;
                String currentFp = extras.getString(GroupSummaryData.SUMMARIZING_FP);
                if (currentFp == null) return;
                if (!batch.versionFingerprint.equals(currentFp) && inFlight.containsKey(batch.id)) return;
                extras.remove(GroupSummaryData.SUMMARIZING_FP);
                PriorityNotification.notifyUpdated(listeners, notifyPosted, record, sbn);
            } catch (Exception e) {
                DiagnosticLog.w(TAG, "Failed to clear summarizing state", e);
            }
        }
    }

    private static final class Entry {
        final Object record;
        final StatusBarNotification sbn;
        final boolean eligible;
        final String title;
        final String text;
        final String channelId;
        final long when;
        String groupKey;
        int flags;
        boolean visible, priority, prioritySummary, priorityGrouped, promotion;
        String fingerprint;
        String classificationToken;

        final Delivery delivery;

        Entry(Object record, StatusBarNotification sbn, boolean eligible, String title, String text,
                String fingerprint, Delivery delivery) {
            this.delivery = delivery;
            this.record = record;
            this.sbn = sbn;
            this.eligible = eligible;
            this.title = title;
            this.text = text;
            this.fingerprint = fingerprint;
            this.channelId = sbn.getNotification().getChannelId();
            this.when = sbn.getNotification().when;
        }

        void captureGrouping(boolean visible) {
            this.visible = visible;
            groupKey = sbn.getGroupKey();
            flags = sbn.getNotification().flags;
            priority = PriorityNotification.isMarked(sbn);
            prioritySummary = PriorityNotification.isGroupSummary(sbn);
            priorityGrouped = PriorityNotification.isGrouped(sbn);
            promotion = PromotionNotification.isMarked(sbn);
        }

        void prepareFingerprint() {
            if (classificationToken != null) return;
            if (fingerprint == null) fingerprint = GroupSummaryData.itemFingerprint(sbn.getKey(), title, text);
            // Inference-only token. fingerprint itself is still the original DND identity.
            classificationToken = delivery.prompts.itemToken(sbn.getKey(), fingerprint);
        }
    }

    private final class Batch {
        final String id;
        final Entry summary;
        final List<Entry> children;
        final List<Entry> requested;
        final List<Entry> toClassify;
        final String fingerprint;
        final String versionFingerprint;
        final boolean priorityGroup;
        final NativeSummaryScope scope;
        final PromptVersion started;

        Batch(String id, Entry summary, List<Entry> children, boolean classifyEnabled) {
            this(id, summary, children, children, classifyEnabled);
        }

        Batch(String id, Entry summary, List<Entry> children, List<Entry> displayChildren,
                boolean classifyEnabled) {
            this.id = id;
            this.summary = summary;
            this.children = new ArrayList<>(children);
            scope = summaryScope;
            started = promptVersion;
            priorityGroup = summary != null && summary.prioritySummary;
            // Private scheduling fingerprint. The renderer below still uses only the
            // original membership/postTime projection, including its FGS exception.
            String members = groupFingerprint(children);
            fingerprint = summary == null ? members : summary.delivery.prompts.groupToken(members);
            versionFingerprint = groupVersionFingerprint(displayChildren, summary != null && !priorityGroup);
            if (children.size() == 1) {
                requested = this.children;
            } else {
                ArrayList<Entry> sorted = new ArrayList<>(children);
                sorted.sort(REQUEST_ORDER);
                requested = new ArrayList<>(sorted.subList(
                        Math.max(0, sorted.size() - GroupSummaryData.MAX_ITEMS), sorted.size()));
            }
            toClassify = unclassifiedItems(requested, classifyEnabled, priorityGroup);
        }
    }

    private static final class CachedGroup {
        final String fingerprint;
        final String summary;
        final PromptVersion produced;
        boolean pendingPresentation = true;

        CachedGroup(String fingerprint, String summary, PromptVersion produced) {
            this.fingerprint = fingerprint;
            this.summary = summary;
            this.produced = produced;
        }
    }

    private record PriorityDecision(String fingerprint, String channelId, boolean important, boolean promotion) {
        boolean matches(String currentFingerprint, String currentChannel) {
            return java.util.Objects.equals(channelId, currentChannel) && fingerprint.equals(currentFingerprint);
        }
    }
}
