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

    /**
     * Which of Xiaomi's three independent operations a gesture is doing. A Recents gesture must never
     * reach a HOME hand-over, so the kind - not a wall-clock window - decides what callbacks do.
     */
    private static final int KIND_NONE = 0;
    /** Finger down on an app or on the real home, end state unknown yet. */
    private static final int KIND_APP = 1;
    /** Finger down on MiuiHome's own (hidden) desktop: swipe-up may enter Recents. */
    private static final int KIND_HOME_DESKTOP = 2;
    /** Swipe-up is opening Recents (from an app or from the desktop). */
    private static final int KIND_RECENTS_ENTER = 3;
    /** Recents is being dismissed vertically back to HOME. */
    private static final int KIND_RECENTS_DISMISS = 4;
    /** A task in Recents was selected: an app is launching, not HOME. */
    private static final int KIND_TASK_SELECT = 5;
    /** An explicit swipe/tap HOME: only this one may hand over to the real launcher. */
    private static final int KIND_HOME_HANDOVER = 6;
    /** Gesture started on Xiaomi's own Recents screen (card drag, dismiss swipe, task tap). */
    private static final int KIND_RECENTS_HOLD = 7;

    /** How far the Recents UI has got. Recents outlives one touch, so this is not reset on ACTION_UP. */
    private static final int PHASE_IDLE = 0;
    private static final int PHASE_ENTERING = 1;
    /** Recents is on screen and settled. */
    private static final int PHASE_HOLDING = 2;
    /** Leaving Recents (task selection, vertical dismiss, back). */
    private static final int PHASE_DISMISSING = 3;

    private static volatile int gestureSeq;
    private static volatile long gestureDownAt;
    private static volatile long gestureUpAt;
    private static volatile boolean touching;
    /** The gesture started on the actual third-party HOME screen, not on an app. */
    private static volatile boolean gestureFromRealHome;
    /** MiuiHome must answer isLauncherOnTop() for this gesture; kept for the whole Recents gesture. */
    private static volatile boolean recentsEligible;
    private static volatile int gestureKind = KIND_NONE;
    /**
     * Where the gesture started, decided once on ACTION_DOWN and never overwritten afterwards. The
     * animation type only <em>refines</em> {@link #gestureKind} from this origin: Xiaomi reports
     * CLOSE_TO_RECENTS for a swipe-up that ends on the desktop, and OPEN_APP for an icon launch from
     * the desktop, so the animation type alone cannot say which of the three operations is running.
     */
    private static volatile int gestureOrigin = KIND_NONE;

    private static volatile int recentsPhase = PHASE_IDLE;
    /** Gesture that opened Recents; survives ACTION_UP, cleared once the Recents UI is gone. */
    private static volatile int recentsGestureSeq;
    /** True once MiuiHome's Recents UI reported visible insets during the current entry. */
    private static volatile boolean recentsVisible;
    /**
     * Gesture sequence when TaskView.launchTask() was called. Preserves TASK_SELECT precedence:
     * a subsequent setWindowAnimType(OPEN_APP) from the same gesture must not reclassify the
     * transition as RECENTS_ENTER and risk a HOME hand-over during the app launch.
     */
    private static volatile int taskSelectSeq = -1;
    /** Recents dismissal whose HOME hand-over is still owed. */
    private static volatile boolean dismissPendingHome;
    private static volatile int dismissGestureSeq = -1;

    /**
     * Animation metadata of one transition, owned by the newest transition rather than by the newest
     * touch. {@link #transitionSeq} records which gesture asked for it (diagnostics and operation
     * decisions); {@link #animGen} records which transition it is. Only the finish of the transition
     * that currently owns {@link #animGen} clears the animation flags, so a superseded transition can
     * never leave {@link #animating} set and block every later hand-over.
     */
    private static volatile String lastAnimType;
    private static volatile int transitionSeq = -1;
    private static volatile int transitionKind = KIND_NONE;
    private static volatile long transitionStartedAt;
    /** Identity of the newest transition; bumped when a transition starts. */
    private static volatile int animGen;
    private static volatile boolean animating;
    private static volatile long animAt;
    private static volatile long springAt;
    private static volatile boolean settled = true;
    /** Recents entry whose settle has not been observed yet; cleared by that entry's own finish. */
    private static volatile int recentsEntrySeq = -1;
    private static Object stableState;
    // MiuiHome's launcher
    private static volatile boolean launcherResumed;
    private static WeakReference<Activity> launcherRef = new WeakReference<>(null);
    private static volatile boolean prewarming;
    private static boolean coldGesture;
    private static float gestureX, gestureY;
    private static volatile boolean foregroundIsHomeCache;
    private static volatile long foregroundIsHomeAt = Long.MIN_VALUE;
    private static final long FOREGROUND_TTL_MS = 400;
    private static Method getLauncher;
    private static boolean prewarmArmed;
    /** Consecutive unknown foreground queries; after a few, the next call re-queries unconditionally. */
    private static volatile int unknownForeground;

    // The foreground tri-state. An unknown answer is never treated as "MiuiHome is visible".
    private static final int FG_HOME = 0;
    private static final int FG_OTHER = 1;
    private static final int FG_UNKNOWN = 2;
    /**
     * The foreground is the HOME package the current request was sent to. Distinguished from
     * FG_OTHER because only this one proves that the hand-over reached the intended target.
     */
    private static final int FG_TARGET_HOME = 3;

    /** Records the gesture sequence for which the call site stack was last logged (bounds log volume). */
    private static volatile int checkHomeCallSiteSeq = -1;
    // reflection for the Recents visibility insets
    private static java.lang.reflect.Field visibleInsetsField;
    private static Method rectEmpty;

    // hand-off to the real launcher
    private static long lastHomeStart;
    private static final long HOME_MIN_SPACING_MS = 120;
    /**
     * Lifecycle of one HOME request: created, submitted, MiuiHome confirmed gone, settled, or given up.
     * startActivity() returning only means SUBMITTED; only a Launcher pause proves the hand-over took
     * the screen away from MiuiHome.
     */
    private static final int HOME_NONE = 0;
    private static final int HOME_REQUESTED = 1;
    private static final int HOME_SUBMITTED = 2;
    private static final int HOME_RELINQUISHED = 3;
    private static final int HOME_SETTLED = 4;
    private static final int HOME_TIMED_OUT = 5;
    private static volatile int homeRequestState = HOME_NONE;
    /**
     * A HOME request belongs to the gesture sequence that produced it. One gesture asks for HOME
     * several times (setWindowAnimType, finishTransition, rest checks); only the first is issued.
     * A newer gesture, a relinquished MiuiHome or a timed-out request clears the marker, so the
     * module can never stay "pending" forever.
     */
    private static volatile int homeReqSeq = -1;
    /** When the current HOME request was submitted; used for the de-dupe spacing. */
    private static volatile long homeReqSubmittedAt;
    /** Reason of the current HOME request; diagnostics only. */
    private static volatile String homeReqReason;
    /**
     * Component the current HOME request asked for. Success is judged against this exact target:
     * a foreground that is merely "not MiuiHome" does not prove the default HOME took over.
     */
    private static volatile ComponentName homeReqTarget;
    private static volatile int homeReqTries;
    private static final int HOME_MAX_TRIES = 2;
    private static final long HOME_WATCHDOG_MS = 900;
    /** Bounded number of times a swipe-HOME watchdog re-arms itself while the gesture is settling. */
    private static final int HOME_WATCHDOG_MAX_REARM = 3;
    /** Bumped whenever a HOME request ends; pending watchdog callbacks compare it and drop themselves. */
    private static volatile int homeGen;
    /**
     * Generation of the HOME request whose hand-over is still owed: the real launcher is expected to
     * take the screen and MiuiHome has not confirmed it yet (see {@link #homeOwed}). Set when the
     * request is issued, cleared by the first authoritative event for it. Unlike the watchdog it does
     * not expire: if every timer path missed it (a long animation under load), the next event for
     * this process - MiuiHome resuming, a new gesture, the next state transition - still owns it, so
     * the user cannot be left staring at the wallpaper with no hand-over pending. It is only a marker,
     * never a timer: issuing the request stays bounded by HOME_MAX_TRIES.
     */
    private static volatile int owedHomeGen = -1;
    /** True while a HOME hand-over is owed and has not yet been confirmed or abandoned. */
    private static volatile boolean homeOwed;
    private static volatile long homeChangedAt;
    private static boolean watching;
    /** Counter bumped when the default home changes; diagnostics only. */
    private static volatile int defaultHomeGen;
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
    /** ag_transition: 0 = let the system animate the HOME hand-over, 1 = use the instant transition. */
    private static volatile boolean instantHandover;

    private static volatile int hooksOk, hooksAll;
    private ClassLoader cl;
    private final Handler main = new Handler(Looper.getMainLooper());

    // endHomeGestureIfRested self-rescheduling state
    private static final long[] REST_DELAYS = {120, 280, 480, 800};
    private static volatile int restCheckSeq;
    /** Bounded settle poll for a Recents dismissal whose LauncherState event may be late or missing. */
    private static final long[] DISMISS_POLL_MS = {48, 96, 160, 260, 400};
    /** How often an exhausted dismiss poll schedule may be restarted before it resolves with evidence. */
    private static final int DISMISS_POLL_MAX_RETRIES = 3;
    /** Restarts used by the current dismissal; reset by markDismissPending(). */
    private static volatile int dismissPollRetries;
    /**
     * True while a pending dismissal is waiting for Xiaomi's LauncherState event (the primary
     * mechanism) instead of the fallback poll. Tells the two completion paths apart in the logs.
     */
    private static volatile boolean dismissAwaitingState;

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
                // 0 (default): let the system animate the HOME hand-over. 1: instant swap.
                instantHandover = Settings.Global.getInt(app.getContentResolver(), "ag_transition", 0) == 1;
            }
        } catch (Throwable ignored) {}
        Status.serveWhenReady("system", new Status.Source() {
            @Override
            public void describe(android.os.Bundle b) {
                b.putString("hooks", hooksOk + "/" + hooksAll);
                b.putString("home", currentHome());
                b.putBoolean("hosting", proxyMode());
                b.putString("gesture", kindName(gestureKind));
                b.putString("recents", phaseName());
                b.putString("handover", homeStateName());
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
            String type = t == null ? null : t.toString();
            if (type != null) {
                long now = SystemClock.uptimeMillis();
                // This animation is the newest transition: it becomes the one that owns the shared
                // animation flags, whatever gesture started it. Transition ownership - not touch order
                // - is what lets finishTransition() clear the state for good.
                animGen++;
                lastAnimType = type;
                transitionSeq = gestureSeq;
                transitionStartedAt = now;
                animating = true;
                animAt = now;
                settled = false;
                // TASK_SELECT has precedence: launchTask() already classified this gesture as an app
                // launch, and a subsequent OPEN_APP from the same gesture must not reclassify it as
                // RECENTS_ENTER (that would risk a HOME hand-over while the app launch).
                boolean taskSelectActive = taskSelectSeq == gestureSeq;
                if (type.startsWith("OPEN_APP") || type.startsWith("CLOSE_TO_RECENTS")) {
                    if (taskSelectActive && gestureKind == KIND_TASK_SELECT) {
                        if (DEBUG) logGesture("setWindowAnimType(" + type + ") - keeping TASK_SELECT precedence");
                    } else if (gestureOrigin == KIND_HOME_DESKTOP) {
                        // The gesture started on the real home screen, so this is its app launch (or a
                        // swipe that ends on the desktop), not a Recents entry: the origin decides, not
                        // the animation type. Kind stays as ACTION_DOWN set it and no Recents phase is
                        // opened, so nothing downstream can mistake this for a Recents gesture.
                        if (DEBUG) logGesture("setWindowAnimType(" + type + ") - from the home desktop, keeps "
                                + kindName(gestureKind));
                    } else {
                        // Entering Recents from an app. Xiaomi's Recents implementation asks isLauncherOnTop()
                        // while this runs, so eligibility must stay valid for the whole Recents gesture: it is
                        // NOT cleared here any more (homeGesture used to be, which is what broke it).
                        gestureKind = KIND_RECENTS_ENTER;
                        transitionKind = KIND_RECENTS_ENTER;
                        recentsEntrySeq = gestureSeq;
                        if (recentsPhase == PHASE_IDLE) {
                            recentsPhase = PHASE_ENTERING;
                            recentsGestureSeq = gestureSeq;
                            recentsVisible = false;
                        }
                        recentsEligible = recentsEligible || proxyMode();
                    }
                } else if (type.startsWith("CLOSE_TO_HOME")) {
                    // Only a gesture that is not inside Recents can be an explicit HOME swipe; a
                    // gesture started on the home desktop keeps its origin so its own app launch
                    // is never re-read as a HOME hand-over.
                    boolean fromRecentsHold = recentsPhase == PHASE_HOLDING || gestureOrigin == KIND_RECENTS_HOLD;
                    if (taskSelectActive || fromRecentsHold) {
                        if (DEBUG) logGesture("setWindowAnimType(CLOSE_TO_HOME) - keeping "
                                + kindName(gestureKind));
                    } else {
                        gestureKind = KIND_HOME_HANDOVER;
                        transitionKind = KIND_HOME_HANDOVER;
                    }
                } else {
                    // Conservative: unknown animation types are classified as APP, never as RECENTS.
                    transitionKind = KIND_APP;
                }
                if (DEBUG) logGesture("setWindowAnimType(" + type + ") gen=" + animGen);
            }
            Object r = chain.proceed();
            if (type != null && type.startsWith("CLOSE_TO_HOME") && proxyMode()) {
                // Never launch HOME from here: Xiaomi is still building its own transition for this
                // gesture, and a second activity transition contending with it is what exposed the
                // wallpaper. The finish of this transition (or the watchdog armed here) hands over.
                trace("CLOSE_TO_HOME armed the home hand-over watchdog");
                armHomeWatchdog("setWindowAnimType");
            }
            return r;
        });
        // MiuiHome runs its home-screen gesture (entering recents on swipe-and-hold from the real
        // home) only when its own Launcher is on top. Eligibility belongs to the gesture, not to the
        // animation type: it is set on ACTION_DOWN and cleared once the gesture really finishes.
        hook(nav.getDeclaredMethod("isLauncherOnTop")).intercept(chain -> {
            if (recentsEligible && proxyMode()) {
                trace("isLauncherOnTop -> true (recents host)");
                return true;
            }
            return chain.proceed();
        });
        // Xiaomi asks this when a gesture decides whether its own Launcher has to be brought in front
        // before an animation can run. The module no longer starts a competing HOME transition here
        // (that intent races the transition being prepared and showed the wallpaper before Recents).
        // It only runs the original and logs every invocation individually in diagnostic mode, with
        // bounded stack logging (once per gesture sequence to bound log volume).
        hook(nav.getDeclaredMethod("checkAndLauncherHome")).intercept(chain -> {
            Object r = chain.proceed();
            if (DEBUG) {
                int callSiteSeq = checkHomeCallSiteSeq;
                logGesture("checkAndLauncherHome returned " + r + " (proxy=" + proxyMode()
                        + ", launcherResumed=" + launcherResumed + ", recents=" + phaseName()
                        + ", gestureKind=" + kindName(gestureKind)
                        + ", lookup=" + launcherLookupName()
                        + ", animations=" + recentsAnimationsRunning() + ")");
                // Only log the stack once per gesture sequence to bound log volume.
                if (callSiteSeq != gestureSeq) {
                    checkHomeCallSiteSeq = gestureSeq;
                    logCallSite("checkAndLauncherHome");
                }
            }
            return r;
        });
        hook(nav.getDeclaredMethod("onTouchEvent", MotionEvent.class)).intercept(chain -> {
            MotionEvent ev = (MotionEvent) chain.getArg(0);
            int a = ev.getActionMasked();
            boolean down = a == MotionEvent.ACTION_DOWN;
            // Only binder-free bookkeeping here. isLauncherOnTop() reads recentsEligible while the
            // original handler runs below, so it must be set before proceed(); the foreground lookup
            // is answered from the cache (at most one getRunningTasks, and only when it is stale).
            coldGesture = false;
            if (down) {
                gestureSeq++;
                gestureDownAt = SystemClock.uptimeMillis();
                gestureUpAt = 0;
                touching = true;
                gestureX = ev.getRawX();
                gestureY = ev.getRawY();
                // A new touch also takes over the animation state: the previous gesture's transition
                // can no longer be the one that owns it, so a late finish of that transition must not
                // clear or arm anything for this gesture. The newest transition (animGen) still owns
                // the animation flags themselves, so nothing here makes animating() go false early.
                lastAnimType = null;
                settled = true;
                // One currentHome() evaluation per gesture: reuse the package for the proxy check and
                // the foreground cache lookup instead of resolving the default home three times.
                String home = currentHome();
                long t = DEBUG ? SystemClock.elapsedRealtimeNanos() : 0;
                boolean proxy = proxyModeWith(home);
                ownLauncher(); // refresh launcherState (LAUNTER_FOUND / LAUNTER_MISSING / LAUNTER_UNKNOWN)
                boolean launcherExists = launcherState == LAUNTER_FOUND;
                boolean launcherDefinitelyMissing = launcherState == LAUNTER_MISSING;
                // gestureFromRealHome requires positive evidence of a launcher: only FOUND counts.
                // UNKNOWN must never be interpreted as FOUND.
                gestureFromRealHome = proxy && launcherExists && foregroundIsHomeCached(home);
                // The origin is decided here, once, and nothing afterwards may overwrite it: it is
                // what tells an app launch from the desktop apart from a Recents entry later on.
                gestureOrigin = recentsPhase == PHASE_HOLDING ? KIND_RECENTS_HOLD
                        : (gestureFromRealHome ? KIND_HOME_DESKTOP : KIND_APP);
                // A fresh gesture owns its own state: nothing from the previous one may leak in.
                // Recents eligibility is derived from where this gesture starts; it is deliberately
                // NOT cleared by CLOSE_TO_RECENTS/LOSE_TO_RECENTS, because Xiaomi's Recents path asks
                // isLauncherOnTop() after that animation type is chosen.
                recentsEligible = gestureFromRealHome;
                gestureKind = gestureFromRealHome ? KIND_HOME_DESKTOP : KIND_APP;
                if (!gestureFromRealHome) dismissPendingHome = false; // not a HOME hand-over
                // A new gesture starts with a fresh HOME-request budget, so a stale request can never
                // suppress it, while attempts per gesture and per request stay bounded.
                homeReqTries = 0;
                // coldGesture only when the launcher is DEFINITELY missing (MISSING), not UNKNOWN:
                // an unknown launcher must not be treated as definitely missing.
                coldGesture = proxy && !gestureFromRealHome && launcherDefinitelyMissing;
                if (DEBUG) logGesture("touch DOWN t=" + gestureDownAt
                        + " (fromRealHome=" + gestureFromRealHome
                        + ", cold=" + coldGesture + ", recents=" + phaseName()
                        + ", lookup=" + launcherLookupName()
                        + ", resumed=" + launcherResumed + ")");
            }
            trace("original onTouchEvent enter");
            Object r = chain.proceed();
            if (down) {
                // MiuiHome's Launcher is brought in front by Xiaomi's own code when this gesture needs
                // it as the Recents host (checkAndLauncherHome / startRecentsActivity). The module
                // deliberately does NOT start it here: a second home-task activity start submitted
                // before Xiaomi's RecentsAnimation is created contends with that transition, gets
                // dropped under load, and leaves the wallpaper or MiuiHome's desktop visible while the
                // native Recents animation is skipped. Keeping the Launcher alive (hookFallbackHome)
                // and hiding its desktop (hideDesktop) is all that is needed.
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                afterTouchUp(ev);
            }
            return r;
        });
    }

    private void afterTouchUp(MotionEvent ev) {
        touching = false;
        gestureUpAt = SystemClock.uptimeMillis();
        boolean up = ev.getActionMasked() == MotionEvent.ACTION_UP;
        if (DEBUG) logGesture("touch " + (up ? "UP" : "CANCEL") + " t=" + gestureUpAt
                + " (fromRealHome=" + gestureFromRealHome + ", cold=" + coldGesture
                + ", kind=" + kindName(gestureKind) + ", recents=" + phaseName() + ")");
        // From the real home a swipe-up goes to Recents. Only a gesture that produced no Recents may
        // turn into a HOME hand-over, and then only from positive evidence (see RestCheck / finishTransition).
        if (gestureFromRealHome) {
            if (recentsPhase == PHASE_IDLE) {
                scheduleRestCheck();
            } else {
                // Recents is being entered: keep MiuiHome eligible as the host for the whole transition,
                // not just while the finger is down. Xiaomi asks isLauncherOnTop() during it.
                recentsEligible = recentsEligible || proxyMode();
                // The Recents gesture owns the screen from here; a later fade-out that does reach the
                // real home already records its own dismissal evidence.
                gestureFromRealHome = false;
            }
        } else if (isRecentsKind(gestureKind)) {
            // A touch inside Recents (tapping nothing, dragging a card): it cannot be a HOME gesture.
            gestureKind = recentsPhase == PHASE_HOLDING ? KIND_RECENTS_ENTER : gestureKind;
        }
        // Right after MiuiHome restarts its Launcher does not exist yet, and this first swipe cannot
        // be animated. It must still do what was asked: an upward swipe goes home.
        float rise = gestureY - ev.getRawY();
        if (coldGesture && up && rise > 0 && rise > Math.abs(ev.getRawX() - gestureX)) {
            main.postDelayed(() -> {
                String home = currentHome();
                if (!foregroundIsHomeWith(home) && !animatingNow()) openRealHome("coldGesture");
            }, 0);
        }
        coldGesture = false;
        // A hand-over owed marker from a prior dismissal is still alive: every gate that should
        // have cleared it on completion now respects owedHomeGen (see finishTransition, onResume).
    }

    /** True while the current transition is still settling, including Xiaomi's spring tail. */
    private static boolean animatingNow() {
        long now = SystemClock.uptimeMillis();
        if (now - springAt < 150) return true;
        if (recentsAnimationsRunning()) return true;
        return animating && now - animAt < 3000;
    }

    /**
     * A finished transition is the only place that knows which operation just completed. Ownership
     * of the shared animation state follows the <em>newest transition</em> ({@link #animGen}), not the
     * newest touch: a callback from a superseded transition changes nothing and decides nothing, while
     * the newest transition always clears the state it set - otherwise {@link #animating} would stay
     * true forever and every later hand-over would stay blocked. Operation decisions (Recents hold,
     * dismissal, HOME) are taken from the same pre-{@code proceed()} snapshot the flags are cleared
     * with, so they cannot mix two gestures' state.
     */
    private void hookHomeHandoff() throws Throwable {
        Class<?> wtc = cls("com.android.systemui.shared.recents.system.WindowTransitionCompat");
        Method finish = wtc.getDeclaredMethod("finishTransition",
                boolean.class, boolean.class, boolean.class, int.class);
        hook(finish).intercept(chain -> {
            // Snapshot ALL transition metadata BEFORE invoking the original. These are shared mutable
            // state that another callback (setWindowAnimType, launchTask) can change while the original
            // is executing - reading them after proceed() could see a different gesture's state.
            boolean toHome = (Boolean) chain.getArg(0);
            boolean arg1 = (Boolean) chain.getArg(1);
            boolean arg2 = (Boolean) chain.getArg(2);
            int arg3 = (Integer) chain.getArg(3);
            String type = lastAnimType;
            int seq = transitionSeq;
            int kind = transitionKind;
            int gKind = gestureKind;
            int aGen = animGen;
            boolean wasTouching = touching;
            boolean fromRecents = recentsAnimationsRunning() || isRecentsKind(kind)
                    || isRecentsKind(gKind);
            trace("original finishTransition enter");
            Object r = chain.proceed();
            trace("original finishTransition done");
            if (DEBUG) logGesture("finishTransition(toHome=" + toHome + ", b1=" + arg1 + ", b2=" + arg2
                    + ", i3=" + arg3 + ", type=" + type + ", tSeq=" + seq + ", kind=" + kindName(kind)
                    + ", gKind=" + kindName(gKind) + ", recents=" + phaseName()
                    + ", cur=" + gestureSeq + ", gen=" + aGen + "/" + animGen + ", "
                    + transitionTuple() + ")");
            if (aGen != animGen) {
                // A newer transition took the shared animation state over while this one was
                // finishing. It owns the flags now: clearing them here would drop its animation, and
                // deciding anything for this one would fight the newer gesture. The newer
                // transition's own finish is the one that acts.
                if (DEBUG) logGesture("finishTransition superseded by transition gen " + animGen
                        + " (this " + aGen + "), ignoring");
                return r;
            }
            if (!animating && lastAnimType == null && settled) {
                // Second callback for a transition that is already finished: nothing to clear and
                // nothing to decide again (a repeated dismissal mark or HOME request would be a
                // duplicate launch).
                if (DEBUG) logGesture("finishTransition duplicate, already settled");
                return r;
            }
            settled = true;
            lastAnimType = null;
            animating = false;
            springAt = 0;
            if (fromRecents) {
                onRecentsTransitionFinished(toHome, type, seq);
            } else if (toHome && type != null && type.startsWith("CLOSE_TO_HOME")) {
                gestureKind = KIND_HOME_HANDOVER;
                if (DEBUG) logGesture("finishTransition HOME complete");
                openRealHome("finishTransition");
            } else {
                // An ordinary app close (app -> desktop) or a desktop-only transition. Hand back only
                // when the finger is up: a new touch owns the screen and leaveIfIdle re-checks the
                // rest with live state, so nothing here is decided from the snapshot alone.
                if (wasTouching) {
                    if (DEBUG) logGesture("finishTransition-other skipped: a gesture is touching");
                    return r;
                }
                Activity a = launcherRef.get();
                if (a != null) main.post(() -> leaveIfIdle(a, "finishTransition-other"));
            }
            return r;
        });
    }

    /**
     * Recents transition bookkeeping. Entering Recents keeps the surface and never hands over to HOME;
     * dismissing it with a task selection is an application launch; dismissing it vertically is the one
     * case that must reach the real home, and that waits for the desktop state rather than a timer.
     * The gesture origin (set on ACTION_DOWN) is what tells an app launch from the home desktop
     * apart from a Recents entry: Xiaomi reports the same animation types for both.
     */
    private void onRecentsTransitionFinished(boolean toHome, String type, int seq) {
        boolean select = gestureKind == KIND_TASK_SELECT || transitionKind == KIND_TASK_SELECT
                || gestureOrigin == KIND_HOME_DESKTOP;
        boolean enter = type != null
                ? !type.startsWith("CLOSE_TO_HOME") && !type.startsWith("CLOSE_TO_RECENTS")
                : transitionKind == KIND_RECENTS_ENTER;
        if (select) {
            // A task was chosen: an app is launching. That is never a HOME hand-over.
            if (DEBUG) logGesture("finishRecents: task selection, no hand-over");
            // Only clear state if this transition belongs to the gesture in progress: a newer
            // gesture may already own the Recents phase and must not be reset by this callback.
            if (seq == gestureSeq) clearRecentsState();
            return;
        }
        if (recentsPhase == PHASE_ENTERING && (enter || !toHome)) {
            // The Recents UI settled in front of the user: hold it, do not take it away.
            recentsPhase = PHASE_HOLDING;
            recentsEntrySeq = -1;
            if (DEBUG) logGesture("finishRecents: holding Recents (type=" + type + ")");
            return;
        }
        if (toHome && (recentsPhase == PHASE_DISMISSING
                || (recentsPhase == PHASE_ENTERING && (!enter || recentsVisible) && !touching))) {
            // Recents is gone. The hand-over is owed, but it is taken only once Xiaomi's desktop is
            // positively the current state (onStateTransitionEnd), or the settle poll confirms it.
            markDismissPending("finishTransition", seq);
            return;
        }
        if (DEBUG) logGesture("finishRecents: transition finished, keeping Recents state (" + phaseName() + ")");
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
            // A hand-over owed marker from a prior dismissal: if MiuiHome just resumed and there is
            // no finger touching, this is the authoritative moment it confirmed the hand-over succeeded.
            if (!touching && owedHomeGen == homeGen && homeOwed) {
                if (DEBUG) logGesture("onResume: owed hand-over confirmed by MiuiHome resume (gen "
                        + homeGen + ")");
                endHomeRequest(HOME_SETTLED, "onResume");
                homeOwed = false;
                owedHomeGen = -1;
            } else if (!touching && !homeHandoverInFlight()) {
                // Launcher resumed with no finger down and no hand-over still pending: an earlier HOME
                // request has settled. While a hand-over is in flight this must not run, or a second
                // HOME could compete with the one being animated.
                endHomeRequest(HOME_SETTLED, "onResume");
                a.getWindow().getDecorView().postDelayed(() -> leaveIfIdle(a, "onResume-idle"), 150);
            }
            return r;
        });
        hook(bl.getDeclaredMethod("onPause")).intercept(chain -> {
            launcherResumed = false;
            // Anything that was animating on top of the Launcher is over.
            animating = false;
            // Eligibility is per gesture, so a pause caused by a *previous* gesture must not take it
            // away from the gesture that is in progress right now.
            if (!touching) recentsEligible = false;
            // Do not clear the owed HOME marker on a pause: the marker waits for resume/state event,
            // and a cold restart may lose the activity entirely; onResume will re-evaluate it.
            // if (!touching) owedHomeGen = -1;  // <-- removed
            clearRecentsStateIfIdle();
            if (homeRequestState == HOME_SUBMITTED || homeRequestState == HOME_REQUESTED) {
                // MiuiHome lost the foreground - partial evidence that the hand-over moved the screen
                // away from it. This is NOT sufficient proof the intended HOME target is visible: only
                // the watchdog's target-specific check (FG_TARGET_HOME) confirms the hand-over took.
                if (DEBUG) logGesture("onPause: MiuiHome lost foreground (home request was "
                        + homeStateName() + ", target=" + (homeReqTarget == null ? "null"
                        : homeReqTarget.flattenToShortString()) + ")");
                endHomeRequest(HOME_RELINQUISHED, "onPause: miuihome left foreground");
            }
            // MiuiHome is leaving the foreground: an app or the real launcher is taking over. Force
            // the next gesture's foreground check to re-query instead of trusting a stale cache.
            foregroundIsHomeAt = Long.MIN_VALUE;
            return chain.proceed();
        });
    }

    /**
     * Launcher state changes are the most reliable in-module evidence of what MiuiHome is showing.
     * Only a transition into NORMAL from Recents means the desktop is (again) the visible surface, and
     * that is the one moment at which a Recents dismissal may be handed over to the real home.
     */
    private void hookLeavingRecents() throws Throwable {
        Class<?> sm = cls("com.miui.home.launcher.LauncherStateManager");
        hook(sm.getDeclaredMethod("onStateTransitionEnd", stateClass)).intercept(chain -> {
            Object st = chain.getArg(0);
            // Snapshot before the original runs: Xiaomi may fan out to other state listeners that land
            // here re-entrantly, and this callback must compare against the state it replaced.
            Object prev = stableState;
            stableState = st;
            Object r = chain.proceed();
            Object now = st;
            resolveStates();
            boolean wasRecents = prev == overviewState || prev == overviewWindowState;
            if (DEBUG) logGesture("LauncherState(" + stateName(prev) + " -> " + stateName(now) + ")"
                    + " recents=" + phaseName() + ", dismissPending=" + dismissPendingHome
                    + ", gKind=" + kindName(gestureKind));
            if (now == normalState) {
                if (recentsPhase != PHASE_IDLE) {
                    // Xiaomi's Recents has settled on its hidden desktop.
                    if (dismissPendingHome && !inHomeHandoverLimbo()) {
                        handOverNow("leavingRecents");
                    } else if (!dismissPendingHome) {
                        if (DEBUG) logGesture("LauncherState NORMAL: recents gone, nothing owed");
                        clearRecentsState();
                    }
                } else if (wasRecents) {
                    Activity a = launcherRef.get();
                    if (a != null) main.post(() -> leaveIfIdle(a, "leavingRecents"));
                }
            }
            return r;
        });
        // Selecting a task is an application launch, never a HOME request. The kind is bound to the
        // gesture so the finish of that launch cannot be mistaken for a Recents dismissal, while a
        // genuinely new gesture simply replaces it.
        Class<?> task = cls("com.miui.home.recents.views.TaskView");
        for (Method m : task.getDeclaredMethods()) {
            if (!m.getName().equals("launchTask")) continue;
            hook(m).intercept(chain -> {
                gestureKind = KIND_TASK_SELECT;
                transitionKind = KIND_TASK_SELECT;
                transitionSeq = gestureSeq;
                taskSelectSeq = gestureSeq;
                dismissPendingHome = false;
                recentsPhase = PHASE_DISMISSING;
                // An app launch takes the foreground away from the real launcher; the next gesture must
                // re-query rather than trust the previous home-foreground snapshot.
                noteForegroundOther();
                if (DEBUG) logGesture("launchTask enter (g#" + gestureSeq + ")");
                try {
                    Object result = chain.proceed();
                    if (DEBUG) logGesture("launchTask completed (g#" + gestureSeq + ")");
                    return result;
                } catch (Throwable t) {
                    if (DEBUG) logGesture("launchTask failed: " + t.getClass().getSimpleName());
                    throw t;
                }
            });
        }
        // Recents asked for by a key or shortcut, with no gesture: not a HOME hand-over either.
        Class<?> och = safeCls("com.miui.home.recents.OverviewCommandHelper");
        if (och != null) {
            for (Method m : och.getDeclaredMethods()) {
                if (!m.getName().equals("onOverviewToggle") && !m.getName().equals("onOverviewShown")) continue;
                hook(m).intercept(chain -> {
                    if (touching) {
                        // Recorded inside an ongoing gesture (a tap through Recents): that gesture's kind
                        // and eligibility are already correct, so do not overwrite them.
                        return chain.proceed();
                    }
                    gestureKind = KIND_RECENTS_ENTER;
                    recentsPhase = PHASE_ENTERING;
                    recentsGestureSeq = gestureSeq;
                    recentsVisible = false;
                    recentsEligible = recentsEligible || proxyMode();
                    return chain.proceed();
                });
            }
        }
    }

    /**
     * MiuiHome's Recents UI reports its own visibility through the internal insets it computes each
     * frame. That - not anything from another process - is the evidence used to tell "Recents is on
     * screen" from "only the hidden desktop is showing".
     */
    private void hookRecentsVisibility() throws Throwable {
        int hooked = 0;
        String[] names = {"com.miui.home.recents.RecentsImpl", "com.miui.home.recents.BaseRecentsImpl",
                "com.miui.home.recents.NavStubView"};
        for (String name : names) {
            Class<?> c = safeCls(name);
            if (c == null) continue;
            for (Method m : c.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (p.length != 1 || !m.getName().equals("onComputeInternalInsets")
                        || !"android.view.ViewTreeObserver$InternalInsetsInfo".equals(p[0].getName())) {
                    continue;
                }
                hook(m).intercept(chain -> {
                    Object r = chain.proceed();
                    // No extra clock read on animation frames unless a Recents gesture is in flight.
                    if (recentsPhase == PHASE_IDLE) return r;
                    if (visibleInsetsNonEmpty(chain.getArg(0)) && !recentsVisible) {
                        recentsVisible = true;
                        if (DEBUG) logGesture("recents insets visible (" + phaseName() + ")");
                    }
                    return r;
                });
                hooked++;
            }
        }
        if (hooked == 0) throw new NoSuchMethodException("recents insets");
    }

    private static boolean visibleInsetsNonEmpty(Object info) {
        if (info == null) return false;
        try {
            if (visibleInsetsField == null) {
                visibleInsetsField = info.getClass().getField("visibleInsets");
            }
            return !isEmptyRect(visibleInsetsField.get(info));
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isEmptyRect(Object rect) {
        if (rect == null) return true;
        try {
            if (rectEmpty == null) rectEmpty = android.graphics.Rect.class.getMethod("isEmpty");
            return (Boolean) rectEmpty.invoke(rect);
        } catch (Throwable t) {
            return true; // an unknown rectangle is not evidence either way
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
            defaultHomeGen++;
            // Default HOME changed: re-apply the desktop alpha now, on this event, instead of on every
            // pre-draw frame (the old listener did the same work once per defaultHomeGen change anyway).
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
        if (a == null) return true;
        try {
            resolveStates();
            if (overviewState == null) return true;
            return (Boolean) isInState.invoke(a, overviewState)
                    || (Boolean) isInState.invoke(a, overviewWindowState);
        } catch (Throwable t) {
            return true; // when unsure, never pull recents away
        }
    }

    /** inOverview() for the current Launcher, or true (i.e. "do not touch it") when there is none yet. */
    private static boolean inOverviewCached() {
        return inOverview(launcherRef.get());
    }

    private static boolean isRecentsKind(int kind) {
        return kind == KIND_RECENTS_ENTER || kind == KIND_RECENTS_DISMISS || kind == KIND_TASK_SELECT;
    }

    /** True while a Recents entry is being animated or before its settle has been observed. */
    private static boolean recentsAnimationsRunning() {
        return recentsPhase == PHASE_ENTERING || recentsEntrySeq >= 0;
    }

    private static void clearRecentsState() {
        recentsPhase = PHASE_IDLE;
        recentsEntrySeq = -1;
        recentsGestureSeq = 0;
        recentsVisible = false;
        taskSelectSeq = -1;
        dismissPendingHome = false;
        dismissGestureSeq = -1;
        dismissAwaitingState = false;
        dismissPollRetries = 0;
    }

    /**
     * Clears Recents bookkeeping only when nothing is owed: leaving the Launcher while a dismissal is
     * still waiting for its desktop must not drop that hand-over.
     */
    private static void clearRecentsStateIfIdle() {
        if (dismissPendingHome || touching) return;
        clearRecentsState();
    }

    /**
     * Schedules a single self-rescheduling rest check instead of posting 4 separate callbacks.
     * Each check examines whether the gesture has settled; if not, it re-posts at the next delay.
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
     * A swipe up from the real home screen that did not open Recents leaves MiuiHome's Launcher in
     * front with only its hidden desktop showing. Return to the real launcher, but only once the
     * evidence says the animation has settled and MiuiHome really is the visible surface: a poll that
     * fires too early is exactly what used to leave the wallpaper on screen.
     */
    private void endHomeGestureIfRested(int seq, int index) {
        Activity a = launcherRef.get();
        if (!gestureFromRealHome && recentsPhase == PHASE_IDLE) return; // already handed back
        if (touching || a == null) return;
        if (recentsPhase != PHASE_IDLE) {
            // A Recents gesture owns the screen; it is never turned into a HOME hand-over.
            if (DEBUG) logGesture("restCheck: recents owns the screen (" + phaseName() + ")");
            return;
        }
        if (animatingNow()) {
            scheduleRestCheckAt(seq, index + 1);
            return;
        }
        if (inOverview(a)) {
            // Recents is on screen; nothing to hand over.
            gestureFromRealHome = false;
            recentsEligible = false;
            return;
        }
        handOverNow("restCheck");
    }

    /**
     * MiuiHome's own Launcher is what the recents host needs: the module never starts it from a
     * gesture path (that activity start contends with Xiaomi's RecentsAnimation). It only reports
     * whether the activity exists, which decides whether the first gesture after a restart needs
     * the invisible, screen-off prewarm instead.
     *
     * @return MiuiHome's Launcher activity if it exists, else null
     */
    private static final int LAUNTER_FOUND = 0;
    private static final int LAUNTER_MISSING = 1;
    private static final int LAUNTER_UNKNOWN = 2;

    private static volatile int launcherState = LAUNTER_UNKNOWN;

    private Object ownLauncher() {
        try {
            if (getLauncher == null) {
                getLauncher = cls("com.miui.home.launcher.Application").getDeclaredMethod("getLauncher");
            }
            Object result = getLauncher.invoke(null);
            if (result != null) {
                launcherState = LAUNTER_FOUND;
                return result;
            } else {
                launcherState = LAUNTER_MISSING;
                if (DEBUG) logGesture("ownLauncher: reflection returned null");
                return null;
            }
        } catch (Throwable t) {
            launcherState = LAUNTER_UNKNOWN;
            if (DEBUG) logGesture("ownLauncher: reflection failed", t);
            return null;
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
     * True when MiuiHome's Launcher is in front with nothing of its own going on. Unknown foreground
     * state is never accepted here: the caller may launch HOME, which must not happen on a guess.
     */
    private static boolean idleInFront(Activity a) {
        if (!launcherResumed || a == null || a.isDestroyed() || touching || animatingNow() || prewarming) {
            return false;
        }
        // Holding Recents is a known foreground in its own right, so it must not block the generic
        // "an app closed above this bare Launcher" hand-over; everything else here does.
        if (recentsPhase != PHASE_IDLE && recentsPhase != PHASE_HOLDING) return false;
        String home = currentHome();
        if (!proxyModeWith(home)) return false;
        PowerManager pm = (PowerManager) a.getSystemService(Context.POWER_SERVICE);
        return pm.isInteractive() && !inOverview(a) && ownLauncherOnTop(a) == FG_HOME;
    }

    /**
     * Foreground classification used by HOME hand-over confirmation: MiuiHome still in front, the
     * HOME package this request was sent to in front, some other application in front, or unknown.
     * Only {@link #FG_TARGET_HOME} proves that the intended target took the screen over.
     */
    @SuppressWarnings("deprecation")
    private static int homeForegroundState(Activity a) {
        if (a == null) return FG_UNKNOWN;
        try {
            ActivityManager am = (ActivityManager) a.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningTaskInfo> t = am.getRunningTasks(1);
            if (t == null || t.isEmpty() || t.get(0).topActivity == null) {
                unknownForeground++;
                if (unknownForeground >= 3) {
                    // Do not sit on an unknown foreground for ever: force the next query to re-ask.
                    foregroundIsHomeAt = Long.MIN_VALUE;
                    unknownForeground = 0;
                }
                return FG_UNKNOWN;
            }
            unknownForeground = 0;
            String pkg = t.get(0).topActivity.getPackageName();
            if (MIUI_HOME.equals(pkg)) return FG_HOME;
            ComponentName target = homeReqTarget;
            if (target != null && target.getPackageName().equals(pkg)) return FG_TARGET_HOME;
            return FG_OTHER;
        } catch (Throwable e) {
            unknownForeground++;
            return FG_UNKNOWN;
        }
    }

    /**
     * Going "home" from here only makes sense if MiuiHome's Launcher is what the user is looking at.
     * This is answered as a tri-state, because "I could not tell" is not evidence that MiuiHome is
     * visible - treating it as such used to start a HOME launch on top of an unknown screen.
     */
    @SuppressWarnings("deprecation")
    private static int ownLauncherOnTop(Activity a) {
        int state = homeForegroundState(a);
        // The target HOME package counts as "not MiuiHome in front" for every caller that only
        // wants to know whether MiuiHome's own (hidden) desktop is what is on screen.
        return state == FG_HOME ? FG_HOME : state == FG_UNKNOWN ? FG_UNKNOWN : FG_OTHER;
    }

    private void leaveIfIdle(Activity a, String reason) {
        if (recentsPhase != PHASE_IDLE || recentsAnimationsRunning()) {
            if (DEBUG) logGesture("leaveIfIdle(" + reason + ") skipped: recents owns the screen");
            return;
        }
        int fg = ownLauncherOnTop(a);
        if (fg == FG_HOME && idleInFront(a)) {
            if (DEBUG) logGesture("leaveIfIdle(" + reason + ") -> hand-over");
            handOverNow(reason);
        } else if (DEBUG) {
            logGesture("leaveIfIdle(" + reason + ") skipped (fg=" + fgName(fg)
                    + ", resumed=" + launcherResumed + ", touching=" + touching
                    + ", animating=" + animatingNow() + ", prewarming=" + prewarming
                    + ", recents=" + phaseName() + ")");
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
            // Only skip when the launcher is CONFIRMED to exist (FOUND). If the lookup returned
            // MISSING or UNKNOWN (reflection failed), prewarming must still be attempted: a failed
            // reflection must not silently disable every recovery mechanism.
            if (app == null || !proxyMode()) return;
            ownLauncher(); // refresh launcherState
            if (launcherState == LAUNTER_FOUND) {
                if (DEBUG) logGesture("prewarm skipped: launcher already exists (FOUND)");
                return;
            }
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            KeyguardManager km = (KeyguardManager) app.getSystemService(Context.KEYGUARD_SERVICE);
            boolean unseen = !pm.isInteractive() || (km != null && km.isKeyguardLocked());
            if (!unseen) return;
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(MIUI_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            prewarming = true;
            app.startActivity(home, activationOptions(app).toBundle());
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
     * Start options for MiuiHome activating itself (cold gesture, prewarm). Nothing else may be
     * competing here, but the swap must still be invisible: it carries a transition that jumps straight
     * to the end, and no starting window of MiuiHome's own may show through.
     */
    private static ActivityOptions activationOptions(Context c) {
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

    /**
     * Start options for handing the screen to the real launcher, or null for a plain system start.
     *
     * The plain start is the default on purpose: the system animates the real launcher in normally and
     * its starting window covers a delayed hand-over, so the wallpaper can never be left exposed. The
     * instant swap ({@code ag_transition=1}) exists for builds where the system visibly slides MiuiHome's
     * hidden desktop instead, and it is the one option that must not be applied to a Recents transition.
     */
    private static ActivityOptions handoverOptions(Context c) {
        // Normal mode: let Android manage the HOME task transition with its own animation.
        // The system's starting window covers any delayed hand-over, preventing wallpaper exposure.
        // Instant mode: use the custom instant transition intentionally, only for actual HOME handover.
        if (instantHandover) {
            return plainNoAnimation(c);
        }
        return null;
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

    /**
     * Logs one gesture decision with the state tuple it was taken with: which gesture, where it came
     * from, whether MiuiHome is eligible as the Recents host, what the gesture is doing and where the
     * Recents UI is. Never called from an animation frame.
     */
    private static void logGesture(String msg) {
        if (!DEBUG) return;
        long now = SystemClock.uptimeMillis();
        long base = gestureUpAt > 0 ? gestureUpAt : gestureDownAt;
        long dt = base > 0 ? now - base : -1;
        Log.i(TAG, "[" + Thread.currentThread().getName() + " g#" + gestureSeq
                + (dt >= 0 ? " +" + dt + "ms" : "") + " " + stateTuple() + "] " + msg);
    }

    /** Logs a gesture decision with an attached exception. */
    private static void logGesture(String msg, Throwable t) {
        if (!DEBUG) return;
        logGesture(msg + ": " + t.getClass().getName() + ": " + t.getMessage());
    }

    private static String stateTuple() {
        return "fromHome=" + gestureFromRealHome + " eligible=" + recentsEligible
                + " kind=" + kindName(gestureKind) + " recents=" + phaseName()
                + " resumed=" + launcherResumed + " lookup=" + launcherLookupName()
                + (taskSelectSeq == gestureSeq ? " taskSelect" : "");
    }

    /** Animation type and the gesture it belongs to, for logs that need the transition identity. */
    private static String transitionTuple() {
        return "anim=" + (lastAnimType == null ? "-" : lastAnimType)
                + " tSeq=" + transitionSeq + " tAge="
                + (transitionStartedAt == 0 ? -1 : SystemClock.uptimeMillis() - transitionStartedAt) + "ms";
    }

    private static String kindName(int kind) {
        switch (kind) {
            case KIND_APP: return "APP";
            case KIND_HOME_DESKTOP: return "HOME_DESKTOP";
            case KIND_RECENTS_ENTER: return "RECENTS_ENTER";
            case KIND_RECENTS_DISMISS: return "RECENTS_DISMISS";
            case KIND_TASK_SELECT: return "TASK_SELECT";
            case KIND_HOME_HANDOVER: return "HOME_HANDOVER";
            case KIND_RECENTS_HOLD: return "RECENTS_HOLD";
            default: return "NONE";
        }
    }

    private static String phaseName() {
        switch (recentsPhase) {
            case PHASE_ENTERING: return "ENTERING";
            case PHASE_HOLDING: return "HOLDING";
            case PHASE_DISMISSING: return "DISMISSING";
            default: return "IDLE";
        }
    }

    private static String fgName(int fg) {
        return fg == FG_HOME ? "HOME" : fg == FG_OTHER ? "OTHER"
                : fg == FG_TARGET_HOME ? "TARGET_HOME" : "UNKNOWN";
    }

    /** Human-readable launcher lookup state for diagnostic logs. */
    private static String launcherLookupName() {
        switch (launcherState) {
            case LAUNTER_FOUND: return "FOUND";
            case LAUNTER_MISSING: return "MISSING";
            default: return "UNKNOWN";
        }
    }

    private static String homeStateName() {
        return homeStateNameOf(homeRequestState) + (homeReqReason == null ? "" : "(" + homeReqReason + ")");
    }

    private static String homeStateNameOf(int state) {
        switch (state) {
            case HOME_REQUESTED: return "REQUESTED";
            case HOME_SUBMITTED: return "SUBMITTED";
            case HOME_RELINQUISHED: return "RELINQUISHED";
            case HOME_SETTLED: return "SETTLED";
            case HOME_TIMED_OUT: return "TIMED_OUT";
            default: return "NONE";
        }
    }

    private static String stateName(Object state) {
        if (state == null) return "null";
        if (state == overviewState) return "OVERVIEW";
        if (state == overviewWindowState) return "OVERVIEW_WINDOW";
        if (state == normalState) return "NORMAL";
        return state.toString();
    }

    /**
     * Records which of MiuiHome's own methods is invoking a hooked one, so the call site of
     * checkAndLauncherHome() can be told apart. Stack walking is bounded and runs only on the
     * (rare, non-frame) call in question.
     */
    private void logCallSite(String what) {
        if (!DEBUG) return;
        try {
            StackTraceElement[] frames = new Throwable().getStackTrace();
            StringBuilder sb = new StringBuilder(what).append(" called from");
            int shown = 0;
            for (StackTraceElement f : frames) {
                String cls = f.getClassName();
                if (cls.startsWith("lol.drake.") || cls.startsWith("java.lang.")) continue;
                if (!cls.startsWith("com.miui.home") && !cls.startsWith("com.android.systemui")) continue;
                sb.append("\n    at ").append(cls).append('.').append(f.getMethodName())
                        .append(':').append(f.getLineNumber());
                if (++shown >= 8) break;
            }
            Log.i(TAG, sb.toString());
        } catch (Throwable ignored) {
            // diagnostics must never break the gesture
        }
    }

    /**
     * Lightweight trace point: only active under ag_debug, never a path-length-dependent call.
     * Includes the gesture seq, thread name and state tuple so a trace line can be attributed.
     */
    static void trace(String msg) {
        if (!DEBUG) return;
        Log.d(TAG, "[tr " + Thread.currentThread().getName() + " g#" + gestureSeq + " "
                + stateTuple() + "] " + msg);
    }

    /**
     * Arms the hand-over check for an explicit swipe HOME. Xiaomi is still building and running its own
     * transition at this point, so nothing is launched here: the watchdog looks at the evidence once
     * that transition has had its chance, and only hands over if MiuiHome is still what is in front.
     */
    private void armHomeWatchdog(String reason) {
        armHomeWatchdog(reason, 0);
    }

    private void armHomeWatchdog(String reason, int index) {
        if (index >= HOME_WATCHDOG_MAX_REARM) return;
        final int seq = gestureSeq;
        final int gen = homeGen;
        if (DEBUG && index > 0) logGesture("home watchdog re-arm #" + index + " (reason=" + reason + ")");
        main.postDelayed(() -> {
            if (seq != gestureSeq || gen != homeGen) {
                if (DEBUG) logGesture("home watchdog (" + reason + ") dropped (stale: seq=" + seq
                        + "/" + gestureSeq + ", gen=" + gen + "/" + homeGen + ")");
                return;
            }
            if (recentsPhase != PHASE_IDLE || recentsAnimationsRunning()) {
                if (DEBUG) logGesture("home watchdog (" + reason + ") skipped: recents owns it ("
                        + phaseName() + ")");
                return; // Recents owns it
            }
            Activity a = launcherRef.get();
            if (a == null || a.isDestroyed()) {
                if (DEBUG) logGesture("home watchdog (" + reason + ") skipped: launcher unavailable");
                return;
            }
            if (touching || animatingNow()) {
                // The gesture is still settling: look again once it has had time to finish.
                armHomeWatchdog(reason, index + 1);
                return;
            }
            int fg = ownLauncherOnTop(a);
            if (fg != FG_HOME) {
                if (DEBUG) logGesture("home watchdog (" + reason + ") decision: fg=" + fgName(fg)
                        + ", not MiuiHome in front, nothing to undo");
                return; // not MiuiHome in front: nothing to undo
            }
            if (DEBUG) logGesture("home watchdog (" + reason + ") decision: MiuiHome in front, handing over");
            handOverNow(reason);
        }, HOME_WATCHDOG_MS);
    }

    /**
     * Recents was dismissed towards HOME. The hand-over is owed, but it is taken only once Xiaomi's
     * desktop is positively the current LauncherState (onStateTransitionEnd) or the settle poll
     * confirms it - never on a bare timer. The dismissal marker survives a missing Launcher
     * activity: it is re-evaluated when the activity comes back (onResume) rather than dropped.
     */
    private void markDismissPending(String reason, int seq) {
        dismissPendingHome = true;
        dismissGestureSeq = seq;
        dismissPollRetries = 0;
        gestureKind = KIND_RECENTS_DISMISS;
        recentsPhase = PHASE_DISMISSING;
        if (DEBUG) logGesture("recents dismiss: HOME hand-over owed (" + reason + ")");
        Activity a = launcherRef.get();
        if (a != null && !a.isDestroyed() && inOverview(a)) {
            // Still animating out: the LauncherState event (the primary mechanism) completes this.
            dismissAwaitingState = true;
            if (DEBUG) logGesture("dismiss: waiting for the LauncherState event (primary)");
            return;
        }
        // No state event to wait for (or no activity yet): the bounded settle poll is the fallback.
        dismissAwaitingState = false;
        if (a == null || a.isDestroyed()) {
            if (DEBUG) logGesture("dismiss: launcher unavailable, armed the fallback poll anyway");
        }
        pollDismissSettled(seq, 0);
    }

    /**
     * Fallback for a dismissal whose LauncherState event never arrives: a bounded settle poll that
     * only fires when the desktop is confirmed, so an early or missed event cannot strand the wallpaper.
     * A temporarily missing Launcher activity costs a poll attempt instead of abandoning the
     * hand-over, and an exhausted schedule is restarted a bounded number of times - the dismissal is
     * never silently forgotten, and no poll ever runs unbounded.
     */
    private void pollDismissSettled(int seq, int index) {
        if (index >= DISMISS_POLL_MS.length) {
            if (DEBUG && dismissPendingHome) logGesture("dismiss poll schedule exhausted (g#" + seq + ")");
            if (dismissPendingHome && dismissGestureSeq == seq) dismissPollRetry(seq);
            return;
        }
        main.postDelayed(() -> {
            if (!dismissPendingHome || dismissGestureSeq != seq) return;
            Activity a = launcherRef.get();
            if (a == null || a.isDestroyed()) {
                // The Launcher activity is temporarily gone (recreated, restarting). Keep the
                // dismissal owed and look again; onResume() also re-evaluates it when it returns.
                if (DEBUG) logGesture("dismiss poll #" + index + ": launcher unavailable, re-polling");
                pollDismissSettled(seq, index + 1);
                return;
            }
            if (inOverview(a) || animatingNow()) {
                // Still animating out - the state change remains the primary mechanism.
                if (DEBUG) logGesture("dismiss poll #" + index + ": recents still settling");
                pollDismissSettled(seq, index + 1);
                return;
            }
            int fg = ownLauncherOnTop(a);
            if (fg == FG_OTHER) {
                // Another activity is in front: an app, or the real launcher already took over.
                if (DEBUG) logGesture("dismiss poll: other activity in front, nothing owed");
                dismissPendingHome = false;
                dismissAwaitingState = false;
                clearRecentsState();
                return;
            }
            if (fg == FG_UNKNOWN) {
                // Foreground unknown: keep the dismissal owed and look again (bounded).
                if (DEBUG) logGesture("dismiss poll #" + index + ": foreground unknown, re-polling");
                pollDismissSettled(seq, index + 1);
                return;
            }
            dismissAwaitingState = false;
            handOverNow("dismissSettled-poll");
        }, DISMISS_POLL_MS[index]);
    }

    /**
     * Restarts an exhausted dismiss poll, bounded by {@link #DISMISS_POLL_MAX_RETRIES}. The final
     * restart resolves the dismissal with evidence instead of leaving it pending: MiuiHome in front
     * hands over, another activity clears the marker, and an activity that does not exist yet keeps
     * it for the Launcher's own lifecycle (onResume re-evaluates it). Every exit is logged.
     */
    private void dismissPollRetry(int seq) {
        if (!dismissPendingHome || dismissGestureSeq != seq) return;
        if (dismissPollRetries >= DISMISS_POLL_MAX_RETRIES) {
            resolveDismissExhausted(seq);
            return;
        }
        dismissPollRetries++;
        if (DEBUG) logGesture("dismiss poll restart " + dismissPollRetries + "/"
                + DISMISS_POLL_MAX_RETRIES + " (g#" + seq + ")");
        dismissAwaitingState = false;
        pollDismissSettled(seq, 0);
    }

    /** Bounded last resort for a dismissal whose polls and state event have all run out. */
    private void resolveDismissExhausted(int seq) {
        if (!dismissPendingHome || dismissGestureSeq != seq) return;
        Activity a = launcherRef.get();
        if (a == null || a.isDestroyed()) {
            // No activity to judge from. Keep the dismissal owed: the Launcher's onResume
            // re-evaluates it, and a later gesture clears a marker nothing still needs.
            if (DEBUG) logGesture("dismiss unresolved: launcher gone, waiting for its lifecycle");
            return;
        }
        if (inOverview(a) || animatingNow() || recentsAnimationsRunning()) {
            // Recents still owns the screen: handing over now would cover it with the launcher.
            if (DEBUG) logGesture("dismiss unresolved: recents still on screen, state event will finish it");
            dismissAwaitingState = true;
            return;
        }
        int fg = ownLauncherOnTop(a);
        if (fg == FG_HOME) {
            if (DEBUG) logGesture("dismiss resolved: MiuiHome desktop in front, handing over");
            dismissAwaitingState = false;
            handOverNow("dismissRecovered");
            return;
        }
        if (fg == FG_OTHER) {
            if (DEBUG) logGesture("dismiss resolved: another activity in front, nothing owed");
            dismissPendingHome = false;
            dismissAwaitingState = false;
            clearRecentsState();
            return;
        }
        // Foreground still unknown after the bounded retries: MiuiHome's hidden desktop would leave
        // the user on the wallpaper, so the hand-over is taken rather than the state left pending.
        if (DEBUG) logGesture("dismiss resolved: foreground unknown, taking the hand-over anyway");
        dismissAwaitingState = false;
        handOverNow("dismissRecovered-unknown");
    }

    /**
     * Hands over to the real launcher from a decision that already passed the evidence gate.
     */
    private void handOverNow(String reason) {
        // The interaction that owed this hand-over: the Recents gesture while Recents is still being
        // left, otherwise the gesture that just finished.
        int origin = recentsPhase != PHASE_IDLE && recentsGestureSeq > 0 ? recentsGestureSeq : gestureSeq;
        gestureFromRealHome = false;
        recentsEligible = false;
        clearRecentsState();
        requestRealHome(reason, origin, gestureSeq, false);
    }

    /** Entry point for a hand-over decided by the gesture that is running now. */
    private void openRealHome(String reason) {
        requestRealHome(reason, gestureSeq, gestureSeq, false);
    }

    /**
     * Asks the real launcher to come to the front. Reaching here already means the evidence says
     * MiuiHome's own (hidden) Launcher is what is on screen, or that a Recents dismissal has settled
     * on that desktop. Returns immediately; {@link #scheduleHomeHandoverCheck} watches that the request
     * actually took the screen and retries once if it did not.
     *
     * @param origin  gesture the decision belongs to (the gesture in progress, or the one that opened
     *                Recents); the request is owned by it and a second request from the same origin is
     *                not issued.
     * @param gesture gesture the request is issued on behalf of; a retry belongs to the current one.
     */
    private void requestRealHome(String reason, int origin, int gesture, boolean retry) {
        if (!proxyMode()) return;
        long now = SystemClock.uptimeMillis();
        // De-dupe only a request from the interaction that is still in progress. A hand-over decided by
        // a state change or watchdog can carry an older origin, and dropping it there would be exactly
        // the stale "pending" state that used to leave the wallpaper on screen.
        if (!retry && origin == gestureSeq && homeReqSeq == origin && homeHandoverInFlight()) {
            if (DEBUG) logGesture("openRealHome(" + reason + ") deduped (in flight, " + homeStateName() + ")");
            return;
        }
        if (homeRequestState == HOME_RELINQUISHED && now - homeReqSubmittedAt < HOME_MIN_SPACING_MS) {
            if (DEBUG) logGesture("openRealHome(" + reason + ") deduped: MiuiHome already left");
            return;
        }
        if (now - lastHomeStart < HOME_MIN_SPACING_MS) {
            if (DEBUG) logGesture("openRealHome(" + reason + ") deduped (spacing)");
            return;
        }
        Application app = currentApplication();
        homeCacheAt = 0;
        ComponentName cn = currentComponent();
        if (app == null || cn == null || MIUI_HOME.equals(cn.getPackageName())
                || isSetupOrResolver(cn.getPackageName())) {
            if (DEBUG) logGesture("openRealHome(" + reason + ") aborted: home=" + cn);
            return;
        }
        // A new request owns the generation counter; an older request's watchdog drops itself from here.
        int gen = ++homeGen;
        lastHomeStart = now;
        homeReqSeq = origin;
        homeReqSubmittedAt = now;
        homeReqReason = reason;
        homeReqTarget = cn;
        homeReqTries++;
        homeRequestState = HOME_REQUESTED;
        if (DEBUG) logGesture("openRealHome(" + reason + ") REQUESTED (try " + homeReqTries
                + ", origin g#" + origin + ", on g#" + gesture
                + ", target=" + (cn == null ? "null" : cn.flattenToShortString())
                + ", instant=" + instantHandover + ", gen=" + gen + ")");
        try {
            // Use FLAG_ACTIVITY_NO_ANIMATION only for instant handover mode;
            // in normal mode, let Android manage the transition naturally with its starting window.
            int handoverFlags = Intent.FLAG_ACTIVITY_NEW_TASK;
            if (instantHandover) {
                handoverFlags |= Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED;
            } else {
                // Normal mode: no FLAG_ACTIVITY_NO_ANIMATION - let system animate.
                // FLAG_ACTIVITY_RESET_TASK_IF_NEEDED alone is enough to replace the task.
            }
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .setComponent(cn)
                    .addFlags(handoverFlags);
            trace("startActivity invoked");
            ActivityOptions ho = handoverOptions(app);
            app.startActivity(i, ho == null ? null : ho.toBundle());
            trace("startActivity returned");
            // startActivity() only means the request was submitted. The cached gesture-start check is
            // refreshed optimistically, but the watchdog re-checks with real evidence.
            noteForegroundHome();
            homeRequestState = HOME_SUBMITTED;
            scheduleHomeHandoverCheck(gen);
        } catch (Throwable t) {
            // Never leave this request pending: a later call or a new gesture may retry it.
            endHomeRequest(HOME_TIMED_OUT, "startActivity failed");
            log(Log.ERROR, TAG, "openRealHome(" + reason + ") failed", t);
        }
    }

    /** Ends the current HOME request; pending watchdogs notice through {@link #homeGen}. */
    private static void endHomeRequest(int state, String reason) {
        if (DEBUG) logGesture("home request " + homeStateName() + " -> " + homeStateNameOf(state)
                + " (" + reason + ", g#" + homeReqSeq + ")");
        homeRequestState = state;
        homeGen++;
    }

    /**
     * True while a submitted HOME request may still be taking effect. The request only stays in flight
     * until MiuiHome pauses (RELINQUISHED), its own watchdog gives up on it (TIMED_OUT), or a newer
     * request replaces it, so this can never block a later gesture or a Launcher resume.
     */
    private static boolean homeHandoverInFlight() {
        return homeRequestState == HOME_REQUESTED || homeRequestState == HOME_SUBMITTED;
    }

    /** True when a HOME hand-over is in flight while the finger is down: do not join it with another. */
    private static boolean inHomeHandoverLimbo() {
        return homeHandoverInFlight() && touching;
    }

    /**
     * Watches that a submitted HOME request really took the screen. startActivity() returning is not
     * proof of that, and a false launcherResumed does not prove the opposite: the decision uses the
     * foreground tri-state. At most two checks and two attempts per request, so a request that is
     * swallowed can never turn into a launch loop.
     */
    private void scheduleHomeHandoverCheck(int gen) {
        main.postDelayed(() -> checkHomeHandover(gen, false), HOME_WATCHDOG_MS);
    }

    private void checkHomeHandover(int gen, boolean late) {
        if (gen != homeGen || homeRequestState != HOME_SUBMITTED) {
            if (DEBUG && gen != homeGen) logGesture("home watchdog dropped (stale gen " + gen + ")");
            return;
        }
        Activity a = launcherRef.get();
        int fg = homeForegroundState(a);
        if (fg == FG_TARGET_HOME) {
            // The intended HOME target is in front: hand-over confirmed successful.
            if (DEBUG) logGesture("home hand-over confirmed: target HOME in front (g#" + homeReqSeq
                    + ", target=" + (homeReqTarget == null ? "null" : homeReqTarget.flattenToShortString()) + ")");
            endHomeRequest(HOME_RELINQUISHED, "watchdog: target confirmed");
            return;
        }
        if (fg == FG_HOME) {
            // MiuiHome is still in front: the request has not taken effect yet.
            if (touching || prewarming) {
                // A new gesture owns the screen now; its own evidence decides.
                if (DEBUG) logGesture("home hand-over abandoned: new gesture took the screen");
                endHomeRequest(HOME_TIMED_OUT, "watchdog: gesture");
                return;
            }
            if (homeReqTries < HOME_MAX_TRIES) {
                if (DEBUG) logGesture("home request swallowed, retrying (try " + (homeReqTries + 1)
                        + ", fg=HOME)");
                homeRequestState = HOME_TIMED_OUT; // let the retry request through the de-dupe
                homeGen++;
                requestRealHome("homeRetry", homeReqSeq, gestureSeq, true);
                return;
            }
            if (DEBUG) logGesture("home hand-over timed out: MiuiHome still in front after "
                    + homeReqTries + " tries");
            endHomeRequest(HOME_TIMED_OUT, "watchdog: miuihome retained screen");
            return;
        }
        if (fg == FG_OTHER) {
            // Some other application is in front - NOT the intended HOME target. This is not proof
            // of success: an unsuccessful request must never be marked complete just because some
            // other activity took foreground. Retry once if budget remains, otherwise time out.
            if (homeReqTries < HOME_MAX_TRIES && !touching && !prewarming) {
                if (DEBUG) logGesture("home request reached wrong package, retrying (try "
                        + (homeReqTries + 1) + ", fg=OTHER)");
                homeRequestState = HOME_TIMED_OUT;
                homeGen++;
                requestRealHome("homeRetry", homeReqSeq, gestureSeq, true);
                return;
            }
            if (DEBUG) logGesture("home hand-over failed: foreground is not the target HOME (g#"
                    + homeReqSeq + ")");
            endHomeRequest(HOME_TIMED_OUT, "watchdog: wrong foreground package");
            return;
        }
        // fg == FG_UNKNOWN: no evidence yet. Re-query once instead of guessing.
        if (!late) {
            if (DEBUG) logGesture("home watchdog: foreground unknown, re-querying once");
            foregroundIsHomeAt = Long.MIN_VALUE;
            main.postDelayed(() -> checkHomeHandover(gen, true), HOME_WATCHDOG_MS);
            return;
        }
        if (DEBUG) logGesture("home hand-over timed out: foreground never determined (g#" + homeReqSeq + ")");
        endHomeRequest(HOME_TIMED_OUT, "watchdog: unknown foreground");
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