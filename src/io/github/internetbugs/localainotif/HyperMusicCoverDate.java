package io.github.internetbugs.localainotif;

import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.IdentityHashMap;
import java.util.Map;

import io.github.libxposed.api.XposedInterface.HookHandle;

/** Tracks HyperMusicCover's keyguard island lifecycle and coordinates its date moon. */
final class HyperMusicCoverDate {
    private static final String ZEN_MODE = "zen_mode";
    private static final Uri ZEN = Settings.Global.getUriFor(ZEN_MODE);
    private static volatile BroadcastReceiver islandScreenReceiver;
    private static volatile WeakReference<View> existingIsland = new WeakReference<>(null);
    private final ModuleMain module;
    private final HookHandle registerHook;
    private final HookHandle unregisterHook;
    private final ThreadLocal<ContentResolver> dateRead = new ThreadLocal<>();
    private record Registration(ContentResolver resolver, ContentObserver observer) {}
    private final Map<ContentObserver, Registration> registering = new IdentityHashMap<>();
    private volatile Registration registration;
    private boolean enabled;
    private boolean stopped;
    private HookHandle onChangeHook;
    private HookHandle readHook;

    // The date extension can register once, before the first user unlock. Until the
    // startup setting is known, only remember successful registrations and removals.
    HyperMusicCoverDate(ModuleMain module) throws ReflectiveOperationException {
        this.module = module;
        Method register = ContentResolver.class.getMethod("registerContentObserver",
                Uri.class, boolean.class, ContentObserver.class);
        Method unregister = ContentResolver.class.getMethod("unregisterContentObserver", ContentObserver.class);
        unregisterHook = module.hook(unregister).intercept(chain -> {
            Object result = chain.proceed();
            if (chain.getArg(0) instanceof ContentObserver observer) forget(observer);
            return result;
        });
        try {
            registerHook = module.hook(register).intercept(chain -> {
                if (!ZEN.equals(chain.getArg(0)) || !(chain.getArg(2) instanceof ContentObserver observer)
                        || !isMusicCoverObject(observer)) return chain.proceed();
                // Unregister can run before the registration hook returns, including
                // from another hook. Keep the resolver call outside our monitor.
                Registration candidate = new Registration((ContentResolver) chain.getThisObject(), observer);
                synchronized (this) {
                    if (!stopped) registering.put(observer, candidate);
                }
                boolean success = false;
                try {
                    Object result = chain.proceed();
                    success = true;
                    return result;
                } finally {
                    finishRegistration(candidate, success);
                }
            });
        } catch (RuntimeException | LinkageError error) {
            unhook(unregisterHook);
            throw error;
        }
    }

    private synchronized void finishRegistration(Registration candidate, boolean success) {
        if (registering.get(candidate.observer()) != candidate) return;
        registering.remove(candidate.observer());
        if (!success || (registration != null && registration.observer() == candidate.observer()
                && registration.resolver() == candidate.resolver())) return;
        unbind();
        registration = candidate;
        if (enabled) bind(candidate);
    }

    private synchronized void forget(ContentObserver observer) {
        registering.remove(observer);
        if (registration != null && registration.observer() == observer) unbind();
    }

    synchronized void stopCapture() {
        if (enabled || stopped) return;
        stopped = true;
        registering.clear();
        registration = null;
        unhook(registerHook);
        unhook(unregisterHook);
    }

    synchronized void enable() throws ReflectiveOperationException {
        if (enabled || stopped) return;
        enabled = true;
        if (registration != null) bind(registration);
        Method watch = ContextWrapper.class.getMethod("registerReceiver", BroadcastReceiver.class, IntentFilter.class);
        Method unwatch = ContextWrapper.class.getMethod("unregisterReceiver", BroadcastReceiver.class);
        Handler main = new Handler(Looper.getMainLooper());
        module.hook(watch).intercept(chain -> {
            Object result = chain.proceed();
            // LockIslands registers this single-action receiver on the SystemUI Application.
            if (chain.getArg(1) instanceof IntentFilter filter && filter.countActions() == 1
                    && filter.hasAction(Intent.ACTION_SCREEN_OFF) && chain.getArg(0) instanceof BroadcastReceiver receiver
                    && receiver != islandScreenReceiver && isMusicCoverObject(receiver)) {
                islandScreenReceiver = receiver;
                existingIsland.clear();
                main.post(SystemUiPrioritySection::requestListInvalidation);
            }
            return result;
        });
        module.hook(unwatch).intercept(chain -> {
            Object result = chain.proceed();
            if (islandScreenReceiver != null && chain.getArg(0) == islandScreenReceiver) {
                islandScreenReceiver = null;
                main.post(SystemUiPrioritySection::requestListInvalidation);
            }
            return result;
        });
    }

    static boolean isModuleLoaded() {
        if (islandScreenReceiver != null) return true;
        View island = existingIsland.get();
        return island != null && island.isAttachedToWindow();
    }

    // On a cold boot the island receiver can be registered before settings become
    // accessible. Recognize the same root child used for placement, even while hidden.
    static boolean hasIsland(View row) {
        if (isModuleLoaded()) return true;
        if (!row.isAttachedToWindow() || !(row.getRootView() instanceof ViewGroup root)) return false;
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (TextUtils.equals("锁屏超级岛", child.getContentDescription()) && isMusicCoverObject(child)) {
                existingIsland = new WeakReference<>(child);
                row.post(SystemUiPrioritySection::requestListInvalidation);
                return true;
            }
        }
        return false;
    }

    private static boolean isMusicCoverObject(Object callback) {
        ClassLoader loader = callback.getClass().getClassLoader();
        if (loader == null) return false;
        try {
            // Upstream keeps its LSPosed entry point across release builds and hot reloads.
            return Class.forName("com.os4.musiccover.Main", false, loader).getClassLoader() == loader;
        } catch (ClassNotFoundException | RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    private void bind(Registration current) {
        try {
            Method changed = current.observer().getClass().getDeclaredMethod("onChange", boolean.class);
            Method getInt = Settings.Global.class.getMethod("getInt", ContentResolver.class, String.class, int.class);
            readHook = module.hook(getInt).intercept(chain -> {
                if (ZEN_MODE.equals(chain.getArg(1)) && chain.getArg(0) == dateRead.get()
                        && chain.getArg(0) != null) {
                    dateRead.remove();
                    return 0;
                }
                return chain.proceed();
            });
            onChangeHook = module.hook(changed).intercept(chain -> {
                if (registration != current || chain.getThisObject() != current.observer()
                        || !SystemUiReduceInterruptions.lockPillShowing()) {
                    return chain.proceed();
                }
                // The date callback reads zen_mode synchronously, then updates its existing artwork.
                dateRead.set(current.resolver());
                try {
                    return chain.proceed();
                } finally {
                    dateRead.remove();
                }
            });
            refresh();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            unbind();
            DiagnosticLog.w("LocalAiNotif", "Could not synchronize HyperMusicCover's keyguard date", e);
        }
    }

    private void unbind() {
        registration = null;
        unhook(onChangeHook);
        unhook(readHook);
        onChangeHook = null;
        readHook = null;
    }

    private static void unhook(HookHandle handle) {
        if (handle == null) return;
        try {
            handle.unhook();
        } catch (RuntimeException | LinkageError error) {
            DiagnosticLog.w("LocalAiNotif", "Could not remove a lockscreen date hook", error);
        }
    }

    synchronized void refresh() {
        if (onChangeHook != null && registration != null) registration.observer().dispatchChange(false, ZEN);
    }
}
