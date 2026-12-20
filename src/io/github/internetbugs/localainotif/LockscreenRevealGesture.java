package io.github.internetbugs.localainotif;

import android.graphics.Rect;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.WeakHashMap;

import static io.github.internetbugs.localainotif.SystemUiPrioritySection.requireField;
import static io.github.internetbugs.localainotif.SystemUiPrioritySection.requireMethod;
import static io.github.libxposed.api.XposedInterface.PRIORITY_HIGHEST;
import static io.github.libxposed.api.XposedInterface.PRIORITY_LOWEST;

/** Owns the first upward touch on the keyguard while Reduce Interruptions has hidden rows. */
final class LockscreenRevealGesture {
    private static final String SHADE = "com.android.systemui.shade.";
    private static final int STATUS_BAR_KEYGUARD = 1;

    private final Field eventHandler;
    private final Field eventController;
    private final Field windowController;
    private final Field currentState;
    private final Field statusBarState;
    private final Field keyguardShowing;
    private final Field occlusionTransition;
    private final Field surfaces;
    private final Field keyguardManager;
    private final Method bouncerShowingOrPending;
    private final Field[] excludedStates;
    private final WeakHashMap<View, Swipe> swipes = new WeakHashMap<>();
    private final WeakHashMap<View, Boolean> islandTouches = new WeakHashMap<>();
    private final Rect cardBounds = new Rect();
    private final LockIslandPlacement islands = new LockIslandPlacement();
    private int stackId = View.NO_ID;

