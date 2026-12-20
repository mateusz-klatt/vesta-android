"""Walks one debug Vesta APK on a verified disposable emulator against mock.py and saves screenshots.

Prerequisites (enforced before any package uninstall or setting change):
- Explicit disposable emulator serial (`emulator-<port>` with `ro.kernel.qemu=1` or `ro.boot.qemu=1`).
- Debug APK (`android:debuggable="true"` in binary `AndroidManifest.xml`), because release builds reject
  cleartext `http://localhost:18099` traffic on master.
- English (`en*`) emulator locale and portrait display at least `1080x2300` (e.g. `pixel_7` `1080x2400`).
"""
import argparse
import os
import re
import shutil
import struct
import subprocess
import sys
import time
import uuid
import zipfile

L = os.path.dirname(os.path.abspath(__file__))
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"
ANDROID_DEBUGGABLE_ATTR = 0x0101000F


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tag", help="build label (e.g. before or after); reads <tag>.apk and writes shots/<tag>/")
    parser.add_argument(
        "--serial",
        default=os.environ.get("VESTA_SCREENS_SERIAL", ""),
        help="explicit disposable emulator serial (must match emulator-<digits>)",
    )
    parser.add_argument("--apk", help="optional explicit path to the debug APK (defaults to scripts/screens/<tag>.apk)")
    return parser.parse_args()


def is_debuggable_apk(apk_path: str) -> bool:
    """Inspect binary AndroidManifest.xml chunks for android:debuggable='true' (0x0101000f)."""
    if not os.path.isfile(apk_path) or not zipfile.is_zipfile(apk_path):
        return False
    with zipfile.ZipFile(apk_path, "r") as archive:
        if "AndroidManifest.xml" not in archive.namelist():
            return False
        axml = archive.read("AndroidManifest.xml")
    if len(axml) < 8:
        return False
    res_type, header_size, total_size = struct.unpack_from("<HHI", axml, 0)
    if res_type != 0x0003 or total_size > len(axml):
        return False
    offset = header_size
    debuggable_name_idx = None
    while offset + 8 <= total_size:
        chunk_type, chunk_header_size, chunk_size = struct.unpack_from("<HHI", axml, offset)
        if chunk_size < 8 or offset + chunk_size > total_size:
            break
        if chunk_type == 0x0180:  # RES_XML_RESOURCE_MAP_TYPE
            count = (chunk_size - chunk_header_size) // 4
            ids = struct.unpack_from(f"<{count}I", axml, offset + chunk_header_size)
            if ANDROID_DEBUGGABLE_ATTR in ids:
                debuggable_name_idx = ids.index(ANDROID_DEBUGGABLE_ATTR)
        elif chunk_type == 0x0102 and debuggable_name_idx is not None:  # RES_XML_START_ELEMENT_TYPE
            ext_offset = offset + chunk_header_size
            if ext_offset + 20 <= offset + chunk_size:
                attr_start, attr_size, attr_count = struct.unpack_from("<HHH", axml, ext_offset + 8)
                base = ext_offset + attr_start
                for idx in range(attr_count):
                    pos = base + idx * attr_size
                    if pos + 20 <= offset + chunk_size:
                        _ns, name_idx, _raw, _typed, data = struct.unpack_from("<IIIII", axml, pos)
                        if name_idx == debuggable_name_idx:
                            return data != 0
        offset += chunk_size
    return False


