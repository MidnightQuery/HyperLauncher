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
    private static final long WATCHDOG_MS = 250;
    private static final int WATCHDOG_STRIKES = 3;
    private static final int WATCHDOG_TAG = 0x7e570001;
    /** The wallpaper scale the system gives a window that asks for no zoom at all. */
    private static final float WALLPAPER_REST = 1.2f;
    private static final String WANTS = "ag_wants_fsg";
    private static final String LAST_HOME = "ag_last_home";

    // gesture state
    private static volatile String lastAnimType;
    private static volatile boolean touching;
    private static volatile boolean animating;
    private static volatile long animAt;
    private static volatile long springAt;
    private static volatile boolean settled = true;
    private static volatile boolean homeGesture;
    /** True while MiuiHome's Recents surface reports visible insets; diagnostics only. */
    private static volatile boolean recentsVisible;
    private static volatile int gestureSeq;
    private static volatile long gestureDownAt;
    private static volatile long gestureUpAt;

    // MiuiHome's launcher
    private static volatile boolean launcherResumed;
    private static WeakReference<Activity> launcherRef = new WeakReference<>(null);
    /** Timestamp of the latest TaskView.launchTask(), for diagnostics only. */
    private static volatile long launchingAt;
    /**
     * gestureSeq observed when launchTask() ran. A Recents task selection is an app launch, not a
     * way home: HOME hand-over is suppressed only while {@code gestureSeq <= launchGestureSeq}. A
     * later ACTION_DOWN increments gestureSeq and lifts the suppress, so an immediate swipe-home
     * after opening an app is never blocked by the previous launch. -1 means no active suppress.
     */
    private static volatile int launchGestureSeq = -1;
    private static volatile long recentsAt;
    private static Object stableState;
    private static volatile boolean prewarming;
    private static boolean coldGesture;
    private static float gestureX, gestureY;
    private static Method getLauncher;
    private static boolean prewarmArmed;
    private static volatile long broughtFrontAt;

    // hand-off to the real launcher
    private static long lastHomeStart;
    private static volatile long homeChangedAt;
    private static boolean watching;

    // reflection
    private static Class<?> overviewObserver;
    private static Method currentDefaultHome;
    private static Class<?> stateClass;
    private static Method isInState;
    private static Object overviewState;
    private static Object overviewWindowState;
    private static Object normalState;
    private static volatile String homeCache;
    private static volatile long homeCacheAt;

    private static Object instant;
    private static Method withRemoteTransition;
    private static boolean instantLooked;

    private static volatile int hooksOk, hooksAll;
    /** Names of hook groups that did not install, so the setup screen can name them. */
    private static final List<String> hookFailures = new java.util.ArrayList<>();
    private ClassLoader cl;
    private final Handler main = new Handler(Looper.getMainLooper());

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
        Status.serveWhenReady("system", new Status.Source() {
            @Override
            public void describe(android.os.Bundle b) {
                b.putString("hooks", hooksOk + "/" + hooksAll);
                if (!hookFailures.isEmpty()) {
                    b.putString("hooksMissing", String.join(", ", hookFailures));
                }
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
                "spring tracking", "wallpaper zoom", "recents visibility"};
        ThrowingRunnable[] groups = {this::hookDefaultHomeFlag, this::hookFallbackHome, this::hookAppThread,
                this::hookGestureTracking, this::hookHomeHandoff, this::hookLauncherLifecycle,
                this::hookLeavingRecents, this::hookGestureSetting, this::hookSpringAnim,
                this::hookWallpaperZoom, this::hookRecentsVisibility};
        for (int i = 0; i < groups.length; i++) {
            all++;
            ok += guard(names[i], groups[i]);
        }
        hooksOk = ok;
        hooksAll = all;
        log(Log.INFO, TAG, "hooks installed: " + ok + "/" + all + " in " + MIUI_HOME
                + (hookFailures.isEmpty() ? "" : " (missing: " + String.join(", ", hookFailures) + ")"));
    }

    private int guard(String what, ThrowingRunnable r) {
        try {
            r.run();
            return 1;
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook group failed: " + what, t);
            hookFailures.add(what);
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
                .intercept(chain -> chain.proceed(new Object[]{true}));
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
            if (t != null) {
                String type = t.toString();
                long now = SystemClock.uptimeMillis();
                lastAnimType = type;
                animating = true;
                animAt = now;
                settled = false;
                logGesture("setWindowAnimType(" + type + ")");
                if (type.startsWith("CLOSE_TO_RECENTS")) {
                    homeGesture = false;
                } else if (type.startsWith("CLOSE_TO_HOME") && proxyMode() && now - launchingAt >= 2500) {
                    openRealHome("setWindowAnimType:" + type);
                }
            }
            return chain.proceed();
        });
        // MiuiHome runs its home-screen gesture (entering recents on swipe-and-hold from home)
        // only when its own Launcher is on top.
        hook(nav.getDeclaredMethod("isLauncherOnTop")).intercept(chain -> {
            if (homeGesture && proxyMode()) return true;
            return chain.proceed();
        });
        hook(nav.getDeclaredMethod("checkAndLauncherHome")).intercept(chain -> {
            logGesture("checkAndLauncherHome(proxy=" + proxyMode() + ")");
            if (!proxyMode()) return chain.proceed();
            // Bringing the Launcher in front is what lets Xiaomi run its own gesture transition, so
            // this stays. The one case it must not run is while Xiaomi is already building the
            // Recents entry for the gesture in progress: a second transition for the same task in
            // the same frame is what shows the wallpaper before Recents under load.
            if (recentsEntryInProgress()) {
                logGesture("checkAndLauncherHome skipped: recents entry in progress");
                return null;
            }
            bringOwnLauncherFront();
            return null;
        });
        hook(nav.getDeclaredMethod("onTouchEvent", MotionEvent.class)).intercept(chain -> {
            MotionEvent ev = (MotionEvent) chain.getArg(0);
            int a = ev.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                gestureSeq++;
                gestureDownAt = SystemClock.uptimeMillis();
                gestureUpAt = 0;
                touching = true;
                // A new navigation gesture is independent of any prior Recents task launch.
                if (launchGestureSeq >= 0) launchGestureSeq = -1;
                boolean atHome = foregroundIsHome();
                homeGesture = atHome && ownLauncher() != null;
                if (homeGesture) bringOwnLauncherFront();
                coldGesture = proxyMode() && !atHome && ownLauncher() == null;
                gestureX = ev.getRawX();
                gestureY = ev.getRawY();
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                touching = false;
                gestureUpAt = SystemClock.uptimeMillis();
                logGesture("touch " + (a == MotionEvent.ACTION_UP ? "UP" : "CANCEL")
                        + " (homeGesture=" + homeGesture + ", cold=" + coldGesture + ")");
                if (homeGesture) {
                    for (long wait : new long[]{120, 280, 480, 800}) {
                        main.postDelayed(this::endHomeGestureIfRested, wait);
                    }
                }
                // Right after MiuiHome restarts its Launcher does not exist yet, and this first swipe cannot
                // be animated. It must still do what was asked: an upward swipe goes home.
                float up = gestureY - ev.getRawY();
                if (coldGesture && a == MotionEvent.ACTION_UP && up > 250 && up > Math.abs(ev.getRawX() - gestureX)) {
                    main.postDelayed(() -> {
                        if (!foregroundIsHome() && !animatingNow()) openRealHome("coldGesture");
                    }, 150);
                }
                coldGesture = false;
            }
            return chain.proceed();
        });
    }

    /** True while a gesture is being animated or any of MiuiHome's window animations is still moving. */
    private static boolean animatingNow() {
        long now = SystemClock.uptimeMillis();
        return (animating && now - animAt < 3000) || now - springAt < 150;
    }

    /**
     * True while Xiaomi is building a Recents entry for the gesture in progress. Derived from the
     * animation type Xiaomi itself reported, so no extra state has to be kept in sync. A HOME
     * transition started from here would contend with that entry.
     */
    private static boolean recentsEntryInProgress() {
        String type = lastAnimType;
        return touching && type != null
                && (type.startsWith("OPEN_APP") || type.startsWith("CLOSE_TO_RECENTS"));
    }

    /** A finished swipe-home leaves MiuiHome's Launcher in front; hand over to the real home. */
    private void hookHomeHandoff() throws Throwable {
        Class<?> wtc = cls("com.android.systemui.shared.recents.system.WindowTransitionCompat");
        Method finish = wtc.getDeclaredMethod("finishTransition",
                boolean.class, boolean.class, boolean.class, int.class);
        hook(finish).intercept(chain -> {
            settled = true;
            Object r = chain.proceed();
            String type = lastAnimType;
            boolean toHome = (Boolean) chain.getArg(0);
            lastAnimType = null;
            animating = false;
            springAt = 0;
            logGesture("finishTransition(toHome=" + toHome + ", type=" + type + ")");
            if (suppressForTaskLaunch()) {
                logGesture("finishTransition ignored: task selection, not a way home");
                return r;
            }
            if (toHome && type != null && type.startsWith("CLOSE_TO_HOME")) {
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
            Activity a = (Activity) chain.getThisObject();
            launcherResumed = true;
            launcherRef = new WeakReference<>(a);
            View decor = a.getWindow().getDecorView();
            hideDesktop(a);
            startWatchdog(a);
            logGesture("BaseLauncher.onResume(prewarming=" + prewarming + ", homeGesture=" + homeGesture + ")");
            decor.getViewTreeObserver().registerFrameCommitCallback(() ->
                    logGesture("BaseLauncher frame committed"));
            if (prewarming) {
                prewarming = false;
                decor.post(() -> openRealHome("prewarm"));
            } else if (!homeGesture) {
                // in front with no gesture behind it: an app above it closed. Nothing of its own to show.
                decor.postDelayed(() -> leaveIfIdle(a, "onResume-idle"), 150);
            }
            return r;
        });
        hook(bl.getDeclaredMethod("onPause")).intercept(chain -> {
            Activity a = (Activity) chain.getThisObject();
            animating = false;
            launcherResumed = false;
            homeGesture = false;
            stopWatchdog(a);
            return chain.proceed();
        });
    }

    /** Leaving recents by any route ends on MiuiHome's empty desktop; go to the real home at once. */
    private void hookLeavingRecents() throws Throwable {
        // Resolve the state references here as well, so a failure in the lifecycle group cannot make
        // this group fail too (one missing method must not report two broken groups).
        Class<?> launcher = cls("com.miui.home.launcher.BaseLauncher");
        Class<?> state = stateClass != null ? stateClass : cls("com.miui.home.launcher.LauncherState");
        Method inState = isInState != null ? isInState : launcher.getMethod("isInState", state);
        stateClass = state;
        isInState = inState;
        Class<?> sm = cls("com.miui.home.launcher.LauncherStateManager");
        hook(sm.getDeclaredMethod("onStateTransitionEnd", stateClass)).intercept(chain -> {
            Object r = chain.proceed();
            Object st = chain.getArg(0);
            Object prev = stableState;
            stableState = st;
            resolveStates();
            if (st != null && st == normalState && prev != null
                    && (prev == overviewState || prev == overviewWindowState)) {
                logGesture("LauncherState(" + prev + " -> " + st + ")");
                Activity a = launcherRef.get();
                if (a != null) main.postDelayed(() -> leaveIfIdle(a, "leavingRecents"), 30);
            }
            return r;
        });
        // Opening a task from Recents passes through the same OVERVIEW→NORMAL state change as
        // closing Recents to home. Bind the suppression to the current gestureSeq so only that
        // task-selection transition is ignored — not a later explicit HOME swipe.
        Class<?> task = cls("com.miui.home.recents.views.TaskView");
        for (Method m : task.getDeclaredMethods()) {
            if (!m.getName().equals("launchTask")) continue;
            hook(m).intercept(chain -> {
                launchingAt = SystemClock.uptimeMillis();
                launchGestureSeq = gestureSeq;
                logGesture("launchTask (launchSeq=" + launchGestureSeq + ")");
                return chain.proceed();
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
            Object r = chain.proceed();
            if (!settled) springAt = SystemClock.uptimeMillis();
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
        int hooked = 0;
        for (String name : new String[]{"SystemWallpaperElement", "LocalWallpaperElement"}) {
            Class<?> c = safeCls("com.miui.home.recents.anim." + name);
            if (c == null) continue;
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals("animTo") && !m.getName().equals("setTo")) continue;
                if (m.getParameterCount() != 1 || m.getParameterTypes()[0] != param) continue;
                hook(m).intercept(chain -> {
                    if (!proxyMode()) return chain.proceed();
                    return chain.proceed(new Object[]{make.newInstance(WALLPAPER_REST, 1.05f, 0.6f)});
                });
                hooked++;
            }
        }
        if (hooked == 0) throw new NoSuchMethodException("wallpaper zoom");
    }

    /**
     * Observes whether MiuiHome's Recents surface currently occupies the screen, for diagnostics. Two
     * listener shapes exist: a method on MiuiHome's own classes taking the framework
     * {@code ViewTreeObserver$InternalInsetsInfo}, or an anonymous implementor of the compat shim
     * taking an {@code InternalInsetsInfoCompat} wrapper (HyperOS 3). Both are covered, and a build
     * matching neither only warns: this group never gates a decision.
     */
    private void hookRecentsVisibility() throws Throwable {
        Class<?> info = safeCls("android.view.ViewTreeObserver$InternalInsetsInfo");
        int hooked = 0;
        for (String owner : new String[]{"com.miui.home.recents.RecentsImpl",
                "com.miui.home.recents.BaseRecentsImpl", "com.miui.home.recents.NavStubView",
                "com.miui.home.recents.GestureStubView"}) {
            Class<?> c = safeCls(owner);
            if (c == null) continue;
            hooked += hookInsetsListener(c);
        }
        // On HyperOS 3 the listener lives in an anonymous implementation of the compat interface.
        for (String owner : new String[]{"com.miui.home.recents.NavStubView",
                "com.miui.home.recents.GestureStubView"}) {
            for (int i = 1; i <= 12; i++) {
                Class<?> c = safeCls(owner + "$" + i);
                if (c == null) continue;
                hooked += hookInsetsListener(c);
            }
        }
        if (hooked == 0) {
            log(Log.WARN, TAG, "recents insets: no listener found (info=" + (info != null) + ")");
        } else {
            log(Log.INFO, TAG, "recents insets: hooked " + hooked + " listener(s)");
        }
    }

    /** Hooks every {@code onComputeInternalInsets} on one class whose single argument is readable. */
    private int hookInsetsListener(Class<?> c) {
        int hooked = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals("onComputeInternalInsets")) continue;
            if (m.getParameterCount() != 1) continue;
            try {
                hook(m).intercept(chain -> {
                    Object r = chain.proceed();
                    Object arg = chain.getArg(0);
                    if (arg != null) {
                        Activity a = launcherRef == null ? null : launcherRef.get();
                        if (a != null) hideDesktopVisible(a, insetsVisible(arg));
                    }
                    return r;
                });
                hooked++;
            } catch (Throwable t) {
                log(Log.WARN, TAG, "recents insets: cannot hook " + c.getName(), t);
            }
        }
        return hooked;
    }

    /** Cache of "how to read a Rect out of an insets object", keyed by the argument's class. */
    private static final java.util.Map<Class<?>, Field[]> insetsReaders = new java.util.HashMap<>();
    private static final Field[] NO_READER = new Field[0];

    /**
     * True when the listener argument carries a non-empty visible-insets rectangle. HyperOS 3 passes a
     * wrapper exposing no getter, so the package-private backing field is read instead. This runs on
     * animation frames, so the route is resolved once per argument class and then reused.
     */
    private static boolean insetsVisible(Object info) {
        try {
            Class<?> k = info.getClass();
            Field[] reader;
            synchronized (insetsReaders) {
                reader = insetsReaders.get(k);
                if (reader == null) {
                    reader = resolveInsetsReader(k);
                    insetsReaders.put(k, reader);
                }
            }
            if (reader == NO_READER) return false;
            if (reader.length == 1) {
                Object v = reader[0].get(info);
                return v instanceof android.graphics.Rect && !((android.graphics.Rect) v).isEmpty();
            }
            Object wrapper = reader[0].get(info);
            if (wrapper == null) return false;
            Object v = reader[1].get(wrapper);
            return v instanceof android.graphics.Rect && !((android.graphics.Rect) v).isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Records whether MiuiHome's Recents surface is currently visible; diagnostics only. */
    private static void hideDesktopVisible(Activity a, boolean visible) {
        recentsVisible = visible;
    }

    /**
     * Picks how to read the visible-insets rectangle out of a listener argument. Either the argument
     * itself has the Rect (framework {@code ViewTreeObserver$InternalInsetsInfo}), or it wraps one in a
     * field and that type has the Rect (HyperOS 3's {@code InternalInsetsInfoCompat.info}).
     *
     * @return one field, or a wrapper field plus the Rect field on its type; an empty array otherwise.
     */
    private static Field[] resolveInsetsReader(Class<?> k) {
        Field direct = findRectField(k);
        if (direct != null) return new Field[]{direct};
        for (Field f : k.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
            Field inner = findRectField(f.getType());
            if (inner == null) continue;
            f.setAccessible(true);
            return new Field[]{f, inner};
        }
        return NO_READER;
    }

    /** The {@code visibleInsets} Rect field of a class, made accessible, or null. */
    private static Field findRectField(Class<?> k) {
        for (String n : new String[]{"visibleInsets", "mVisibleInsets"}) {
            try {
                Field f = k.getDeclaredField(n);
                if (f.getType() != android.graphics.Rect.class) continue;
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
                // try the next name
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- state

    private static Application currentApplication() {
        try {
            return (Application) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    /** The default home's package, or null when it cannot be told. */
    private static String currentHome() {
        long now = SystemClock.uptimeMillis();
        if (now - homeCacheAt < 1500) return homeCache;
        String home = null;
        try {
            ComponentName cn = (ComponentName) currentDefaultHome.invoke(null);
            home = cn == null ? null : cn.getPackageName();
        } catch (Throwable t) {
            // unknown
        }
        homeCache = home;
        homeCacheAt = now;
        return home;
    }

    /** True while another launcher is the default home and MiuiHome only hosts gestures and recents. */
    private static boolean proxyMode() {
        String home = currentHome();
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
     * A swipe up from the home screen that did not end in recents leaves MiuiHome's Launcher in front.
     * Return to the real launcher once the gesture is no longer in recents or animating.
     */
    private void endHomeGestureIfRested() {
        Activity a = launcherRef.get();
        if (!homeGesture || touching || a == null) return;
        if (inOverview(a)) {
            homeGesture = false;
            return;
        }
        if (animatingNow()) return;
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

    /** True when the real home screen, not an app, is what the finger is swiping up from. */
    @SuppressWarnings("deprecation")
    private static boolean foregroundIsHome() {
        try {
            ActivityManager am = (ActivityManager) currentApplication().getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningTaskInfo> t = am.getRunningTasks(1);
            if (t == null || t.isEmpty() || t.get(0).topActivity == null) return false;
            String home = currentHome();
            return home != null && proxyMode() && home.equals(t.get(0).topActivity.getPackageName());
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * True while HOME hand-off must ignore the Recents task-selection transition.
     * Cleared when a newer navigation gesture starts.
     */
    private static boolean suppressForTaskLaunch() {
        return launchGestureSeq >= 0 && gestureSeq <= launchGestureSeq;
    }

    /** True when MiuiHome's Launcher is in front with nothing of its own going on. */
    private static boolean idleInFront(Activity a) {
        long now = SystemClock.uptimeMillis();
        if (!launcherResumed || a.isDestroyed() || !proxyMode() || touching || animatingNow() || prewarming
                || suppressForTaskLaunch() || now - recentsAt < 1500) return false;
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
        if (idleInFront(a)) openRealHome(reason);
    }

    /** MiuiHome's own desktop must not show; only its recents UI is wanted. */
    private static void hideDesktop(Activity a) {
        int id = a.getResources().getIdentifier("shortcut_menu_layer", "id", a.getPackageName());
        View v = id == 0 ? null : a.findViewById(id);
        if (v == null || v.getTag(id) != null) return;
        v.setTag(id, Boolean.TRUE);
        Method transitionAlpha;
        try {
            transitionAlpha = View.class.getMethod("setTransitionAlpha", float.class);
        } catch (Throwable t) {
            transitionAlpha = null;
        }
        final Method ta = transitionAlpha;
        boolean[] hidden = {false};
        v.getViewTreeObserver().addOnPreDrawListener(() -> {
            boolean proxy = proxyMode();
            if (proxy != hidden[0]) {
                hidden[0] = proxy;
                try {
                    if (ta != null) ta.invoke(v, proxy ? 0f : 1f);
                    else v.setAlpha(proxy ? 0f : 1f);
                } catch (Throwable t) {
                    v.setAlpha(proxy ? 0f : 1f);
                }
            }
            return true;
        });
    }

    // ---------------------------------------------------------------- getting home

    /**
     * Backstop for any way MiuiHome's Launcher can end up in front with nothing to show that the direct
     * routes above missed. Runs only while it is in front.
     */
    private void startWatchdog(Activity a) {
        View decor = a.getWindow().getDecorView();
        Runnable old = (Runnable) decor.getTag(WATCHDOG_TAG);
        if (old != null) decor.removeCallbacks(old);
        int[] strikes = {0};
        Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (a.isDestroyed() || !launcherResumed || launcherRef.get() != a) return;
                if (idleInFront(a)) {
                    if (++strikes[0] >= WATCHDOG_STRIKES) {
                        strikes[0] = 0;
                        openRealHome("watchdog");
                    }
                } else {
                    strikes[0] = 0;
                }
                decor.postDelayed(this, WATCHDOG_MS);
            }
        };
        decor.setTag(WATCHDOG_TAG, tick);
        decor.postDelayed(tick, WATCHDOG_MS);
    }

    private static void stopWatchdog(Activity a) {
        View decor = a.getWindow().getDecorView();
        Runnable old = (Runnable) decor.getTag(WATCHDOG_TAG);
        if (old != null) decor.removeCallbacks(old);
    }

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
            ActivityOptions.class.getMethod("setDisableStartingWindow", boolean.class).invoke(o, true);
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
        long now = SystemClock.uptimeMillis();
        long base = gestureUpAt > 0 ? gestureUpAt : gestureDownAt;
        long dt = base > 0 ? now - base : -1;
        Log.i(TAG, "[g#" + gestureSeq + (dt >= 0 ? " +" + dt + "ms" : "") + "] " + msg);
    }

    private void openRealHome(String reason) {
        if (!"prewarm".equals(reason) && foregroundIsHome()) {
            logGesture("openRealHome(" + reason + ") skipped: real home already foreground");
            return;
        }
        synchronized (Module.class) {
            long now = SystemClock.uptimeMillis();
            if (now - lastHomeStart < DEDUPE_MS) {
                logGesture("openRealHome(" + reason + ") deduped");
                return;
            }
            lastHomeStart = now;
        }
        try {
            Application app = currentApplication();
            homeCacheAt = 0;
            ComponentName home = (ComponentName) currentDefaultHome.invoke(null);
            if (app == null || home == null || MIUI_HOME.equals(home.getPackageName())
                    || isSetupOrResolver(home.getPackageName())) {
                logGesture("openRealHome(" + reason + ") aborted: home=" + home);
                return;
            }
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .setComponent(home)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                            | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            logGesture("openRealHome(" + reason + ") -> startActivity(" + home.flattenToShortString() + ")");
            app.startActivity(i, noAnimation(app).toBundle());
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "openRealHome(" + reason + ") failed", t);
        }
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
                    Settings.Global.putInt(cr, WANTS, 1);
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
            Settings.Global.putInt(cr, WANTS, 1);
        } else if (Settings.Global.getInt(cr, WANTS, 0) == 1 && !home.equals(last)) {
            log(Log.INFO, TAG, "default home changed to " + home + ", restoring gesture navigation");
            Settings.Global.putInt(cr, FSG, 1);
            restored = true;
        }
        Settings.Global.putString(cr, LAST_HOME, home);
        return restored;
    }
}
