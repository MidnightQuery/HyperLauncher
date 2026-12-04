package lol.drake.hyperlauncher;

import android.os.IBinder;
import android.util.Log;
import android.view.SurfaceControl;
import android.window.IRemoteTransition;
import android.window.IRemoteTransitionFinishedCallback;
import android.window.TransitionInfo;
import android.window.WindowAnimationState;

import java.lang.reflect.Method;
import java.util.List;

/**
 * A window transition that goes straight to its end state.
 *
 * Used only for swaps the module performs itself: MiuiHome activating its own Launcher, and (when
 * {@code ag_transition=1}) the hand-over to the real default launcher. It is never attached to a
 * Recents transition - Xiaomi's own RecentsAnimation must keep its gesture, which is why the module
 * no longer starts a HOME activity while a Recents transition is being prepared.
 */
final class InstantTransition extends IRemoteTransition.Stub {
    private static final int OPEN = 1, CLOSE = 2, TO_FRONT = 3, TO_BACK = 4;

    private static final int FLAG_IS_WALLPAPER = 1 << 1;

    /** Resolved once from the first info/change seen; later calls are plain invokes. */
    private static Method getChanges, getMode, getLeash, getFlags, release;
    private static Class<?> changeClass;

    @Override
    public void startAnimation(IBinder token, TransitionInfo info, SurfaceControl.Transaction t,
                               IRemoteTransitionFinishedCallback finishCallback) {
        if (Module.DEBUG) Module.trace("RemoteTransition.startAnimation enter");
        if (getChanges == null) {
            try {
                getChanges = info.getClass().getMethod("getChanges");
            } catch (Throwable e) {
                Log.w(Module.TAG, "instant transition: reflect TransitionInfo.getChanges", e);
            }
            // Optional: a missing releaseAllSurfaces only means the surfaces go with the object.
            try {
                release = info.getClass().getMethod("releaseAllSurfaces");
            } catch (Throwable e) {
                release = null;
            }
        }
        try {
            List<?> changes = (List<?>) getChanges.invoke(info);
            int n = changes.size(), at = 0;
            for (Object change : changes) {
                at++;
                if (change.getClass() != changeClass) {
                    changeClass = change.getClass();
                    getMode = changeClass.getMethod("getMode");
                    getLeash = changeClass.getMethod("getLeash");
                    getFlags = changeClass.getMethod("getFlags");
                }
                int mode = (Integer) getMode.invoke(change);
                SurfaceControl leash = (SurfaceControl) getLeash.invoke(change);
                if (leash == null || !leash.isValid()) continue;
                boolean wallpaper = ((Integer) getFlags.invoke(change) & FLAG_IS_WALLPAPER) != 0;
                // Both home screens sit on the wallpaper. Keep it visible so swapping never flashes black.
                if (wallpaper || mode == OPEN || mode == TO_FRONT) {
                    t.setVisibility(leash, true);
                    t.setAlpha(leash, 1f);
                    if (!wallpaper) t.setLayer(leash, 2 * n - at);
                } else if (mode == CLOSE || mode == TO_BACK) {
                    t.setVisibility(leash, false);
                }
            }
        } catch (Throwable e) {
            Log.w(Module.TAG, "instant transition: build transaction", e);
        }
        // Apply whatever we built, then always tell the system this transition is over.
        try {
            t.apply();
        } catch (Throwable e) {
            Log.w(Module.TAG, "instant transition apply", e);
        }
        try {
            finishCallback.onTransitionFinished(null, null);
        } catch (Throwable e) {
            Log.w(Module.TAG, "instant transition finish", e);
        }
        try {
            if (release != null) release.invoke(info);
        } catch (Throwable e) {
            // the surfaces go with the object
        }
        if (Module.DEBUG) Module.trace("RemoteTransition.startAnimation finished");
    }

    @Override
    public void mergeAnimation(IBinder token, TransitionInfo info, SurfaceControl.Transaction t, IBinder mergeTarget,
                               IRemoteTransitionFinishedCallback finishCallback) {
        // Deliberate rejection: this transition already jumped straight to its end state, so adopting a
        // merge would only append frames to an animation that has finished. The caller completes an
        // unhandled merge itself, so our finishCallback is correctly not invoked here - invoking it would
        // claim the merge and leave the merged transition unfinished.
        if (Module.DEBUG) Module.trace("RemoteTransition.mergeAnimation rejected");
    }

    @Override
    public void takeOverAnimation(IBinder token, TransitionInfo info, SurfaceControl.Transaction t,
                                  IRemoteTransitionFinishedCallback finishCallback, WindowAnimationState[] states) {
        // Taking over means this transition now owns the merged one: finish it exactly like startAnimation.
        if (Module.DEBUG) Module.trace("RemoteTransition.takeOverAnimation");
        startAnimation(token, info, t, finishCallback);
    }

    @Override
    public void onTransitionConsumed(IBinder token, boolean aborted) {
        // Nothing was started for this token, so there is nothing to release.
    }
}
