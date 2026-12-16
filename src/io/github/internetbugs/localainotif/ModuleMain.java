package io.github.internetbugs.localainotif;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Message;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedModule;

public final class ModuleMain extends XposedModule {
    private static final String TAG = "LocalAiNotif";
    private static volatile Object sHyperNotifService;
    private static volatile Object sNotificationService;
    private static volatile NotificationSummaries sSummaries;
    private static volatile Set<String> sNativeSummaryApps = Set.of();

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        DiagnosticLog.initProcess(param.getProcessName());
        DiagnosticLog.xposed(this, Log.INFO, TAG, "Loaded in process: " + param.getProcessName()
                + " (isSystemServer=" + param.isSystemServer() + ")");
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        hookSystemServer(param.getClassLoader());
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        if (!param.isFirstPackage()) return;
        String pkg = param.getPackageName();
        if ("com.miui.notification".equals(pkg)) {
            hookMiuiNotification(param.getDefaultClassLoader());
        } else if ("com.android.systemui".equals(pkg)) {
            SystemUiGroupText.install(this, param.getDefaultClassLoader());
            SystemUiNotificationRecap.install(this, param.getDefaultClassLoader());
            SystemUiPrioritySection.install(this, param.getDefaultClassLoader());
            SystemUiPromotions.install(this, param.getDefaultClassLoader());
            SystemUiReduceInterruptions.install(this, param.getDefaultClassLoader());
            SystemUiReduceIsland.install(this, param.getDefaultClassLoader());
        } else if ("com.android.settings".equals(pkg)) {
            hookSettings(param.getDefaultClassLoader());
            SettingsEntryHook.install(this, param.getDefaultClassLoader());
        } else if ("io.github.internetbugs.localainotif".equals(pkg)) {
            hookSelfStatus(param.getDefaultClassLoader());
        } else if (MiMoProtocol.AI_SERVICE_PACKAGE.equals(pkg)) {
            MiMoWorker.install(param.getDefaultClassLoader());
        }
    }

    private void hookSelfStatus(ClassLoader cl) {
        try {
            Class<?> statusClass = cl.loadClass("io.github.internetbugs.localainotif.ModuleStatus");
            Method mark = statusClass.getDeclaredMethod(
                    "markActivated", String.class, String.class, int.class);
            mark.setAccessible(true);
            mark.invoke(null, getFrameworkName(), getFrameworkVersion(), getApiVersion());
            DiagnosticLog.xposed(this, Log.INFO, TAG, "Marked module self-status active ("
                    + getFrameworkName() + " " + getFrameworkVersion()
                    + ", API " + getApiVersion() + ")");
        } catch (Throwable t) {
            DiagnosticLog.xposed(this, Log.ERROR, TAG, "Failed to mark module self-status", t);
        }
    }

    private void hookMiuiNotification(ClassLoader cl) {
        try {
            Class<?> sysUtilsClass = cl.loadClass("miui.notification.common.util.SystemUtils");

            // getModelStatus("llmtask", context) -> TRUE: 设置页开关点亮,不被重置;
            // Account state is never intercepted: the ROM decides whether the user is signed in.
            // checkAndDownloadModel(...) -> null: 禁走小米云端下载。
            Method getModelStatus = sysUtilsClass.getDeclaredMethod("getModelStatus", String.class, Context.class);
            hook(getModelStatus).intercept(chain -> {
                DiagnosticLog.installDumpReceiverOnce((Context) chain.getArg(1), "com.miui.notification");
                return Boolean.TRUE;
            });

            Method checkAndDownloadModel = sysUtilsClass.getDeclaredMethod(
                    "checkAndDownloadModel",
                    String.class, String.class, String.class, int.class, boolean.class, Context.class);
            hook(checkAndDownloadModel).intercept(chain -> null);

            // isAiNotificationSettingOn(context) -> true: 模块不落盘 ai_notification_setting,
            // 运行时把小米的端侧总结开关虚构成开启;停用/卸载模块后系统设置保持原值。
            Method isAiNotificationSettingOn =
                    sysUtilsClass.getDeclaredMethod("isAiNotificationSettingOn", Context.class);
            hook(isAiNotificationSettingOn).intercept(chain -> {
                DiagnosticLog.installDumpReceiverOnce((Context) chain.getArg(0), "com.miui.notification");
                return Boolean.TRUE;
            });

            // updateAiNotificationSetting(context, value) -> 不落盘: 设置页开关、账号登录
            // 与模型下载回调都不再写系统设置,真实值保持用户原本状态。
            Method updateAiNotificationSetting =
                    sysUtilsClass.getDeclaredMethod("updateAiNotificationSetting", Context.class, int.class);
            hook(updateAiNotificationSetting).intercept(chain -> null);

            DiagnosticLog.xposed(this, Log.INFO, TAG, "Hooked com.miui.notification SystemUtils");
        } catch (Throwable t) {
            DiagnosticLog.xposed(this, Log.ERROR, TAG, "Failed to hook com.miui.notification", t);
        }
    }
    private void hookSettings(ClassLoader cl) {
        try {
            Class<?> notifSettingsClass = cl.loadClass("com.android.settings.NotificationStatusBarSettings");
            Method getAiPreSettings = notifSettingsClass.getDeclaredMethod("getAIPreSettings");
            hook(getAiPreSettings).intercept(chain -> Boolean.TRUE);
            DiagnosticLog.xposed(this, Log.INFO, TAG, "Hooked com.android.settings NotificationStatusBarSettings.getAIPreSettings");
        } catch (Throwable t) {
            DiagnosticLog.xposed(this, Log.ERROR, TAG, "Failed to hook com.android.settings", t);
        }
    }

    private void hookSystemServer(ClassLoader cl) {
        try {
            Class<?> hyper = cl.loadClass("com.android.server.notification.HyperNotificationManagerService");
            Class<?> nms = cl.loadClass("com.android.server.notification.NotificationManagerService");
            Class<?> record = cl.loadClass("com.android.server.notification.NotificationRecord");
            Class<?> impl = cl.loadClass("com.android.server.notification.NotificationManagerServiceImpl");
            Class<?> listeners = cl.loadClass("com.android.server.notification.NotificationManagerService$NotificationListeners");

            hook(findMethod(hyper, "isHighPowerDevices")).intercept(chain -> Boolean.TRUE);
            // 不改 Settings 的 ai_notification_setting: 运行时改写 mNotificationEnabled 即可,
            // 模块停用/卸载后系统设置不留残留。
            hook(findMethod(hyper, "init", Context.class)).intercept(chain -> {
                Object result = chain.proceed();
                sHyperNotifService = chain.getThisObject();
                Field enabled = findField(hyper, "mNotificationEnabled");
                if (enabled != null) enabled.setBoolean(sHyperNotifService, true);
                refreshNativeSummaryApps(hyper);
                DiagnosticLog.installDumpReceiverOnce((Context) chain.getArg(0), "system_server");
                startSummaries(cl);
                return result;
            });
            // Capture the NMS instance once it starts; the controller reads its committed list.
            hook(findMethod(nms, "onStart")).intercept(chain -> {
                Object result = chain.proceed();
                sNotificationService = chain.getThisObject();
                startSummaries(cl);
                return result;
            });
            // The controller reads the committed NMS list, including already summarized children.
            // Keep the native AI queue idle, independently of the module's summary scope.
            hook(findMethod(hyper, "updateNotificationInternal", record, boolean.class)).intercept(chain -> null);
            hook(findMethod(impl, "replaceNotification", record, boolean.class)).intercept(chain -> null);
            for (Method method : listeners.getDeclaredMethods()) {
                if (!method.getName().equals("notifyPostedLocked")
                        && !method.getName().equals("prepareNotifyPostedLocked")
                        && !method.getName().equals("notifyRemovedLocked")
                        && !method.getName().equals("notifyRankingUpdateLocked")) continue;
                method.setAccessible(true);
                boolean posted = (method.getName().equals("notifyPostedLocked")
                        || method.getName().equals("prepareNotifyPostedLocked"))
                        && method.getParameterCount() > 0 && method.getParameterTypes()[0] == record;
                hook(method).intercept(chain -> {
                    Object result = chain.proceed();
                    if (!posted || !PriorityNotification.isPublishing(chain.getArg(0))) refreshSummaries();
                    return result;
                });
            }

            Class<?> receiver = cl.loadClass("com.android.server.notification.HyperNotificationManagerService$1");
            hook(findMethod(receiver, "onReceive", Context.class, Intent.class)).intercept(chain -> {
                String action = ((Intent) chain.getArg(1)).getAction();
                if (Intent.ACTION_SCREEN_OFF.equals(action) || Intent.ACTION_USER_PRESENT.equals(action)
                        || "ai.HyperNotification.alarm.TIMER".equals(action)) {
                    refreshSummaries();
                    return null;
                }
                return chain.proceed();
            });
            Class<?> worker = cl.loadClass("com.android.server.notification.HyperNotificationManagerService$WorkerHandler");
            hook(findMethod(worker, "handleMessage", Message.class)).intercept(chain -> {
                if (((Message) chain.getArg(0)).what == 1) {
                    refreshSummaries();
                    return null;
                }
                return chain.proceed();
            });
            hookNativeSummaryAppsUpdates(hyper);
            DiagnosticLog.xposed(this, Log.INFO, TAG, "Hooked live notification grouping and native summary writeback");
        } catch (Throwable t) {
            DiagnosticLog.xposed(this, Log.ERROR, TAG, "Failed to hook system_server", t);
        }
    }

    static Set<String> nativeSummaryApps() {
        return sNativeSummaryApps;
    }

    private void hookNativeSummaryAppsUpdates(Class<?> hyper) {
        try {
            Method update = findMethod(hyper, "updateCloudData");
            if (update != null) hook(update).intercept(chain -> {
                Object result = chain.proceed();
                refreshNativeSummaryApps(hyper);
                return result;
            });
        } catch (RuntimeException ignored) {
            // Keep the original hooks and the initial ROM list if refresh is unsupported.
        }
    }

    private static void refreshNativeSummaryApps(Class<?> hyper) {
        try {
            // MIUI fills this map with the effective list (its cloud list or the ROM default).
            Field field = findField(hyper, "mAllowAINotificaitonPackagers");
            if (field == null || !(field.get(null) instanceof Map<?, ?> packages)) return;
            Set<String> snapshot = NativeSummaryScope.copyPackages(packages);
            if (!snapshot.equals(sNativeSummaryApps)) {
                sNativeSummaryApps = snapshot;
                refreshSummaries();
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Missing or concurrently changing vendor data must not alter the original behavior.
        }
    }

    private synchronized void startSummaries(ClassLoader cl) {
        if (sSummaries != null || sNotificationService == null || sHyperNotifService == null) return;
        try {
            // NMS.mContext field: "getContext" method is absent from the on-device NMS (dump verified).
            Context context = (Context) findField(sNotificationService.getClass(), "mContext")
                    .get(sNotificationService);
            DiagnosticLog.installDumpReceiverOnce(context, "system_server");
            sSummaries = new NotificationSummaries(this, context, sNotificationService,
                    cl, () -> queryModuleConfig(context));
            DiagnosticLog.xposed(this, Log.INFO, TAG, "Notification summary controller ready");
        } catch (Exception e) {
            DiagnosticLog.xposed(this, Log.ERROR, TAG, "Failed to initialize notification summaries", e);
        }
    }

    private static void refreshSummaries() {
        NotificationSummaries summaries = sSummaries;
        if (summaries != null) summaries.refresh();
    }

    private static final long[] PROVIDER_RETRY_DELAYS_MS = {150L, 450L, 1000L};
    private static final int MAX_PROVIDER_RESTARTS = 2;
    private static final long PROVIDER_RESTART_WAIT_MS = 700L;
    private static final long PROVIDER_INFERENCE_TIMEOUT_MS = 100_000L;
    private static final long PROVIDER_CONTROL_TIMEOUT_MS = 15_000L;
    private static final AtomicInteger sIpcThreadSeq = new AtomicInteger();
    private static final ThreadPoolExecutor PROVIDER_IPC_EXECUTOR = new ThreadPoolExecutor(
            0, 6, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
        Thread t = new Thread(r, "LocalAiNotif-ipc-" + sIpcThreadSeq.incrementAndGet());
        t.setDaemon(true);
        return t;
    });

    private Bundle queryModuleConfig(Context ctx) {
        return callProvider(ctx, "get_config", null);
    }

    private static boolean isInferenceMethod(String method) {
        return "classify".equals(method)
                || "summarize".equals(method)
                || "summarize_group".equals(method)
                || NotificationRecap.METHOD.equals(method);
    }

    private static Bundle callProviderOnceTimed(Context ctx, Uri uri, String method, Bundle input)
            throws Throwable {
        long timeoutMs = isInferenceMethod(method)
                ? PROVIDER_INFERENCE_TIMEOUT_MS
                : PROVIDER_CONTROL_TIMEOUT_MS;
        Future<Bundle> future;
        try {
            future = PROVIDER_IPC_EXECUTOR.submit(
                    () -> ctx.getContentResolver().call(uri, method, null, input));
        } catch (RejectedExecutionException saturated) {
            DiagnosticLog.w(TAG, "Provider IPC pool saturated on '" + method + "'; skipping call");
            return null;
        }
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            future.cancel(true);
            throw new TimeoutException("Provider call '" + method + "' timed out after " + timeoutMs + "ms");
        } catch (ExecutionException exec) {
            throw exec.getCause() != null ? exec.getCause() : exec;
        }
    }

    /**
     * Calls InferenceProvider with bounded IPC timeout, MIUI GreezeManager frozen-binder
     * retry, and automatic recovery when :inference restarts after a wedged accelerator.
     */
    static Bundle callProvider(Context ctx, String method, Bundle input) {
        return callProvider(ctx, method, input, null);
    }

    static Bundle callProvider(Context ctx, String method, Bundle input, BooleanSupplier allowed) {
        if (ctx == null) return null;
        Uri uri = Uri.parse("content://" + Config.AUTHORITY);
        Bundle request = input;
        if (usesStableMiMoRequestId(method)) {
            String supplied = request == null ? null : request.getString(MiMoProtocol.KEY_CLIENT_REQUEST_ID);
            if (!MiMoProtocol.validClientId(supplied)) {
                request = request == null ? new Bundle() : new Bundle(request);
                request.putString(MiMoProtocol.KEY_CLIENT_REQUEST_ID, UUID.randomUUID().toString());
            }
        }
        int restarts = 0;
        for (int attempt = 0; attempt <= PROVIDER_RETRY_DELAYS_MS.length; attempt++) {
            if (allowed != null && !allowed.getAsBoolean()) return null;
            // The first attempt may already have reached a paid service. Retry only locally,
            // keeping the original MiMo id and the revision used to reject a stale reply.
            if ((attempt > 0 || restarts > 0) && request != null && request.containsKey(OnlineApi.POSTED)) {
                request = new Bundle(request);
                request.remove(OnlineApi.POSTED);
            }
            try {
                Bundle reply = callProviderOnceTimed(ctx, uri, method, request);
                if (reply != null) {
                    if (Config.STATUS_RESTARTING.equals(reply.getString("status"))) {
                        if (restarts < MAX_PROVIDER_RESTARTS) {
                            restarts++;
                            DiagnosticLog.w(TAG, "Provider restarting after wedged backend on '" + method
                                    + "' (restart " + restarts + "/" + MAX_PROVIDER_RESTARTS + "); retrying");
                            try {
                                Thread.sleep(PROVIDER_RESTART_WAIT_MS);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                return null;
                            }
                            attempt = -1;
                            continue;
                        }
                        DiagnosticLog.e(TAG, "Provider still restarting after max retries on '" + method + "'");
                        return null;
                    }
                    if (MiMoProtocol.STATUS_RETRY.equals(reply.getString("status"))) return null;
                    return reply;
                }
                if (attempt < PROVIDER_RETRY_DELAYS_MS.length) {
                    DiagnosticLog.w(TAG, "Provider call '" + method + "' returned null (attempt "
                            + (attempt + 1) + ", process may be thawing); retrying");
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            } catch (TimeoutException te) {
                DiagnosticLog.e(TAG, te.getMessage());
                return null;
            } catch (Throwable t) {
                if (attempt >= PROVIDER_RETRY_DELAYS_MS.length) {
                    DiagnosticLog.e(TAG, "Provider call '" + method + "' failed after retries", t);
                    return null;
                }
                DiagnosticLog.w(TAG, "Provider call '" + method + "' threw on attempt "
                        + (attempt + 1) + "; retrying: " + t.getMessage());
            }
            if (attempt < PROVIDER_RETRY_DELAYS_MS.length) {
                try {
                    Thread.sleep(PROVIDER_RETRY_DELAYS_MS[attempt]);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        DiagnosticLog.w(TAG, "Provider call '" + method + "' returned null after all retries");
        return null;
    }

    private static boolean usesStableMiMoRequestId(String method) {
        return "summarize".equals(method) || "summarize_group".equals(method)
                || "classify".equals(method) || NotificationRecap.METHOD.equals(method);
    }

    static Field findField(Class<?> cls, String name) {
        Class<?> curr = cls;
        while (curr != null) {
            try {
                Field f = curr.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException e) {
                curr = curr.getSuperclass();
            }
        }
        return null;
    }

    static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        Class<?> curr = cls;
        while (curr != null) {
            try {
                Method m = curr.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException e) {
                curr = curr.getSuperclass();
            }
        }
        return null;
    }
}