    LockscreenRevealGesture(ModuleMain module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> window = loader.loadClass(SHADE + "NotificationShadeWindowView");
        eventHandler = requireField(window, "mInteractionEventHandler");
        eventController = requireField(eventHandler.getType(), "this$0");
        Class<?> controller = eventController.getType();
        windowController = requireField(controller, "mNotificationShadeWindowController");
        occlusionTransition = requireField(controller, "mIsOcclusionTransitionRunning");
        surfaces = requireField(controller, "mService");
        Class<?> centralSurfaces = loader.loadClass("com.android.systemui.statusbar.phone.CentralSurfacesImpl");
        keyguardManager = requireField(centralSurfaces, "mStatusBarKeyguardViewManager");
        bouncerShowingOrPending = requireMethod(keyguardManager.getType(), "primaryBouncerIsOrWillBeShowing");
        currentState = requireField(loader.loadClass(SHADE + "NotificationShadeWindowControllerImpl"), "mCurrentState");
        Class<?> state = currentState.getType();
        statusBarState = requireField(state, "statusBarState");
        keyguardShowing = requireField(state, "keyguardShowing");
        String[] exclusions = {"keyguardOccluded", "bouncerShowing", "keyguardGoingAway", "keyguardFadingAway",
                "dozing", "dreaming", "qsExpanded", "controlCenterExpanded", "remoteInputActive"};
        excludedStates = new Field[exclusions.length];
        for (int i = 0; i < exclusions.length; i++) excludedStates[i] = requireField(state, exclusions[i]);

        Method dispatch = requireMethod(window, "dispatchTouchEvent", MotionEvent.class);
        // HyperMusicCover's LockTaps hook consumes island DOWN at default priority. Run this
        // pass first so the overlay is gone before either root hit-testing or LockTaps sees it.
        module.hook(dispatch).setPriority(PRIORITY_HIGHEST).intercept(chain -> {
            View root = (View) chain.getThisObject();
            MotionEvent event = (MotionEvent) chain.getArg(0);
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) trackIslandTouch(root, event);
            boolean handled = (boolean) chain.proceed();
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                trackIslandTouch(root, event);
            }
            return handled;
        });
        // Keep notification reveal at the old priority: native gestures and LockTaps get first
        // chance everywhere except the dedicated island pass above.
        module.hook(dispatch).setPriority(PRIORITY_LOWEST).intercept(chain -> {
            View root = (View) chain.getThisObject();
            MotionEvent event = (MotionEvent) chain.getArg(0);
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                boolean onIsland = islandTouches.containsKey(root);
                swipes.remove(root);
                if (event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) && canReveal(root)
                        && !onInteractiveSurface(root, event, onIsland)) {
                    swipes.put(root, new Swipe(root, event));
                }
                boolean handled = (boolean) chain.proceed();
                if (!handled) {
                    swipes.remove(root);
                    clearIslandTouch(root);
                }
                return handled;
            }
            Swipe swipe = swipes.get(root);
            if (swipe == null) return chain.proceed();
            if (swipe.downTime != event.getDownTime()) {
                // An outer hook may have consumed the previous UP and the next DOWN.
                swipes.remove(root);
                return chain.proceed();
            }
            boolean ended = action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP;
            if (ended) swipes.remove(root);
            if (swipe.claimed) return true;
            if (action != MotionEvent.ACTION_MOVE && action != MotionEvent.ACTION_UP) {
                swipes.remove(root);
                return chain.proceed();
            }
            float up = swipe.downY - event.getY();
            float across = Math.abs(event.getX() - swipe.downX);
            if (Math.max(Math.abs(up), across) <= swipe.slop) return chain.proceed();
            if (up <= across || !canReveal(root)) {
                swipes.remove(root);
                return chain.proceed();
            }

            // Finish the stream already sent into SystemUI before publishing the revealed list.
            // Deliver CANCEL at the down point so it carries no upward travel into the unlock recognizer.
            swipe.claimed = true;
            MotionEvent cancel = MotionEvent.obtainNoHistory(event);
            try {
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                cancel.setLocation(swipe.downX, swipe.downY);
                chain.proceed(new Object[]{cancel});
            } finally {
                cancel.recycle();
            }
            SystemUiReduceInterruptions.requestLockReveal();
            return true;
        });
    }

    boolean onInteractiveSurface(View root, MotionEvent down) {
        boolean onIsland = root instanceof ViewGroup group
                && islands.containsIsland(group, down.getX(), down.getY());
        return onInteractiveSurface(root, down, onIsland);
    }

    private boolean onInteractiveSurface(View root, MotionEvent down, boolean onIsland) {
        // The island's upward drag expands/morphs HyperMusicCover itself. Arming the
        // notification reveal here would cancel that stream before LockTaps can use it.
        return onMediaHeader(root, down) || onIsland;
    }

    /** Tracks the real island stream so our label cannot cover or intercept its drag. */
    boolean trackIslandTouch(View root, MotionEvent event) {
        if (!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) return false;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            boolean hit = root instanceof ViewGroup group
                    && islands.containsIsland(group, event.getX(), event.getY());
            if (hit && SystemUiReduceInterruptions.lockPillShowing()) {
                islandTouches.put(root, Boolean.TRUE);
                SystemUiReduceInterruptions.setLockIslandTouchActive(true);
            } else {
                clearIslandTouch(root);
            }
            return hit;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            clearIslandTouch(root);
        }
        return false;
    }

    private void clearIslandTouch(View root) {
        if (islandTouches.remove(root) != null) {
            SystemUiReduceInterruptions.setLockIslandTouchActive(false);
        }
    }

    private boolean onMediaHeader(View root, MotionEvent down) {
        if (stackId == View.NO_ID) {
            stackId = root.getResources().getIdentifier("notification_stack_scroller", "id", "com.android.systemui");
        }
        if (stackId == 0) return false;
        // The live native header is a stack child. Looking up mi_media_controls at the
        // window instead can hit the status-bar island's copy of the card contents.
        View stack = root.findViewById(stackId);
        if (!(stack instanceof ViewGroup rows) || !rows.isShown() || rows.getAlpha() <= 0f) return false;
        for (int i = 0; i < rows.getChildCount(); i++) {
            View row = rows.getChildAt(i);
            if (row.getVisibility() == View.VISIBLE && row.getAlpha() > 0f
                    && row.getClass().getName().endsWith(".MiuiMediaHeaderView")
                    && row.getGlobalVisibleRect(cardBounds)) {
                // getGlobalVisibleRect uses the shade window's root coordinates.
                return cardBounds.contains((int) down.getX(), (int) down.getY());
            }
        }
        return false;
    }

    private boolean canReveal(View root) {
        if (!SystemUiReduceInterruptions.lockQuietHiddenActive() || SystemUiReduceInterruptions.lockQuietCount() <= 0) {
            return false;
        }
        try {
            return isKeyguardSurface(root);
        } catch (ReflectiveOperationException e) {
            DiagnosticLog.w("LocalAiNotif", "Could not read lockscreen gesture state", e);
            return false;
        }
    }

    private boolean isKeyguardSurface(View root) throws ReflectiveOperationException {
        Object handler = eventHandler.get(root);
        if (handler == null) return false;
        Object controller = eventController.get(handler);
        if (occlusionTransition.getBoolean(controller)) return false;
        Object window = windowController.get(controller);
        if (!currentState.getDeclaringClass().isInstance(window)) return false;
        Object state = currentState.get(window);
        if (state == null || statusBarState.getInt(state) != STATUS_BAR_KEYGUARD || !keyguardShowing.getBoolean(state)) {
            return false;
        }
        for (Field excluded : excludedStates) if (excluded.getBoolean(state)) return false;
        Object centralSurfaces = surfaces.get(controller);
        if (!keyguardManager.getDeclaringClass().isInstance(centralSurfaces)) return false;
        Object manager = keyguardManager.get(centralSurfaces);
        return manager != null && !(boolean) bouncerShowingOrPending.invoke(manager);
    }

    private static final class Swipe {
        final long downTime;
        final float downX;
        final float downY;
        final int slop;
        boolean claimed;

        Swipe(View root, MotionEvent down) {
            downTime = down.getDownTime();
            downX = down.getX();
            downY = down.getY();
            slop = ViewConfiguration.get(root.getContext()).getScaledTouchSlop();
        }
    }
}
