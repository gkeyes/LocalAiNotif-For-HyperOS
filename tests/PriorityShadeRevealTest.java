package io.github.internetbugs.localainotif;

import io.github.internetbugs.localainotif.PriorityShadeRevealAnimator.RevealStateMachine;
import io.github.internetbugs.localainotif.PriorityShadeRevealAnimator.RevealStateMachine.Phase;

/** Host JVM tests for the ordinary rows below the priority section. */
public final class PriorityShadeRevealTest {
    public static void main(String[] args) {
        missingCallbacks();
        slowDragAndRelease();
        cancelledDrag();
        normalOpening();
        bypassAndReset();
        System.out.println("Priority shade reveal tests passed");
    }

    private static RevealStateMachine open() {
        RevealStateMachine m = new RevealStateMachine();
        m.setEnvironment(true, true, true);
        m.setRowCount(4);
        m.onVisibleChanged(true, 100);
        return m;
    }

    private static void missingCallbacks() {
        RevealStateMachine m = open();
        check(m.needsHiddenTimeout(), "visible without appearance");
        // Xiaomi 18, HyperOS 4.0.6.0, #19. No appearance callback between visible and height.
        m.onExpandHeightChanged(200, 200, false, false, 110);
        check(m.hasAppeared() && m.phase() == Phase.SETTLED && !m.shouldApplyLayeredEntry()
                && !m.needsHiddenTimeout(), "immediate release on Control Center handoff");
        m.onAppearanceChanged(true, true, 950);
        check(m.phase() == Phase.SETTLED, "late appearance must not hide rows again");

        m = open();
        m.onExpandHeightChanged(200, 200, false, true, 103);
        check(!m.hasAppeared() && m.needsHiddenTimeout(), "animated height alone is inconclusive");
        m.onExpandHeightChanged(0, 0, false, false, 105);
        m.onExpandHeightChanged(190, 200, false, false, 110);
        check(m.needsHiddenTimeout(), "unconfirmed height must not count as fully open");
        m.onExpandHeightChanged(200, 200, true, false, 120);
        check(m.phase() == Phase.DRAGGING_HIDDEN && !m.needsHiddenTimeout(), "still tracking");

        m = open();
        m.onAppearanceChanged(true, true, 120);
        check(m.needsHiddenTimeout(), "animated appearance without height or finish");
        m.onExpandHeightChanged(230, 200, true, true, 130);
        check(!m.needsHiddenTimeout(), "protect an active drag");
        m.onStackTouchDown();
        check(m.needsHiddenTimeout(), "new list touch after a lost drag end");
    }

    private static void slowDragAndRelease() {
        RevealStateMachine m = open();
        m.onExpandHeightChanged(50, 200, true, true, 110);
        m.onAppearanceChanged(true, true, 150);
        check(!m.needsHiddenTimeout() && m.rowAlpha(0, 5000) == 0f, "hold below threshold");
        m.onExpandFinish(5000);
        check(!m.needsHiddenTimeout() && m.phase() == Phase.REVEALING, "normal release");
        check(m.rowAlpha(0, 5020) > 0 && m.rowAlpha(1, 5020) == 0, "preserve row stagger");

        m = open();
        m.onExpandHeightChanged(60, 200, true, true, 110);
        m.onExpandFinish(6000);
        check(m.needsHiddenTimeout(), "release with missing appearance");
    }

    private static void cancelledDrag() {
        RevealStateMachine m = open();
        m.onAppearanceChanged(true, true, 120);
        m.onExpandHeightChanged(390, 200, true, true, 130);
        m.onAppearanceChanged(false, true, 140);
        m.onExpandHeightChanged(200, 200, false, false, 145);
        m.onExpandHeightChanged(0, 200, false, true, 150);
        m.onExpandFinish(160);
        check(!m.needsHiddenTimeout() && m.rowAlpha(0, 1500) == 0, "no flash on abort");
        m.onVisibleChanged(false, 1600);
        check(!m.shouldApplyLayeredEntry(), "closed");
        m.onVisibleChanged(true, 1700);
        check(m.needsHiddenTimeout(), "fresh opening after abort");
    }

    private static void normalOpening() {
        RevealStateMachine m = open();
        m.onAppearanceChanged(true, false, 101);
        check(!m.needsHiddenTimeout() && !m.shouldApplyLayeredEntry(), "Control Center");
        m = open();
        m.onAppearanceChanged(true, true, 120);
        m.onExpandHeightChanged(390, 200, true, true, 130);
        check(!m.needsHiddenTimeout() && m.phase() == Phase.WAITING_LEAD, "lead delay");
        check(m.tick(199) && m.phase() == Phase.WAITING_LEAD, "preserve 80ms lead");
        check(m.tick(200) && m.phase() == Phase.REVEALING && !m.needsHiddenTimeout(), "reveal");
        check(m.tick(484) && !m.tick(485) && !m.shouldApplyLayeredEntry(), "last row settled");
    }

    private static void bypassAndReset() {
        for (int i = 0; i < 3; i++) {
            RevealStateMachine m = open();
            m.setEnvironment(i != 0, i != 1, i != 2);
            check(!m.needsHiddenTimeout() && !m.shouldApplyLayeredEntry(), "bypass " + i);
        }
        RevealStateMachine m = open();
        m.onVisibleChanged(false, 101);
        check(!m.needsHiddenTimeout(), "closed before timeout");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
