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
 * Swapping between MiuiHome's Launcher and the real default launcher must not slide or flash.
 * The system's own handler still slides the outgoing home screen for a frame even when asked for no
 * animation, so these swaps bring their own transition, which jumps straight to the end and finishes.
 */
final class InstantTransition extends IRemoteTransition.Stub {
    private static final int OPEN = 1, CLOSE = 2, TO_FRONT = 3, TO_BACK = 4;

    private static final int FLAG_IS_WALLPAPER = 1 << 1;

    private static Method getChanges, getMode, getLeash, getFlags, release;

    @Override
    public void startAnimation(IBinder token, TransitionInfo info, SurfaceControl.Transaction t,
                               IRemoteTransitionFinishedCallback finishCallback) {
        try {
            if (getChanges == null) {
                getChanges = info.getClass().getMethod("getChanges");
                release = info.getClass().getMethod("releaseAllSurfaces");
            }
            List<?> changes = (List<?>) getChanges.invoke(info);
            int n = changes.size(), at = 0;
            for (Object change : changes) {
                at++;
                if (getMode == null) {
                    getMode = change.getClass().getMethod("getMode");
                    getLeash = change.getClass().getMethod("getLeash");
                }
                int mode = (Integer) getMode.invoke(change);
                SurfaceControl leash = (SurfaceControl) getLeash.invoke(change);
                if (leash == null || !leash.isValid()) continue;
                if (getFlags == null) getFlags = change.getClass().getMethod("getFlags");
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
            Log.w(Module.TAG, "instant transition", e);
        }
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
    }

    @Override
    public void mergeAnimation(IBinder token, TransitionInfo info, SurfaceControl.Transaction t, IBinder mergeTarget,
                               IRemoteTransitionFinishedCallback finishCallback) {
        // already at its end state; whatever comes next plays by itself
    }

    @Override
    public void takeOverAnimation(IBinder token, TransitionInfo info, SurfaceControl.Transaction t,
                                  IRemoteTransitionFinishedCallback finishCallback, WindowAnimationState[] states) {
        startAnimation(token, info, t, finishCallback);
    }

    @Override
    public void onTransitionConsumed(IBinder token, boolean aborted) {
    }
}
