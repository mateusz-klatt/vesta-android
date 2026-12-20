"""Walks one Vesta build on the emulator against the local stand-in server and saves screenshots."""
import os, re, subprocess, sys, time
L = os.path.dirname(os.path.abspath(__file__)); tag = sys.argv[1]; OUT = f"{L}/shots/{tag}"; os.makedirs(OUT, exist_ok=True)
ADB = ["adb"]
def adb(*a, raw=False):
    r = subprocess.run(ADB + list(a), capture_output=True, timeout=300); return r.stdout if raw else r.stdout.decode("utf-8", "replace")
def flag(n, v):
    p = f"{L}/flags/{n}"
    if v:
        with open(p, "w", encoding="utf-8"):
            pass
    elif os.path.exists(p):
        os.remove(p)
def nodes():
    adb("shell", "rm -f /sdcard/w.xml; uiautomator dump /sdcard/w.xml")
    x = adb("shell", "cat /sdcard/w.xml"); out = []
    for m in re.finditer(r"<node [^>]*>", x):
        g = lambda k: (re.search(rf' {k}="([^"]*)"', m.group(0)) or [None, ""])[1]
        b = list(map(int, re.findall(r"\d+", g("bounds"))))
        if len(b) == 4: out.append((g("text") or g("content-desc"), b, g("class")))
    return out
def find(*labels, wait=180, last=False):
    end = time.time() + wait
    while True:
        ns = nodes()
        for l in labels:
            hit = [n for n in ns if n[0] == l] or [n for n in ns if l.endswith("*") and n[0].startswith(l[:-1])]
            if hit: return hit[-1 if last else 0]
        if any("isn't responding" in n[0] or "isn’t responding" in n[0] for n in ns):
            w = [n for n in ns if n[0] == "Wait"]
            if w: tapb(w[0][1])
        if time.time() > end: print("MISSING", labels, [n[0] for n in ns if n[0]][:40], flush=True); shot("missing"); raise SystemExit(1)
def tapb(b): adb("shell", "input", "tap", str((b[0] + b[2]) // 2), str((b[1] + b[3]) // 2)); time.sleep(3)
def tap(*l, **k): tapb(find(*l, **k)[1])
def shot(n):
    time.sleep(2)
    with open(f"{OUT}/{n}.png", "wb") as handle:
        handle.write(adb("exec-out", "screencap", "-p", raw=True))
    print("shot", n, flush=True)
def swipe(up=True): adb("shell", "input", "swipe", *(("540", "1800", "540", "700") if up else ("540", "700", "540", "1800")), "800"); time.sleep(3)
def scroll_to(*l, tries=8):
    for _ in range(tries):
        ns = nodes()
        for x in l:
            h = [n for n in ns if n[0] == x and n[1][3] < 2300]
            if h: return h[0]
        swipe()
    raise SystemExit(f"MISSING after scroll {l}")

def field(label, text):
    tap(label); adb("shell", "input", "text", text); time.sleep(2)
def back(): adb("shell", "input", "keyevent", "KEYCODE_BACK"); time.sleep(3)
def main():
    for f in ("expired", "armed", "noalarm"): flag(f, False)
    adb("uninstall", "ie.klatt.vesta"); print(adb("install", "-r", "-g", f"{L}/{tag}.apk").strip(), flush=True)
    adb("reverse", "tcp:18099", "tcp:18099"); adb("shell", "settings", "put", "global", "window_animation_scale", "0")
    adb("shell", "settings", "put", "secure", "show_ime_with_hard_keyboard", "0")
    adb("shell", "am", "start", "-W", "-n", "ie.klatt.vesta/.MainActivity")
    tap("https://hestia.example", "Server address*", "https*", wait=400); adb("shell", "input", "text", "http://localhost:18099"); time.sleep(2)
    tap("Connect"); field("Username", "sample"); field("Password", "sample-pass"); adb("shell", "input", "keyevent", "KEYCODE_ESCAPE"); time.sleep(2)
    tap("Sign in", last=True); find("Home overview"); shot("01-home"); time.sleep(1)
    swipe()
    shot("02-home-lower")
    swipe()
    swipe()
    shot("03-home-rooms")
    for _ in range(5): swipe(False)
    tap("Alarm"); find("Mode"); shot("04-alarm")
    t = scroll_to("Acknowledge"); swipe(); swipe()
    hit = [n for n in nodes() if n[0] == "Acknowledge" and n[1][3] < 2300][-1]; tapb(hit[1]); time.sleep(6); shot("05-alarm-refused-while-scrolled")
    for _ in range(4): swipe(False)
    tap("Disarmed"); find("Disarm", "Disarm the alarm?"); shot("06-disarm-dialog"); tap("Cancel")
    n = scroll_to("Presence devices"); tapb(n[1]); find("Sample Pixel"); shot("07-devices"); tap("Remove"); time.sleep(3); shot("08-remove-dialog"); tap("Cancel"); back()
    find("Mode", "Alarm"); tap("Done"); find("Home overview")
    tap("Settings")
    pair_state = scroll_to("Paired", "Pair device")
    if pair_state[0] == "Pair device":
        tapb(pair_state[1])
        prompt = find("Paired", "Cancel")
        if prompt[0] == "Cancel":
            buttons = [bounds for label, bounds, _ in nodes() if label == "Pair device"]
            tapb(max(buttons, key=lambda bounds: bounds[1]))
    find("Paired"); shot("09-settings"); [swipe(False) for _ in range(3)]
    d = [x for x in nodes() if x[0] == "Done"]; tapb(d[0][1]) if d else back()
    tap("Budget"); find("Categories", "Summary", "Total", "Food"); shot("10-budget"); n = scroll_to("Food"); shot("11-budget-categories"); tapb(n[1]); time.sleep(5); shot("12-category"); back(); back()
    find("Home overview"); flag("expired", True); n = scroll_to("Refresh"); tapb(n[1]); find("Sign in", "Your session ended. Sign in again.", "Check the username*"); shot("13-session-ended"); flag("expired", False)
try: main()
finally: flag("expired", False)
