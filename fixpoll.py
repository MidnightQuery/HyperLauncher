import io

path = r"C:\Users\huizi\Downloads\Temp\HyperLauncher\src\lol\drake\hyperlauncher\Module.java"
with io.open(path, "r", encoding="utf-8") as f:
    lines = f.readlines()

start = None
for i, line in enumerate(lines):
    if line.strip() == 'private void pollDismissSettled(int seq, int index) {':
        start = i
        break
if start is None:
    raise SystemExit('signature not found')

depth = 0
started = False
end = None
for i in range(start, len(lines)):
    for ch in lines[i]:
        if ch == '{':
            depth += 1
            started = True
        elif ch == '}':
            depth -= 1
    if started and depth == 0:
        end = i
        break

new_body = '''    private void pollDismissSettled(int seq, int index) {
        if (index >= DISMISS_POLL_MS.length) {
            if (DEBUG && dismissPendingHome) logGesture("dismiss poll exhausted, hand-over still owed");
            if (dismissPendingHome && dismissGestureSeq == seq) {
                Activity a = launcherRef.get();
                // Nothing of Xiaomi's is animating any more: the dismissal really finished but the
                // LauncherState event that confirms it never arrived. Take the hand-over, but only
                // with MiuiHome (and only MiuiHome) positively in front.
                if (a != null && !a.isDestroyed() && ownLauncherOnTop(a) == FG_HOME) {
                    handOverNow("dismissSettled-exhausted");
                } else {
                    // The Launcher is unavailable or something else is in front. Keep the dismissal
                    // owed and look again later: it must never be silently dropped.
                    dismissPollRetry(seq);
                }
            }
            return;
        }
        main.postDelayed(() -> {
            if (!dismissPendingHome || dismissGestureSeq != seq) return;
            Activity a = launcherRef.get();
            if (a == null || a.isDestroyed()) return;
            if (inOverview(a) || animatingNow()) {
                pollDismissSettled(seq, index + 1);
                return;
            }
            if (ownLauncherOnTop(a) != FG_HOME) {
                // Something else is in front now (an app, or the real launcher already).
                dismissPendingHome = false;
                clearRecentsState();
                return;
            }
            handOverNow("dismissSettled");
        }, DISMISS_POLL_MS[index]);
    }
'''

lines[start:end + 1] = [new_body]
with io.open(path, "w", encoding="utf-8") as f:
    f.writelines(lines)
print("replaced lines", start + 1, "to", end + 1)