class EmulatorDriver:
    def __init__(self, tag: str, serial: str, apk_path: str):
        if not re.fullmatch(r"emulator-[0-9]+", serial or ""):
            raise SystemExit(f"Refusing to run without an explicit emulator-* serial (got {serial!r})")
        if not is_debuggable_apk(apk_path):
            raise SystemExit(f"Refusing to run: {apk_path} is missing or is not a debuggable APK")
        self.tag = tag
        self.serial = serial
        self.apk_path = apk_path
        self.out_dir = os.path.join(L, "shots", tag)
        self.dump_path = f"/data/local/tmp/vesta-screens-{os.getpid()}-{uuid.uuid4().hex}.xml"

    def adb(self, *args: str, raw: bool = False, check: bool = True):
        proc = subprocess.run(["adb", "-s", self.serial, *args], capture_output=True, timeout=300)
        if check and proc.returncode != 0:
            err = proc.stderr.decode("utf-8", "replace").strip() or proc.stdout.decode("utf-8", "replace").strip()
            raise RuntimeError(f"adb {' '.join(args)} failed (rc={proc.returncode}): {err}")
        return proc.stdout if raw else proc.stdout.decode("utf-8", "replace")

    def verify_emulator_prerequisites(self) -> None:
        state = self.adb("get-state").strip()
        if state != "device":
            raise SystemExit(f"Emulator {self.serial} is not ready (state={state!r})")
        qemu = (
            self.adb("shell", "getprop", "ro.kernel.qemu").strip() == "1"
            or self.adb("shell", "getprop", "ro.boot.qemu").strip() == "1"
        )
        if not qemu:
            raise SystemExit(f"Refusing to touch {self.serial}: device did not report ro.kernel.qemu=1")
        locale = (
            self.adb("shell", "getprop", "persist.sys.locale").strip()
            or self.adb("shell", "getprop", "ro.product.locale").strip()
            or "en-US"
        )
        if not locale.lower().startswith("en"):
            raise SystemExit(f"Unsupported emulator locale {locale!r}; expected English (en*)")
        wm_size = self.adb("shell", "wm", "size")
        dims = re.findall(r"([0-9]+)x([0-9]+)", wm_size)
        if not dims:
            raise SystemExit(f"Could not parse emulator display size from {wm_size!r}")
        width, height = map(int, dims[-1])
        if width < 1080 or height < 2300:
            raise SystemExit(f"Display {width}x{height} is smaller than required 1080x2300 portrait layout")

    @staticmethod
    def flag(name: str, enabled: bool) -> None:
        path = os.path.join(L, "flags", name)
        if enabled:
            with open(path, "w", encoding="utf-8"):
                pass
        elif os.path.exists(path):
            os.remove(path)

    def nodes(self):
        self.adb("shell", f"uiautomator dump {self.dump_path} >/dev/null")
        xml_text = self.adb("shell", "cat", self.dump_path)
        out = []
        for match in re.finditer(r"<node [^>]*>", xml_text):
            node = match.group(0)
            attr = lambda key: (re.search(rf' {key}="([^"]*)"', node) or [None, ""])[1]
            bounds = list(map(int, re.findall(r"\d+", attr("bounds"))))
            if len(bounds) == 4:
                out.append((attr("text") or attr("content-desc"), bounds, attr("class")))
        return out

    def find(self, *labels: str, wait: int = 180, last: bool = False):
        deadline = time.time() + wait
        while True:
            ns = self.nodes()
            for label in labels:
                hit = (
                    [n for n in ns if n[0] == label]
                    or [n for n in ns if label.endswith("*") and n[0].startswith(label[:-1])]
                )
                if hit:
                    return hit[-1 if last else 0]
            if any("isn't responding" in n[0] or "isn’t responding" in n[0] for n in ns):
                wait_btn = [n for n in ns if n[0] == "Wait"]
                if wait_btn:
                    self.tapb(wait_btn[0][1])
            if time.time() > deadline:
                print("MISSING", labels, [n[0] for n in ns if n[0]][:40], flush=True)
                self.shot("missing")
                raise SystemExit(1)

    def tapb(self, bounds) -> None:
        self.adb("shell", "input", "tap", str((bounds[0] + bounds[2]) // 2), str((bounds[1] + bounds[3]) // 2))
        time.sleep(3)

    def tap(self, *labels: str, **kwargs) -> None:
        self.tapb(self.find(*labels, **kwargs)[1])

    def shot(self, name: str) -> None:
        time.sleep(2)
        png = self.adb("exec-out", "screencap", "-p", raw=True)
        if not png.startswith(PNG_MAGIC) or len(png) <= 64:
            raise RuntimeError(f"screencap for {name} did not return a valid PNG ({len(png)} bytes)")
        with open(os.path.join(self.out_dir, f"{name}.png"), "wb") as handle:
            handle.write(png)
        print("shot", name, flush=True)

    def swipe(self, up: bool = True) -> None:
        coords = ("540", "1800", "540", "700") if up else ("540", "700", "540", "1800")
        self.adb("shell", "input", "swipe", *coords, "800")
        time.sleep(3)

    def scroll_to(self, *labels: str, tries: int = 8):
        for _ in range(tries):
            ns = self.nodes()
            for label in labels:
                hit = [n for n in ns if n[0] == label and n[1][3] < 2300]
                if hit:
                    return hit[0]
            self.swipe()
        raise SystemExit(f"MISSING after scroll {labels}")

    def field(self, label: str, text: str) -> None:
        self.tap(label)
        self.adb("shell", "input", "text", text)
        time.sleep(2)

    def back(self) -> None:
        self.adb("shell", "input", "keyevent", "KEYCODE_BACK")
        time.sleep(3)

    def _read_setting(self, namespace: str, key: str) -> str | None:
        val = self.adb("shell", "settings", "get", namespace, key).strip()
        return None if not val or val == "null" else val

    def _restore_setting(self, namespace: str, key: str, previous: str | None) -> None:
        if previous is None:
            self.adb("shell", "settings", "delete", namespace, key, check=False)
        else:
            self.adb("shell", "settings", "put", namespace, key, previous, check=False)

    def run(self) -> None:
        self.verify_emulator_prerequisites()
        shutil.rmtree(self.out_dir, ignore_errors=True)
        os.makedirs(self.out_dir, exist_ok=True)
        for flag_name in ("expired", "armed", "noalarm"):
            self.flag(flag_name, False)

        prior_reverses = self.adb("reverse", "--list")
        had_reverse = "tcp:18099" in prior_reverses
        prior_anim = self._read_setting("global", "window_animation_scale")
        prior_ime = self._read_setting("secure", "show_ime_with_hard_keyboard")
        added_reverse = False
        mutated_settings = False
        try:
            self.adb("uninstall", "ie.klatt.vesta", check=False)
            install_out = self.adb("install", "-r", "-g", self.apk_path).strip()
            if "Success" not in install_out:
                raise RuntimeError(f"APK install did not report Success: {install_out}")
            print(install_out, flush=True)

            self.adb("reverse", "tcp:18099", "tcp:18099")
            added_reverse = not had_reverse
            mutated_settings = True
            self.adb("shell", "settings", "put", "global", "window_animation_scale", "0")
            self.adb("shell", "settings", "put", "secure", "show_ime_with_hard_keyboard", "0")

            self.adb("shell", "am", "start", "-W", "-n", "ie.klatt.vesta/.MainActivity")
            self.tap("https://hestia.example", "Server address*", "https*", wait=400)
            self.adb("shell", "input", "text", "http://localhost:18099")
            time.sleep(2)
            self.tap("Connect")
            self.field("Username", "sample")
            self.field("Password", "sample-pass")
            self.adb("shell", "input", "keyevent", "KEYCODE_ESCAPE")
            time.sleep(2)
            self.tap("Sign in", last=True)
            self.find("Home overview")
            self.shot("01-home")
            time.sleep(1)
            self.swipe()
            self.shot("02-home-lower")
            self.swipe()
            self.swipe()
            self.shot("03-home-rooms")
            for _ in range(5):
                self.swipe(False)
            self.tap("Alarm")
            self.find("Mode")
            self.shot("04-alarm")
            self.scroll_to("Acknowledge")
            self.swipe()
            self.swipe()
            hit = [n for n in self.nodes() if n[0] == "Acknowledge" and n[1][3] < 2300][-1]
            self.tapb(hit[1])
            time.sleep(6)
            self.shot("05-alarm-refused-while-scrolled")
            for _ in range(4):
                self.swipe(False)
            self.tap("Disarmed")
            self.find("Disarm", "Disarm the alarm?")
            self.shot("06-disarm-dialog")
            self.tap("Cancel")
            node = self.scroll_to("Presence devices")
            self.tapb(node[1])
            self.find("Sample Pixel")
            self.shot("07-devices")
            self.tap("Remove")
            time.sleep(3)
            self.shot("08-remove-dialog")
            self.tap("Cancel")
            self.back()
            self.find("Mode", "Alarm")
            self.tap("Done")
            self.find("Home overview")
            self.tap("Settings")
            pair_state = self.scroll_to("Paired", "Pair device")
            if pair_state[0] == "Pair device":
                self.tapb(pair_state[1])
                prompt = self.find("Paired", "Cancel")
                if prompt[0] == "Cancel":
                    buttons = [bounds for label, bounds, _ in self.nodes() if label == "Pair device"]
                    self.tapb(max(buttons, key=lambda bounds: bounds[1]))
            self.find("Paired")
            self.shot("09-settings")
            for _ in range(3):
                self.swipe(False)
            done = [x for x in self.nodes() if x[0] == "Done"]
            if done:
                self.tapb(done[0][1])
            else:
                self.back()
            self.tap("Budget")
            self.find("Categories", "Summary", "Total", "Food")
            self.shot("10-budget")
            food = self.scroll_to("Food")
            self.shot("11-budget-categories")
            self.tapb(food[1])
            time.sleep(5)
            self.shot("12-category")
            self.back()
            self.back()
            self.find("Home overview")
            self.flag("expired", True)
            refresh = self.scroll_to("Refresh")
            self.tapb(refresh[1])
            self.find("Sign in", "Your session ended. Sign in again.", "Check the username*")
            self.shot("13-session-ended")
        finally:
            self.flag("expired", False)
            self.adb("shell", "rm", "-f", self.dump_path, check=False)
            if added_reverse:
                self.adb("reverse", "--remove", "tcp:18099", check=False)
            if mutated_settings:
                self._restore_setting("global", "window_animation_scale", prior_anim)
                self._restore_setting("secure", "show_ime_with_hard_keyboard", prior_ime)


def main() -> None:
    args = parse_args()
    apk_path = args.apk or os.path.join(L, f"{args.tag}.apk")
    EmulatorDriver(args.tag, args.serial, apk_path).run()


if __name__ == "__main__":
    main()
