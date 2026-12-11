package io.github.internetbugs.localainotif;

import android.graphics.Matrix;
import android.graphics.RectF;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;

/** Geometry shared by the stock keyguard count and the Reduce Interruptions label. */
final class LockIslandPlacement {
    final RectF bounds = new RectF();
    private final Matrix matrix = new Matrix();
    private final float[] vector = new float[2];
    private View liftedRow;
    private float nativeY;
    private float appliedY;

    void map(View source, ViewGroup host, float left, float top, float right, float bottom) {
        matrix.reset();
        source.transformMatrixToGlobal(matrix);
        host.transformMatrixToLocal(matrix);
        bounds.set(left, top, right, bottom);
        matrix.mapRect(bounds);
        bounds.offset(host.getScrollX(), host.getScrollY());
    }

    private static boolean isIsland(View view) {
        return TextUtils.equals("锁屏超级岛", view.getContentDescription())
                && view.isShown() && view.getAlpha() > 0f && view.getTransitionAlpha() > 0f
                && view.getWidth() > 1 && view.getHeight() > 1;
    }

    static boolean hasIsland(View host) {
        if (!(host.getRootView() instanceof ViewGroup root)) return false;
        for (int i = 0; i < root.getChildCount(); i++) {
            if (isIsland(root.getChildAt(i))) return true;
        }
        return false;
    }

    float safeTop(ViewGroup host, float left, float right, float y, float height) {
        if (!(host.getRootView() instanceof ViewGroup root)) return y;
        // Primary and secondary islands are direct window children. Recheck earlier siblings
        // if moving above one island puts the row into another.
        float previous;
        do {
            previous = y;
            for (int i = 0; i < root.getChildCount(); i++) {
                View island = root.getChildAt(i);
                if (!isIsland(island)) continue;
                // HyperMusicCover moves this root child with setAnimationMatrix in AOD.
                // transformMatrixToGlobal includes its ordinary transform only. Compose the
                // two in the same order as Android's renderer: slot * animation * view.
                matrix.reset();
                root.transformMatrixToGlobal(matrix);
                matrix.preTranslate(island.getLeft() - root.getScrollX(),
                        island.getTop() - root.getScrollY());
                Matrix animation = island.getAnimationMatrix();
                if (animation != null) matrix.preConcat(animation);
                matrix.preConcat(island.getMatrix());
                host.transformMatrixToLocal(matrix);
                bounds.set(0f, 0f, island.getWidth(), island.getHeight());
                matrix.mapRect(bounds);
                bounds.offset(host.getScrollX(), host.getScrollY());
                if (left < bounds.right && right > bounds.left && !bounds.isEmpty()
                        && y < bounds.bottom && y + height > bounds.top) {
                    y = bounds.top - 4f * host.getResources().getDisplayMetrics().density - height;
                }
            }
        } while (y < previous);
        return y;
    }

    private float mapDeltaY(View from, View to, float dy) {
        matrix.reset();
        from.transformMatrixToGlobal(matrix);
        to.transformMatrixToLocal(matrix);
        vector[0] = 0f;
        vector[1] = dy;
        matrix.mapVectors(vector);
        return vector[1];
    }

    void mapNativeRow(View row, ViewGroup host) {
        if (row != liftedRow || row.getTranslationY() != appliedY) clearLift();
        map(row, host, 0f, 0f, row.getWidth(), row.getHeight());
        // Test the original seat even while the count is already above the island.
        if (row == liftedRow && row.getParent() instanceof View parent) {
            bounds.offset(0f, mapDeltaY(parent, host, nativeY - appliedY));
        }
    }

    void lift(View row, ViewGroup host, float dy) {
        if (dy == 0f || !(row.getParent() instanceof View parent)) {
            clearLift();
            return;
        }
        if (liftedRow != row) nativeY = row.getTranslationY();
        liftedRow = row;
        appliedY = nativeY + mapDeltaY(host, parent, dy);
        if (row.getTranslationY() != appliedY) row.setTranslationY(appliedY);
    }

    void clearLift() {
        // If SystemUI has since moved the row, preserve its new position.
        if (liftedRow != null && liftedRow.getTranslationY() == appliedY) {
            liftedRow.setTranslationY(nativeY);
        }
        liftedRow = null;
    }
}
