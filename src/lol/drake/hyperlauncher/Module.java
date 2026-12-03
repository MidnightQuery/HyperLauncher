package lol.drake.hyperlauncher;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.Application;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import io.github.libxposed.api.XposedModule;

/**
 * Lets MiuiHome's gesture navigation and recents run while another launcher is the default home.
 *
 * MiuiHome only builds its gesture windows when it is the default home, and its Launcher activity
 * kills itself otherwise. Here it stays alive in the background as the recents host with its
 * desktop hidden, and every route "home" is handed to the real default launcher.
 */
public class Module extends XposedModule {
    static final String TAG = "HyperLauncher";
    static final String FSG = "force_fsg_nav_bar";
    private static final String MIUI_HOME = "com.miui.home";

    private static final long DEDUPE_MS = 400;
    /** The wallpaper scale the system gives a window that asks for no zoom at all. */
    private static final float WALLPAPER_REST = 1.2f;
    private static final String WANTS = "ag_wants_fsg";
    private static final String LAST_HOME = "ag_last_home";

    /** Pre-allocated argument arrays reused by hooks to avoid per-call allocations. */
    private static final Object[] TRUE_ARG = {true};

    /** Set true (e.g. via ag_debug setting) to enable per-gesture diagnostic logging. */
    static volatile boolean DEBUG = false;

    // cached reflection - looked up once
    private static Method cachedCurrentApplication;
    private static Method cachedSetDisableStartingWindow;
    /** View.setTransitionAlpha, resolved lazily once (null when the build lacks it). */
    private static volatile Method setTransitionAlpha;
    /** Whether setTransitionAlpha has been looked up, so a missing method is not retried per resume. */
    private static volatile boolean setTransitionAlphaLooked;

    private static volatile String lastAnimType;
    private static volatile boolean touching;
    private static volatile boolean homeGesture;
    private static volatile boolean animating;
    private static volatile long animAt;
    private static volatile long springAt;
    private static volatile boolean settled = true;
    private static volatile int gestureSeq;
    private static volatile long gestureDownAt;
    private static volatile long gestureUpAt;

    // MiuiHome's launcher
    private static volatile boolean launcherResumed;
    private static WeakReference<Activity> launcherRef = new WeakReference<>(null);
    /**
     * Timestamp of the latest TaskView.launchTask() for diagnostics only.
     * HOME suppression uses {@link #launchGestureSeq}, not a wall-clock window.
     */
    private static volatile long launchingAt;
    /**
     * gestureSeq observed when launchTask() ran. HOME hand-off is suppressed only while
     * {@code gestureSeq <= launchGestureSeq}: the task-selection transition itself must not be
     * treated as a HOME request. A later ACTION_DOWN increments gestureSeq and lifts the suppress,
     * so an immediate swipe-home after opening an app is never blocked by the prior launch.
     * -1 means no active task-launch suppress.
     */
    private static volatile int launchGestureSeq = -1;
    /**
     * True until the finishTransition that belongs to the latest launchTask is observed.
     * Prevents that late non-HOME finish from posting leaveIfIdle after a newer HOME gesture
     * has already cleared {@link #launchGestureSeq}.
     */
    private static volatile boolean pendingLaunchFinish;
    private static volatile long recentsAt;
    private static Object stableState;
    private static volatile boolean prewarming;
    private static boolean coldGesture;
    private static float gestureX, gestureY;
    private static volatile boolean foregroundIsHomeCache;
    private static volatile long foregroundIsHomeAt = Long.MIN_VALUE;
    private static final long FOREGROUND_TTL_MS = 400;
    private static Method getLauncher;
    private static boolean prewarmArmed;
    private static volatile long broughtFrontAt;

    // hand-off to the real launcher
    private static long lastHomeStart;
    /**
     * A HOME request belongs to the gesture sequence that produced it. One gesture asks for HOME
     * several times (setWindowAnimType, finishTransition, rest checks); only the first is issued.
     * A newer gesture, a failed launch, or a watchdog retry clears the marker, so the module can never
     * stay "pending" forever.
     */
    private static volatile int homeReqSeq = -1;
    /** When the current HOME request was submitted, to tell an in-flight hand-over from a settled one. */
    private static volatile long homeReqSubmittedAt;
    /** Gesture seq of the single watchdog retry a submitted HOME request is allowed. */
    private static volatile int homeRetrySeq = -1;
    private static final long HOME_WATCHDOG_MS = 900;
    private static volatile long homeChangedAt;
    private static boolean watching;
    /** Counter bumped when the default home changes; diagnostics only. */
    private static volatile int homeGen;
    // reflection
    private static Class<?> overviewObserver;
    private static Method currentDefaultHome;
    private static Class<?> stateClass;
    private static Method isInState;
    private static Object overviewState;
    private static Object overviewWindowState;
    private static Object normalState;
    private static volatile long homeCacheAt;
    /** Resolved default HOME component, reused by openRealHome() until the default home changes. */
    private static volatile ComponentName homeComponentCache;

    private static Object instant;
    private static Method withRemoteTransition;
    private static boolean instantLooked;

    private static volatile int hooksOk, hooksAll;
    private ClassLoader cl;
    private final Handler main = new Handler(Looper.getMainLooper());

    // endHomeGestureIfRested self-rescheduling state
    private static final long[] REST_DELAYS = {120, 280, 480, 800};
    private static volatile int restCheckSeq;

    // pre-allocated wallpaper param - created once after hookWallpaperZoom resolves the constructor
    private static Object wallpaperParamRest;

    @Override
    public void onModuleLoaded(@NonNull ModuleLoadedParam param) {
        log(Log.INFO, TAG, "loaded in " + param.getProcessName() + " on " + getFrameworkName()
                + " " + getFrameworkVersion() + " api " + getApiVersion());
    }

    @Override
    public void onPackageReady(@NonNull PackageReadyParam param) {
        if (!param.isFirstPackage() || !MIUI_HOME.equals(param.getPackageName())) return;
        cl = param.getClassLoader();
        try {
            installHooks();
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "installHooks failed", t);
        }
        // Read debug flag once at startup
        try {
            Application app = currentApplication();
            if (app != null) {
                DEBUG = Settings.Global.getInt(app.getContentResolver(), "ag_debug", 0) == 1;
            }
        } catch (Throwable ignored) {}
        Status.serveWhenReady("system", new Status.Source() {
            @Override
            public void describe(android.os.Bundle b) {
                b.putString("hooks", hooksOk + "/" + hooksAll);
                b.putString("home", currentHome());
                b.putBoolean("hosting", proxyMode());
                Application app = currentApplication();
                if (app != null) b.putInt("gestures", Settings.Global.getInt(app.getContentResolver(), FSG, 0));
            }

            @Override
            public boolean run(String command) {
                Application app = currentApplication();
                if (!Status.CMD_GESTURES.equals(command) || app == null) return false;
                Settings.Global.putInt(app.getContentResolver(), WANTS, 1);
                Settings.Global.putInt(app.getContentResolver(), FSG, 1);
                return true;
            }
        });
    }

    // ---------------------------------------------------------------- hooks

    private void installHooks() {
        int ok = 0, all = 0;
        String[] names = {"default-home flag", "launcher stays alive", "app thread", "gesture tracking",
                "home hand-off", "launcher lifecycle", "leaving recents", "gesture setting",
                "spring tracking", "wallpaper zoom"};
        ThrowingRunnable[] groups = {this::hookDefaultHomeFlag, this::hookFallbackHome, this::hookAppThread,
                this::hookGestureTracking, this::hookHomeHandoff, this::hookLauncherLifecycle,
                this::hookLeavingRecents, this::hookGestureSetting, this::hookSpringAnim,
                this::hookWallpaperZoom};
        for (int i = 0; i < groups.length; i++) {
            all++;
            ok += guard(names[i], groups[i]);
        }
        hooksOk = ok;
        hooksAll = all;
        log(Log.INFO, TAG, "hooks installed: " + ok + "/" + all + " in " + MIUI_HOME);
    }

    private int guard(String what, ThrowingRunnable r) {
        try {
            r.run();
            return 1;
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook group failed: " + what, t);
            return 0;
        }
    }

    private interface ThrowingRunnable {
        void run() throws Throwable;
    }

    private Class<?> cls(String name) throws ClassNotFoundException {
        return Class.forName(name, false, cl);
    }

    private Class<?> safeCls(String n) {
        try {
            return cls(n);
        } catch (Throwable t) {
            return null;
        }
    }

    /** MiuiHome builds its gesture windows only when it believes it is the default home. */
    private void hookDefaultHomeFlag() throws Throwable {
        Class<?> recents = cls("com.miui.home.recents.BaseRecentsImpl");
        Field isDefault = recents.getDeclaredField("mIsUseMiuiHomeAsDefaultHome");
        isDefault.setAccessible(true);

        hook(recents.getDeclaredMethod("setIsUseMiuiHomeAsDefaultHome", boolean.class))
                .intercept(chain -> chain.proceed(TRUE_ARG));
        hook(recents.getDeclaredMethod("updateUseLauncherRecentsAndFsGesture"))
                .intercept(chain -> {
                    isDefault.setBoolean(chain.getThisObject(), true);
                    return chain.proceed();
                });
        Class<?> buildConfig = cls("com.miui.home.common.utils.BuildConfigUtils");
        currentDefaultHome = buildConfig.getDeclaredMethod("getCurrentDefaultHome");
        // Lets the gesture toggle in MiuiHome's settings skip the "make MiuiHome default" dialog.
        hook(buildConfig.getDeclaredMethod("isUseMiuiHomeAsDefaultHome", Context.class))
                .intercept(chain -> true);
        overviewObserver = cls("com.miui.home.recents.OverviewComponentObserver");
        // Recents only sends its stock task-click animation when home and overview are one and the same.
        hook(overviewObserver.getDeclaredMethod("isHomeAndOverviewSame")).intercept(chain -> true);
    }

    /** The Launcher activity finishes itself when it is not the default home; keep it as recents host. */
    private void hookFallbackHome() throws Throwable {
        Class<?> fb = cls("com.miui.home.launcher.FallbackHomeCompat");
        Field desired = fb.getDeclaredField("mDesiredHomePackageName");
        desired.setAccessible(true);
        hook(fb.getDeclaredMethod("needKillSelf")).intercept(chain -> {
            Object real = chain.proceed();
            // Keep killing itself only during setup or while no real home is chosen.
            return (Boolean) real && isSetupOrResolver((String) desired.get(chain.getThisObject()));
        });
        hook(fb.getDeclaredMethod("startFallbackHomeIfNeed")).intercept(chain -> {
            if (isSetupOrResolver((String) desired.get(chain.getThisObject()))) return chain.proceed();
            return null;
        });
    }

    private static boolean isSetupOrResolver(String pkg) {
        return pkg == null || pkg.equals("com.android.provision") || pkg.equals("android")
                || pkg.equals("com.android.intentresolver");
    }

    /** With no Launcher activity MiuiHome hands SystemUI a null app thread, which crashes it. */
    private void hookAppThread() throws Throwable {
        Class<?> util = cls("com.android.systemui.shared.recents.utilities.Utilities");
        hook(util.getDeclaredMethod("getIApplicationThread", ContextWrapper.class)).intercept(chain -> {
            if (chain.getArg(0) == null) {
                Application app = currentApplication();
                if (app != null) return chain.proceed(new Object[]{app});
            }
            return chain.proceed();
        });
    }

    /** Tracks gesture animations and coordinates home-screen swipes with the real launcher. */
    private void hookGestureTracking() throws Throwable {
        Class<?> nav = cls("com.miui.home.recents.NavStubView");
        Class<?> animType = cls("com.miui.home.recents.util.RectFSpringAnim$AnimType");
        hook(nav.getDeclaredMethod("setWindowAnimType", animType)).intercept(chain -> {
            Object t = chain.getArg(0);
            boolean launchHome = false;
            String type = null;
            if (t != null) {
                type = t.toString();
                long now = SystemClock.uptimeMillis();
                lastAnimType = type;
                animating = true;
                animAt = now;
                settled = false;
                if (DEBUG) logGesture("setWindowAnimType(" + type + ")");
                if (type.startsWith("CLOSE_TO_RECENTS")) {
                    homeGesture = false;
                } else if (type.startsWith("CLOSE_TO_HOME") && proxyMode()) {
                    if (suppressForTaskLaunch()) {
                        if (DEBUG) logGesture("setWindowAnimType(" + type + ") suppressed: task-launch"
                                + " (launchSeq=" + launchGestureSeq + ", +" + (now - launchingAt) + "ms)");
                    } else {
                        launchHome = true;
                    }
                }
            }
            // Let Xiaomi finish its own gesture-animation state handling first; launching HOME before it
            // returns sets up two transitions for the same frame and makes them contend.
            Object r = chain.proceed();
            if (launchHome) {
                trace("CLOSE_TO_HOME detected, opening real home after original");
                openRealHome("setWindowAnimType:" + type);
            }
            return r;
        });
        // MiuiHome runs its home-screen gesture (entering recents on swipe-and-hold from home)
        // only when its own Launcher is on top.
        hook(nav.getDeclaredMethod("isLauncherOnTop")).intercept(chain -> {
            if (homeGesture && proxyMode()) return true;
            return chain.proceed();
        });
        hook(nav.getDeclaredMethod("checkAndLauncherHome")).intercept(chain -> {
            if (DEBUG) logGesture("checkAndLauncherHome(proxy=" + proxyMode() + ")");
            if (!proxyMode()) return chain.proceed();
            bringOwnLauncherFront();
            return null;
        });
        hook(nav.getDeclaredMethod("onTouchEvent", MotionEvent.class)).intercept(chain -> {
            MotionEvent ev = (MotionEvent) chain.getArg(0);
            int a = ev.getActionMasked();
            boolean down = a == MotionEvent.ACTION_DOWN;
            // Only binder-free bookkeeping here. isLauncherOnTop() reads homeGesture while the original
            // handler runs below, so it must be set before proceed(); the foreground lookup is answered
            // from the cache below (at most one getRunningTasks, and only when the cache is stale).
            coldGesture = false;
            if (down) {
                gestureSeq++;
                gestureDownAt = SystemClock.uptimeMillis();
                gestureUpAt = 0;
                touching = true;
                gestureX = ev.getRawX();
                gestureY = ev.getRawY();
                // A new navigation gesture is independent of any prior Recents task launch.
                if (launchGestureSeq >= 0 && gestureSeq > launchGestureSeq) {
                    if (DEBUG) logGesture("touch DOWN: lifted task-launch suppress (was launchSeq="
                            + launchGestureSeq + ", +" + (gestureDownAt - launchingAt) + "ms)");
                    launchGestureSeq = -1;
                } else if (DEBUG) {
                    logGesture("touch DOWN");
                }
                // One currentHome() evaluation per gesture: reuse the package for the proxy check and
                // the foreground cache lookup instead of resolving the default home three times.
                String home = currentHome();
                long t = DEBUG ? SystemClock.elapsedRealtimeNanos() : 0;
                boolean proxy = proxyModeWith(home);
                boolean hasLauncher = proxy && ownLauncher() != null;
                homeGesture = proxy && hasLauncher && foregroundIsHomeCached(home);
                coldGesture = proxy && !homeGesture && !hasLauncher;
                if (DEBUG) Log.d(TAG, "[perf g#" + gestureSeq + "] foreground check ns="
                        + (SystemClock.elapsedRealtimeNanos() - t));
            }
            trace("original onTouchEvent enter");
            Object r = chain.proceed();
            if (down) {
                // Bringing MiuiHome's own Launcher in front must not sit in front of the original handler.
                if (homeGesture) bringOwnLauncherFront();
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                afterTouchUp(ev);
            }
            return r;
        });
    }

    private void afterTouchUp(MotionEvent ev) {
        touching = false;
        gestureUpAt = SystemClock.uptimeMillis();
        if (DEBUG) logGesture("touch " + (ev.getActionMasked() == MotionEvent.ACTION_UP ? "UP" : "CANCEL")
                + " (homeGesture=" + homeGesture + ", cold=" + coldGesture + ")");
        if (homeGesture) scheduleRestCheck();
        // Right after MiuiHome restarts its Launcher does not exist yet, and this first swipe cannot
        // be animated. It must still do what was asked: an upward swipe goes home.
        float rise = gestureY - ev.getRawY();
        if (coldGesture && ev.getActionMasked() == MotionEvent.ACTION_UP && rise > 250
                && rise > Math.abs(ev.getRawX() - gestureX)) {
            main.postDelayed(() -> {
                String home = currentHome();
                if (!foregroundIsHomeWith(home) && !animatingNow()) openRealHome("coldGesture");
            }, 150);
        }
        coldGesture = false;
    }
    private static boolean animatingNow() {
        long now = SystemClock.uptimeMillis();
        return (animating && now - animAt < 3000) || now - springAt < 150;
    }

    /** A finished swipe-home leaves MiuiHome's Launcher in front; hand over to the real home. */
    private void hookHomeHandoff() throws Throwable {
        Class<?> wtc = cls("com.android.systemui.shared.recents.system.WindowTransitionCompat");
        Method finish = wtc.getDeclaredMethod("finishTransition",
                boolean.class, boolean.class, boolean.class, int.class);
        hook(finish).intercept(chain -> {
            settled = true;
            trace("original finishTransition enter");
            Object r = chain.proceed();
            trace("original finishTransition done");
            String type = lastAnimType;
            boolean toHome = (Boolean) chain.getArg(0);
            boolean arg1 = (Boolean) chain.getArg(1);
            boolean arg2 = (Boolean) chain.getArg(2);
            int arg3 = (Integer) chain.getArg(3);
            lastAnimType = null;
            animating = false;
            springAt = 0;
            if (DEBUG) logGesture("finishTransition(toHome=" + toHome
                    + ", b1=" + arg1 + ", b2=" + arg2 + ", i3=" + arg3 + ", type=" + type + ")");
            boolean explicitHome = toHome && type != null && type.startsWith("CLOSE_TO_HOME");
            // Swallow the Recents task-selection finish itself (even if a newer gesture already
            // lifted launchGestureSeq), so it cannot post leaveIfIdle over an in-flight HOME.
            if (pendingLaunchFinish && !explicitHome) {
                pendingLaunchFinish = false;
                if (DEBUG) logGesture("finishTransition suppressed: pending task-launch finish"
                        + " (launchSeq=" + launchGestureSeq
                        + ", +" + (SystemClock.uptimeMillis() - launchingAt) + "ms"
                        + ", toHome=" + toHome + ", type=" + type + ")");
                return r;
            }
            if (pendingLaunchFinish) {
                pendingLaunchFinish = false; // explicit HOME won the race against the launch finish
            }
            // Same-gesture suppress: still ignore non-HOME finishes while on the launch's gestureSeq.
            if (!explicitHome && suppressForTaskLaunch()) {
                if (DEBUG) logGesture("finishTransition suppressed: task-launch"
                        + " (launchSeq=" + launchGestureSeq
                        + ", +" + (SystemClock.uptimeMillis() - launchingAt) + "ms"
                        + ", toHome=" + toHome + ", type=" + type + ")");
                return r;
            }
            if (explicitHome) {
                if (DEBUG) logGesture("finishTransition HOME complete");
                openRealHome("finishTransition");
            } else {
                Activity a = launcherRef.get();
                if (a != null) main.postDelayed(() -> leaveIfIdle(a, "finishTransition-other"), 32);
            }
            return r;
        });
    }

    private void hookLauncherLifecycle() throws Throwable {
        Class<?> bl = cls("com.miui.home.launcher.BaseLauncher");
        stateClass = cls("com.miui.home.launcher.LauncherState");
        isInState = bl.getMethod("isInState", stateClass);

        hook(bl.getDeclaredMethod("onResume")).intercept(chain -> {
            Object r = chain.proceed();
            trace("BaseLauncher.onResume");
            Activity a = (Activity) chain.getThisObject();
            launcherResumed = true;
            // Reuse WeakReference if the Activity instance is the same
            if (launcherRef.get() != a) {
                launcherRef = new WeakReference<>(a);
            }
            hideDesktop(a);
            // MiuiHome Launcher just became the top activity: the real launcher is no longer in front.
            noteForegroundOther();
            if (prewarming) {
                prewarming = false;
                a.getWindow().getDecorView().post(() -> openRealHome("prewarm"));
            } else if (!touching && !homeHandoverInFlight()) {
                // Launcher resumed with no finger down and no hand-over still pending: any earlier HOME
                // request has settled, so clear the marker and, if the Launcher is idle in front, hand back
                // to the real home (an app above it closed). While a hand-over is in flight this must not
                // run, or a second HOME could compete with the one being animated.
                homeReqSeq = -1;
                a.getWindow().getDecorView().postDelayed(() -> leaveIfIdle(a, "onResume-idle"), 150);
            }
            return r;
        });
        hook(bl.getDeclaredMethod("onPause")).intercept(chain -> {
            animating = false;
            launcherResumed = false;
            homeGesture = false;
            // MiuiHome is leaving the foreground: an app or the real launcher is taking over. Force
            // the next gesture's foreground check to re-query instead of trusting a stale cache.
            foregroundIsHomeAt = Long.MIN_VALUE;
            return chain.proceed();
        });
    }

    /** Leaving recents by any route ends on MiuiHome's empty desktop; go to the real home at once. */
    private void hookLeavingRecents() throws Throwable {
        Class<?> sm = cls("com.miui.home.launcher.LauncherStateManager");
        hook(sm.getDeclaredMethod("onStateTransitionEnd", stateClass)).intercept(chain -> {
            Object r = chain.proceed();
            Object st = chain.getArg(0);
            Object prev = stableState;
            stableState = st;
            resolveStates();
            if (st != null && st == normalState && prev != null
                    && (prev == overviewState || prev == overviewWindowState)) {
                if (DEBUG) logGesture("LauncherState(" + prev + " -> " + st + ")");
                Activity a = launcherRef.get();
                if (a != null) main.postDelayed(() -> leaveIfIdle(a, "leavingRecents"), 30);
            }
            return r;
        });
        // Opening a task from Recents passes through the same OVERVIEW to NORMAL state change as
        // closing Recents to home. Bind suppression to the current gestureSeq so only that
        // task-selection transition is ignored - not a later explicit HOME swipe.
        Class<?> task = cls("com.miui.home.recents.views.TaskView");
        for (Method m : task.getDeclaredMethods()) {
            if (!m.getName().equals("launchTask")) continue;
            hook(m).intercept(chain -> {
                launchingAt = SystemClock.uptimeMillis();
                launchGestureSeq = gestureSeq;
                pendingLaunchFinish = true;
                // An app launch takes the foreground away from the real launcher; the next gesture must
                // re-query rather than trust the previous home-foreground snapshot.
                noteForegroundOther();
                if (DEBUG) logGesture("launchTask enter (launchSeq=" + launchGestureSeq + ")");
                try {
                    Object result = chain.proceed();
                    if (DEBUG) logGesture("launchTask completed (launchSeq=" + launchGestureSeq + ")");
                    return result;
                } catch (Throwable t) {
                    pendingLaunchFinish = false;
                    if (DEBUG) logGesture("launchTask failed: " + t.getClass().getSimpleName());
                    throw t;
                }
            });
        }
        // recents asked for by a key or shortcut, with no gesture: leave the Launcher in front for it
        Class<?> och = safeCls("com.miui.home.recents.OverviewCommandHelper");
        if (och != null) {
            for (Method m : och.getDeclaredMethods()) {
                if (!m.getName().equals("onOverviewToggle") && !m.getName().equals("onOverviewShown")) continue;
                hook(m).intercept(chain -> {
                    recentsAt = SystemClock.uptimeMillis();
                    return chain.proceed();
                });
            }
        }
    }

    private static void resolveStates() {
        try {
            if (overviewState == null) {
                overviewState = stateClass.getField("OVERVIEW").get(null);
                overviewWindowState = stateClass.getField("OVERVIEW_WINDOW").get(null);
                normalState = stateClass.getField("NORMAL").get(null);
            }
        } catch (Throwable t) {
            // stays unknown; callers treat that as "do nothing"
        }
    }

    /** Changing the default launcher makes the system turn gesture navigation off; put it back. */
    private void hookGestureSetting() throws Throwable {
        hook(overviewObserver.getDeclaredMethod("updateOverviewTargets")).intercept(chain -> {
            homeChangedAt = SystemClock.uptimeMillis();
            homeCacheAt = 0;
            homeComponentCache = null;
            homeGen++;
            // Default HOME changed: re-apply the desktop alpha now, on this event, instead of on every
            // pre-draw frame (the old listener did the same work once per homeGen change anyway).
            Activity a = launcherRef.get();
            if (a != null) applyDesktopAlpha(a);
            watchGestureSetting();
            schedulePrewarm();
            return chain.proceed();
        });
    }

    /** Tracks active spring animations so idle-in-front checks do not interrupt them. */
    private void hookSpringAnim() throws Throwable {
        Class<?> spring = cls("com.miui.home.recents.util.RectFSpringAnim");
        Method upd = null;
        for (Method m : spring.getDeclaredMethods()) {
            if (m.getName().equals("onUpdate") && m.getParameterCount() == 1) {
                upd = m;
                break;
            }
        }
        if (upd == null) throw new NoSuchMethodException("RectFSpringAnim.onUpdate");
        hook(upd).intercept(chain -> {
            // Hot path (every animation frame). Do nothing unless a gesture animation is still settling,
            // and never add a second clock read or a log call here: just stamp the last spring tick.
            if (settled) return chain.proceed();
            Object r = chain.proceed();
            springAt = SystemClock.uptimeMillis();
            return r;
        });
    }

    /**
     * MiuiHome zooms the wallpaper between its own "home" and "app" levels. The real launcher keeps the
     * wallpaper at the system's resting level, so every hand-over in or out would end with the wallpaper
     * snapping. Here MiuiHome holds that resting level throughout.
     */
    private void hookWallpaperZoom() throws Throwable {
        Class<?> param = cls("com.miui.home.recents.anim.WallpaperParam");
        java.lang.reflect.Constructor<?> make = param.getDeclaredConstructor(float.class, float.class, float.class);
        make.setAccessible(true);
        // Pre-allocate the resting wallpaper param and its wrapping array
        try {
            wallpaperParamRest = make.newInstance(WALLPAPER_REST, 1.05f, 0.6f);
        } catch (Throwable t) {
            throw new RuntimeException("cannot create WallpaperParam", t);
        }
        final Object[] restArg = {wallpaperParamRest};
        int hooked = 0;
        for (String name : new String[]{"SystemWallpaperElement", "LocalWallpaperElement"}) {
            Class<?> c = safeCls("com.miui.home.recents.anim." + name);
            if (c == null) continue;
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals("animTo") && !m.getName().equals("setTo")) continue;
                if (m.getParameterCount() != 1 || m.getParameterTypes()[0] != param) continue;
                hook(m).intercept(chain -> {
                    if (!proxyMode()) return chain.proceed();
                    return chain.proceed(restArg);
                });
                hooked++;
            }
        }
        if (hooked == 0) throw new NoSuchMethodException("wallpaper zoom");
    }

    // ---------------------------------------------------------------- state

    private static Application currentApplication() {
        try {
            if (cachedCurrentApplication == null) {
                cachedCurrentApplication = Class.forName("android.app.ActivityThread")
                        .getMethod("currentApplication");
            }
            return (Application) cachedCurrentApplication.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    /** The default home's package, or null when it cannot be told. */
    private static String currentHome() {
        ComponentName cn = currentComponent();
        return cn == null ? null : cn.getPackageName();
    }

    /** The default HOME component. Resolved once; the caller must refresh the cache when the default home changes. */
    private static ComponentName currentComponent() {
        long now = SystemClock.uptimeMillis();
        if (now - homeCacheAt < 1500) return homeComponentCache;
        ComponentName cn = null;
        try {
            cn = (ComponentName) currentDefaultHome.invoke(null);
        } catch (Throwable t) {
            // unknown
        }
        homeComponentCache = cn;
        homeCacheAt = now;
        return cn;
    }

    /** True while another launcher is the default home and MiuiHome only hosts gestures and recents. */
    private static boolean proxyMode() {
        String home = currentHome();
        return home != null && !MIUI_HOME.equals(home) && !isSetupOrResolver(home);
    }

    /** proxyMode check that reuses an already-fetched home string. */
    private static boolean proxyModeWith(String home) {
        return home != null && !MIUI_HOME.equals(home) && !isSetupOrResolver(home);
    }

    private static boolean inOverview(Activity a) {
        try {
            resolveStates();
            if (overviewState == null) return true;
            return (Boolean) isInState.invoke(a, overviewState)
                    || (Boolean) isInState.invoke(a, overviewWindowState);
        } catch (Throwable t) {
            return true; // when unsure, never pull recents away
        }
    }

    /**
     * Schedules a single self-rescheduling rest check instead of posting 4 separate callbacks.
     * Each check examines whether the home gesture has settled; if not, it re-posts at the next delay.
     */
    private void scheduleRestCheck() {
        int seq = ++restCheckSeq;
        scheduleRestCheckAt(seq, 0);
    }

    private void scheduleRestCheckAt(int seq, int index) {
        if (index >= REST_DELAYS.length) return;
        main.postDelayed(() -> {
            if (seq != restCheckSeq) return; // a newer gesture superseded this one
            endHomeGestureIfRested(seq, index);
        }, REST_DELAYS[index]);
    }

    /**
     * A swipe up from the home screen that did not end in recents leaves MiuiHome's Launcher in front.
     * Return to the real launcher once the gesture is no longer in recents or animating.
     */
    private void endHomeGestureIfRested(int seq, int index) {
        Activity a = launcherRef.get();
        if (!homeGesture || touching || a == null) return;
        if (inOverview(a)) {
            homeGesture = false;
            return;
        }
        if (animatingNow()) {
            // Not rested yet - try the next delay
            scheduleRestCheckAt(seq, index + 1);
            return;
        }
        homeGesture = false;
        openRealHome("endHomeGestureIfRested");
    }

    /** Puts MiuiHome's Launcher in front so its gesture and recents transitions can run. */
    private void bringOwnLauncherFront() {
        long now = SystemClock.uptimeMillis();
        if (launcherResumed || now - broughtFrontAt < 500) return;
        broughtFrontAt = now;
        try {
            Application app = currentApplication();
            android.os.Bundle opts = noAnimation(app).toBundle();
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(MIUI_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            app.startActivity(home, opts);
        } catch (Throwable t) {
            log(Log.WARN, TAG, "bringing the Launcher to the front failed", t);
        }
    }

    /** MiuiHome's Launcher activity if it exists, else null. */
    private Object ownLauncher() {
        try {
            if (getLauncher == null) {
                getLauncher = cls("com.miui.home.launcher.Application").getDeclaredMethod("getLauncher");
            }
            return getLauncher.invoke(null);
        } catch (Throwable t) {
            return this; // unknown: assume it is there
        }
    }

    /**
     * True when the real home screen, not an app, is what the finger is swiping up from.
     * Uses an already-fetched home package to avoid double currentHome() evaluation.
     */
    @SuppressWarnings("deprecation")
    private static boolean foregroundIsHomeWith(String home) {
        if (home == null || !proxyModeWith(home)) return false;
        try {
            ActivityManager am = (ActivityManager) currentApplication().getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningTaskInfo> t = am.getRunningTasks(1);
            if (t == null || t.isEmpty() || t.get(0).topActivity == null) return false;
            return home.equals(t.get(0).topActivity.getPackageName());
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * Cached foreground check for the gesture critical path. MiuiHome's own lifecycle and navigation
     * events refresh the cache (see noteForegroundHome / noteForegroundOther), so one gesture start
     * costs at most one Binder query, and a burst of consecutive gestures costs none. A missing or
     * expired entry is not guessed from: it is answered with NO, which only skips the home-screen
     * twist, never a HOME swipe itself.
     */
    private static boolean foregroundIsHomeCached(String home) {
        if (home == null || !proxyModeWith(home)) return false;
        long now = SystemClock.uptimeMillis();
        if (now - foregroundIsHomeAt <= FOREGROUND_TTL_MS) return foregroundIsHomeCache;
        boolean atHome = foregroundIsHomeWith(home);
        foregroundIsHomeCache = atHome;
        foregroundIsHomeAt = SystemClock.uptimeMillis();
        return atHome;
    }

    /** The real home screen is (or is about to be) on top: remember it for the next gesture. */
    private static void noteForegroundHome() {
        foregroundIsHomeCache = true;
        foregroundIsHomeAt = SystemClock.uptimeMillis();
    }

    /** Something else took the foreground (MiuiHome's own Launcher, Recents, an app). */
    private static void noteForegroundOther() {
        foregroundIsHomeCache = false;
        foregroundIsHomeAt = SystemClock.uptimeMillis();
    }
    /**
     * True while HOME hand-off must ignore the current Recents task-selection transition.
     * Cleared when a newer navigation gesture starts ({@code gestureSeq > launchGestureSeq}).
     */
    private static boolean suppressForTaskLaunch() {
        return launchGestureSeq >= 0 && gestureSeq <= launchGestureSeq;
    }

    /** True when MiuiHome's Launcher is in front with nothing of its own going on. */
    private static boolean idleInFront(Activity a) {
        long now = SystemClock.uptimeMillis();
        if (!launcherResumed || a.isDestroyed() || touching || animatingNow() || prewarming
                || suppressForTaskLaunch() || now - recentsAt < 1500) return false;
        String home = currentHome();
        if (!proxyModeWith(home)) return false;
        PowerManager pm = (PowerManager) a.getSystemService(Context.POWER_SERVICE);
        return pm.isInteractive() && !inOverview(a) && ownLauncherOnTop(a);
    }

    /** Going "home" from here only makes sense if MiuiHome's Launcher is what the user is looking at. */
    @SuppressWarnings("deprecation")
    private static boolean ownLauncherOnTop(Activity a) {
        try {
            ActivityManager am = (ActivityManager) a.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningTaskInfo> t = am.getRunningTasks(1);
            return t == null || t.isEmpty() || t.get(0).topActivity == null
                    || MIUI_HOME.equals(t.get(0).topActivity.getPackageName());
        } catch (Throwable e) {
            return true;
        }
    }

    private void leaveIfIdle(Activity a, String reason) {
        if (idleInFront(a)) {
            openRealHome(reason);
        } else if (DEBUG) {
            logGesture("leaveIfIdle(" + reason + ") skipped (idle=false"
                    + ", taskLaunch=" + suppressForTaskLaunch()
                    + ", touching=" + touching + ", animating=" + animatingNow() + ")");
        }
    }

    /** MiuiHome own desktop must not show; only its recents UI is wanted. */
    private static void hideDesktop(Activity a) {
        applyDesktopAlpha(a);
    }

    /**
     * Applies the desktop alpha for the current default-home state. Called only on events that can
     * change that state: Launcher resume, onResume-idle checks and a default-home change. No per-frame
     * listener, no polling, and no retained view: the view is re-BOUND every call so a recreated
     * activity or re-inflated desktop is handled correctly.
     */
    private static void applyDesktopAlpha(Activity a) {
        if (a == null) return;
        int id = a.getResources().getIdentifier("shortcut_menu_layer", "id", a.getPackageName());
        if (id == 0) return;
        View v = a.findViewById(id);
        if (v == null) return;
        Method ta = setTransitionAlpha;
        if (!setTransitionAlphaLooked) {
            setTransitionAlphaLooked = true;
            try {
                ta = View.class.getMethod("setTransitionAlpha", float.class);
            } catch (Throwable t) {
                ta = null;
            }
            setTransitionAlpha = ta;
        }
        float alpha = proxyMode() ? 0f : 1f;
        try {
            if (ta != null && v.getAlpha() != alpha) ta.invoke(v, alpha);
            else v.setAlpha(alpha);
        } catch (Throwable t) {
            v.setAlpha(alpha);
        }
    }

    // ---------------------------------------------------------------- getting home

    /**
     * The first gesture after MiuiHome starts has to create the Launcher mid-swipe and fails. Create it
     * ahead of time, while the screen is off or locked so nothing flashes, and put the real home back on top.
     */
    private synchronized void schedulePrewarm() {
        Application app = currentApplication();
        if (app == null || prewarmArmed) return;
        prewarmArmed = true;
        main.postDelayed(this::prewarmNow, 900);
        app.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                main.postDelayed(Module.this::prewarmNow, 1500);
            }
        }, new IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED);
    }

    private void prewarmNow() {
        try {
            Application app = currentApplication();
            if (app == null || !proxyMode() || ownLauncher() != null) return;
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            KeyguardManager km = (KeyguardManager) app.getSystemService(Context.KEYGUARD_SERVICE);
            boolean unseen = !pm.isInteractive() || (km != null && km.isKeyguardLocked());
            if (!unseen) return;
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(MIUI_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            prewarming = true;
            app.startActivity(home, noAnimation(app).toBundle());
            // Prewarm brings MiuiHome's Launcher to the front while unseen; the real launcher is no
            // longer the foreground activity, so the next gesture must re-query.
            noteForegroundOther();
            main.postDelayed(() -> prewarming = false, 3000);
        } catch (Throwable t) {
            prewarming = false;
            log(Log.WARN, TAG, "prewarm failed", t);
        }
    }

    /**
     * Start options for swapping one home screen for the other unseen: the swap carries its own
     * transition, which jumps straight to the end. Without it the system slides the outgoing one for a frame.
     */
    private static ActivityOptions noAnimation(Context c) {
        ActivityOptions o = plainNoAnimation(c);
        try {
            if (cachedSetDisableStartingWindow == null) {
                cachedSetDisableStartingWindow = ActivityOptions.class
                        .getMethod("setDisableStartingWindow", boolean.class);
            }
            cachedSetDisableStartingWindow.invoke(o, true);
        } catch (Throwable t) {
            // not on this build
        }
        return o;
    }

    private static ActivityOptions plainNoAnimation(Context c) {
        try {
            if (!instantLooked) {
                instantLooked = true;
                Object t = new android.window.RemoteTransition(new InstantTransition(), "HyperLauncherInstant");
                withRemoteTransition = ActivityOptions.class.getMethod("makeRemoteTransition", t.getClass());
                instant = t;
            }
            if (instant != null) {
                return (ActivityOptions) withRemoteTransition.invoke(null, instant);
            }
        } catch (Throwable t) {
            instant = null;
            Log.w(TAG, "no instant transition on this build", t);
        }
        return ActivityOptions.makeCustomAnimation(c, 0, 0);
    }

    private static void logGesture(String msg) {
        if (!DEBUG) return;
        long now = SystemClock.uptimeMillis();
        long base = gestureUpAt > 0 ? gestureUpAt : gestureDownAt;
        long dt = base > 0 ? now - base : -1;
        Log.i(TAG, "[g#" + gestureSeq + (dt >= 0 ? " +" + dt + "ms" : "") + "] " + msg);
    }

    /**
     * Lightweight trace point: only active under ag_debug, never a path-length-dependent call.
     * Includes the gesture seq and thread name so it is clear which gesture a trace line belongs to.
     */
    static void trace(String msg) {
        if (!DEBUG) return;
        Log.d(TAG, "[tr g#" + gestureSeq + "/" + Thread.currentThread().getName() + "] " + msg);
    }

    private void openRealHome(String reason) {
        trace("openRealHome(" + reason + ") enter");
        Application app = currentApplication();
        // Use the cached component only while it still matches the current default home; refresh it
        // otherwise (default launcher changed without an updateOverviewTargets callback).
        String home = currentHome();
        ComponentName cn = homeComponentCache;
        if (app == null || cn == null || home == null || !home.equals(cn.getPackageName())) {
            cn = currentComponent();
        }
        if (app == null || cn == null || MIUI_HOME.equals(cn.getPackageName())
                || isSetupOrResolver(cn.getPackageName())) {
            if (DEBUG) logGesture("openRealHome(" + reason + ") aborted: home=" + cn);
            return;
        }
        // A HOME request belongs to one gesture. Asking again for the same gesture would start a second
        // competing activity launch, but a genuinely new gesture (or a broken previous one) must get
        // through. The watchdog clears the marker if the submitted launch never reaches the launcher.
        final boolean gestureScoped = !"prewarm".equals(reason) && !"homeRetry".equals(reason);
        final int seq = gestureSeq;
        synchronized (Module.class) {
            long now = SystemClock.uptimeMillis();
            if (gestureScoped && homeReqSeq == seq) {
                if (DEBUG) logGesture("openRealHome(" + reason + ") deduped (gesture g#" + seq + ")");
                return;
            }
            if (!gestureScoped && now - lastHomeStart < DEDUPE_MS) {
                if (DEBUG) logGesture("openRealHome(" + reason + ") deduped (cooldown)");
                return;
            }
            lastHomeStart = now;
            if (gestureScoped) {
                homeReqSeq = seq;
                homeReqSubmittedAt = now;
            }
        }
        try {
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .setComponent(cn)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                            | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            if (DEBUG) logGesture("openRealHome(" + reason + ") -> startActivity(" + cn.flattenToShortString() + ")");
            trace("startActivity invoked");
            app.startActivity(i, noAnimation(app).toBundle());
            trace("startActivity returned");
            // We just asked the real launcher to come front: the next gesture's cached foreground check
            // is answered without a Binder call.
            noteForegroundHome();
            if (gestureScoped) scheduleHomeHandoverCheck(seq);
        } catch (Throwable t) {
            // Never leave this gesture marked as pending: let a later call retry it.
            synchronized (Module.class) { if (homeReqSeq == seq) { homeReqSeq = -1; homeReqSubmittedAt = 0; } }
            log(Log.ERROR, TAG, "openRealHome(" + reason + ") failed", t);
        }
    }

    /**
     * True while a submitted HOME request may still be taking effect. Used so a Launcher resume caused by
     * our own hand-over is not mistaken for an idle resume (which would drop the request marker and let a
     * same-gesture finishTransition launch HOME again).
     */
    private static boolean homeHandoverInFlight() {
        return homeReqSeq >= 0
                && SystemClock.uptimeMillis() - homeReqSubmittedAt < HOME_WATCHDOG_MS;
    }

    /**
     * If MiuiHome's Launcher is still the resumed activity a moment after a HOME request was submitted,
     * the request was swallowed (transition contention, keyguard, a jammed system). Retry it once for that
     * same gesture. A newer gesture, a completed hand-over (Launcher paused) or an already-retried gesture
     * all make this a no-op, so it cannot loop.
     */
    private void scheduleHomeHandoverCheck(int seq) {
        main.postDelayed(() -> {
            if (homeReqSeq != seq || !launcherResumed || touching || prewarming) return;
            trace("home hand-over not observed, retrying g#" + seq);
            synchronized (Module.class) {
                if (homeReqSeq != seq || !launcherResumed) return;
                homeReqSeq = -1;
                homeReqSubmittedAt = 0;
            }
            if (homeRetrySeq == seq) return;
            homeRetrySeq = seq;
            openRealHome("homeRetry");
        }, HOME_WATCHDOG_MS);
    }

    // ---------------------------------------------------------------- gesture setting

    /**
     * Changing the default launcher makes the system turn gesture navigation off. What the user wanted and
     * which launcher was home are kept in system settings, so a MiuiHome restart around the change (or a
     * reset that lands while it is not running) is still put right.
     */
    private synchronized void watchGestureSetting() {
        Application app = currentApplication();
        if (app == null) return;
        ContentResolver cr = app.getContentResolver();
        reconcileGestures(cr);
        if (watching) return;
        watching = true;
        cr.registerContentObserver(Settings.Global.getUriFor(FSG), false, new ContentObserver(main) {
            @Override
            public void onChange(boolean selfChange) {
                if (Settings.Global.getInt(cr, FSG, 0) == 1) {
                    if (Settings.Global.getInt(cr, WANTS, 0) != 1) {
                        Settings.Global.putInt(cr, WANTS, 1);
                    }
                    return;
                }
                // the system's reset can land just before or just after MiuiHome notices the new default home
                long off = SystemClock.uptimeMillis();
                main.postDelayed(() -> {
                    homeCacheAt = 0;
                    if (Settings.Global.getInt(cr, FSG, 0) == 1) return;
                    boolean homeJustChanged = Math.abs(homeChangedAt - off) < 6000;
                    if (homeJustChanged && Settings.Global.getInt(cr, WANTS, 0) == 1) {
                        log(Log.INFO, TAG, "default home just changed, restoring gesture navigation");
                        Settings.Global.putInt(cr, FSG, 1);
                    } else if (!reconcileGestures(cr) && Settings.Global.getInt(cr, FSG, 0) == 0) {
                        Settings.Global.putInt(cr, WANTS, 0); // switched off on purpose
                    }
                }, 2500);
            }
        });
    }

    /** Puts gesture navigation back if it was only lost because the default launcher changed. */
    private boolean reconcileGestures(ContentResolver cr) {
        homeCacheAt = 0;
        String home = currentHome();
        if (home == null || isSetupOrResolver(home)) return false;
        String last = Settings.Global.getString(cr, LAST_HOME);
        boolean fsg = Settings.Global.getInt(cr, FSG, 0) == 1;
        boolean restored = false;
        if (fsg) {
            if (Settings.Global.getInt(cr, WANTS, 0) != 1) {
                Settings.Global.putInt(cr, WANTS, 1);
            }
        } else if (Settings.Global.getInt(cr, WANTS, 0) == 1 && !home.equals(last)) {
            log(Log.INFO, TAG, "default home changed to " + home + ", restoring gesture navigation");
            Settings.Global.putInt(cr, FSG, 1);
            restored = true;
        }
        if (!home.equals(last)) {
            Settings.Global.putString(cr, LAST_HOME, home);
        }
        return restored;
    }
}