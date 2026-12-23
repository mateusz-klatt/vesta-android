"""Walks one debug Vesta APK on a verified disposable emulator against mock.py and saves screenshots.

Prerequisites (enforced before any package uninstall or setting change):
- Explicit disposable emulator serial (`emulator-<port>` with `ro.kernel.qemu=1` or `ro.boot.qemu=1`).
- Debug Vesta APK (`package="ie.klatt.vesta"` and `android:debuggable="true"` in binary
  `AndroidManifest.xml`), because release builds reject cleartext `http://localhost:18099` traffic on master.
- English (`en*`) emulator locale and portrait display at least `1080x2300` (e.g. `pixel_7` `1080x2400`).
- Device reverse port `tcp:18099` must be free (`adb reverse --no-rebind`).
"""
import argparse
from datetime import datetime, timezone
import os
import re
import struct
import subprocess
import sys
import time
import uuid
import zipfile

L = os.path.dirname(os.path.abspath(__file__))
L_REAL = os.path.realpath(L)
SHOTS_BASE = os.path.realpath(os.path.join(L, "shots"))
ANDROID_NS = "http://schemas.android.com/apk/res/android"
EXPECTED_PACKAGE = "ie.klatt.vesta"
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"
ANDROID_DEBUGGABLE_ATTR = 0x0101000F
TYPE_INT_BOOLEAN = 0x12
TAG_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tag", help="single-component build label (e.g. before or after)")
    parser.add_argument(
        "--serial",
        default=os.environ.get("VESTA_SCREENS_SERIAL", ""),
        help="explicit disposable emulator serial (must match emulator-<digits>)",
    )
    parser.add_argument("--apk", help="optional explicit path to the debug APK (defaults to scripts/screens/<tag>.apk)")
    parser.add_argument(
        "--shots-root",
        help="fresh directory under scripts/screens/shots/ where <tag>/ will be created",
    )
    parser.add_argument(
        "--flags-dir",
        default=os.path.join(L, "flags"),
        help="flag directory shared with this run's mock.py instance",
    )
    return parser.parse_args()


def _decode_axml_strings(axml: bytes, offset: int, chunk_header_size: int, chunk_size: int) -> list[str]:
    if chunk_header_size < 28 or offset + 28 > len(axml):
        return []
    string_count, _style_count, flags, strings_start, _styles_start = struct.unpack_from("<IIIII", axml, offset + 8)
    is_utf8 = (flags & 0x00000100) != 0
    offsets_base = offset + chunk_header_size
    if offsets_base + string_count * 4 > offset + chunk_size:
        return []
    string_offsets = struct.unpack_from(f"<{string_count}I", axml, offsets_base) if string_count else ()
    pool_base = offset + strings_start
    chunk_end = offset + chunk_size
    strings: list[str] = []
    for rel in string_offsets:
        pos = pool_base + rel
        if pos >= chunk_end:
            strings.append("")
            continue
        if is_utf8:
            # UTF-8 length prefix: 1 or 2 bytes of UTF-16 char len, then 1 or 2 bytes of UTF-8 byte len.
            if pos < chunk_end and (axml[pos] & 0x80):
                pos += 2
            else:
                pos += 1
            if pos >= chunk_end:
                strings.append("")
                continue
            if axml[pos] & 0x80:
                if pos + 1 >= chunk_end:
                    strings.append("")
                    continue
                byte_len = ((axml[pos] & 0x7F) << 8) | axml[pos + 1]
                pos += 2
            else:
                byte_len = axml[pos]
                pos += 1
            raw = axml[pos : min(pos + byte_len, chunk_end)]
            strings.append(raw.decode("utf-8", "replace"))
        else:
            if pos + 2 > chunk_end:
                strings.append("")
                continue
            char_len = struct.unpack_from("<H", axml, pos)[0]
            pos += 2
            if char_len & 0x8000:
                if pos + 2 > chunk_end:
                    strings.append("")
                    continue
                low = struct.unpack_from("<H", axml, pos)[0]
                char_len = ((char_len & 0x7FFF) << 16) | low
                pos += 2
            byte_len = char_len * 2
            raw = axml[pos : min(pos + byte_len, chunk_end)]
            strings.append(raw.decode("utf-16le", "replace"))
    return strings


def is_debuggable_apk(apk_path: str, expected_package: str = EXPECTED_PACKAGE) -> bool:
    """Verify binary AndroidManifest.xml declares package=expected_package and application debuggable=true."""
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
    strings: list[str] = []
    res_ids: tuple[int, ...] = ()
    package_name: str | None = None
    debuggable: bool | None = None
    depth = 0

    def pool_str(idx: int) -> str | None:
        return strings[idx] if 0 <= idx < len(strings) else None

    while offset + 8 <= total_size:
        chunk_type, chunk_header_size, chunk_size = struct.unpack_from("<HHI", axml, offset)
        if chunk_size < 8 or offset + chunk_size > total_size:
            break
        if chunk_type == 0x0001:  # RES_STRING_POOL_TYPE
            strings = _decode_axml_strings(axml, offset, chunk_header_size, chunk_size)
        elif chunk_type == 0x0180:  # RES_XML_RESOURCE_MAP_TYPE
            count = max(0, (chunk_size - chunk_header_size) // 4)
            if offset + chunk_header_size + count * 4 <= offset + chunk_size:
                res_ids = struct.unpack_from(f"<{count}I", axml, offset + chunk_header_size)
        elif chunk_type == 0x0102:  # RES_XML_START_ELEMENT_TYPE
            depth += 1
            ext_offset = offset + chunk_header_size
            if ext_offset + 20 <= offset + chunk_size:
                _ns_idx, elem_name_idx, attr_start, attr_size, attr_count = struct.unpack_from(
                    "<IIHHH", axml, ext_offset
                )
                elem_name = pool_str(elem_name_idx)
                base = ext_offset + attr_start
                for idx in range(attr_count):
                    pos = base + idx * attr_size
                    if pos + 20 > offset + chunk_size:
                        break
                    attr_ns_idx, name_idx, raw_idx, typed_word, data = struct.unpack_from("<IIIII", axml, pos)
                    attr_ns = pool_str(attr_ns_idx) if attr_ns_idx != 0xFFFFFFFF else None
                    attr_name = pool_str(name_idx)
                    attr_res_id = res_ids[name_idx] if 0 <= name_idx < len(res_ids) else 0
                    data_type = (typed_word >> 24) & 0xFF
                    if (
                        depth == 1
                        and elem_name == "manifest"
                        and attr_ns is None
                        and attr_name == "package"
                        and package_name is None
                    ):
                        package_name = pool_str(raw_idx) if raw_idx != 0xFFFFFFFF else None
                        if package_name is None and data_type == 0x03:  # TYPE_STRING
                            package_name = pool_str(data)
                    elif (
                        depth == 2
                        and elem_name == "application"
                        and debuggable is None
                        and attr_res_id == ANDROID_DEBUGGABLE_ATTR
                        and attr_ns == ANDROID_NS
                    ):
                        debuggable = data_type == TYPE_INT_BOOLEAN and data != 0
        elif chunk_type == 0x0103:  # RES_XML_END_ELEMENT_TYPE
            depth = max(0, depth - 1)
        offset += chunk_size

    return package_name == expected_package and debuggable is True


def resolve_output_dir(tag: str, shots_root: str | None) -> str:
    if not TAG_RE.fullmatch(tag or "") or tag in {".", ".."}:
        raise SystemExit(f"Invalid build label {tag!r}; expected {TAG_RE.pattern}")
    if os.path.islink(os.path.join(L, "shots")):
        raise SystemExit("Refusing symlinked scripts/screens/shots directory")
    if shots_root is None:
        stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        root = os.path.realpath(os.path.join(SHOTS_BASE, f"run-{stamp}-{uuid.uuid4().hex[:8]}"))
    else:
        root = os.path.realpath(shots_root)
    if root != SHOTS_BASE and not root.startswith(SHOTS_BASE + os.sep):
        raise SystemExit(f"Refusing --shots-root outside {SHOTS_BASE}: {shots_root!r}")
    out_dir = os.path.join(root, tag)
    if os.path.lexists(out_dir):
        raise SystemExit(f"Refusing to overwrite existing output directory: {out_dir}")
    return out_dir


class EmulatorDriver:
    def __init__(
        self,
        tag: str,
        serial: str,
        apk_path: str,
        shots_root: str | None = None,
        flags_dir: str | None = None,
    ):
        if not re.fullmatch(r"emulator-[0-9]+", serial or ""):
            raise SystemExit(f"Refusing to run without an explicit emulator-* serial (got {serial!r})")
        self.out_dir = resolve_output_dir(tag, shots_root)
        resolved_flags = os.path.realpath(flags_dir or os.path.join(L, "flags"))
        if resolved_flags != L_REAL and not resolved_flags.startswith(L_REAL + os.sep):
            raise SystemExit(f"Refusing --flags-dir outside {L_REAL}: {flags_dir!r}")
        if not os.path.isdir(resolved_flags):
            raise SystemExit(f"Missing --flags-dir directory: {resolved_flags}")
        if not is_debuggable_apk(apk_path):
            raise SystemExit(
                f"Refusing to run: {apk_path} is missing, not package {EXPECTED_PACKAGE}, or not debuggable"
            )
        self.tag = tag
        self.serial = serial
        self.apk_path = apk_path
        self.flags_dir = resolved_flags

    def adb(self, *args: str, raw: bool = False, check: bool = True, timeout: int = 300):
        proc = subprocess.run(["adb", "-s", self.serial, *args], capture_output=True, timeout=timeout)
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

    def flag(self, name: str, enabled: bool) -> None:
        path = os.path.join(self.flags_dir, name)
        if enabled:
            with open(path, "w", encoding="utf-8"):
                pass
        elif os.path.exists(path):
            os.remove(path)

    def nodes(self, retries: int = 3):
        last_err = "uiautomator dump produced no hierarchy"
        for attempt in range(max(1, retries)):
            dump_path = f"/data/local/tmp/vesta-screens-{os.getpid()}-{uuid.uuid4().hex}.xml"
            xml_text = ""
            try:
                self.adb("shell", "uiautomator", "dump", dump_path)
                xml_text = self.adb("shell", "cat", dump_path)
            except Exception as exc:
                last_err = str(exc)
            finally:
                try:
                    self.adb("shell", "rm", "-f", dump_path, timeout=30)
                except Exception as cleanup_exc:
                    print(f"warning: failed to remove temporary dump {dump_path}: {cleanup_exc}", file=sys.stderr)
            if "</hierarchy>" in xml_text:
                out = []
                for match in re.finditer(r"<node [^>]*>", xml_text):
                    node = match.group(0)
                    attr = lambda key: (re.search(rf' {key}="([^"]*)"', node) or [None, ""])[1]
                    bounds = list(map(int, re.findall(r"\d+", attr("bounds"))))
                    if len(bounds) == 4:
                        out.append((attr("text") or attr("content-desc"), bounds, attr("class")))
                return out
            if attempt + 1 < retries:
                time.sleep(1 + attempt)
        raise RuntimeError(f"Failed to read fresh UIAutomator hierarchy after {retries} attempt(s): {last_err}")

    def find(self, *labels: str, wait: int = 180, last: bool = False):
        deadline = time.time() + wait
        while True:
            try:
                ns = self.nodes(retries=1)
            except RuntimeError as exc:
                if time.time() > deadline:
                    raise
                time.sleep(1)
                continue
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
            self.adb("shell", "settings", "delete", namespace, key, timeout=30)
        else:
            self.adb("shell", "settings", "put", namespace, key, previous, timeout=30)

    def _is_package_installed(self) -> bool:
        listing = self.adb("shell", "pm", "list", "packages", EXPECTED_PACKAGE)
        target = f"package:{EXPECTED_PACKAGE}"
        return any(line.strip() == target for line in listing.splitlines())

    def _ensure_clean_uninstall(self) -> None:
        if not self._is_package_installed():
            return
        uninstall_out = self.adb("uninstall", EXPECTED_PACKAGE, check=False).strip()
        still_installed = self._is_package_installed()
        if "Success" not in uninstall_out or still_installed:
            raise RuntimeError(
                f"Clean uninstall of {EXPECTED_PACKAGE} failed (out={uninstall_out!r}, installed={still_installed})"
            )

    def run(self) -> None:
        self.verify_emulator_prerequisites()
        os.makedirs(os.path.dirname(self.out_dir), exist_ok=True)
        os.makedirs(self.out_dir, exist_ok=False)

        prior_anim = self._read_setting("global", "window_animation_scale")
        prior_ime = self._read_setting("secure", "show_ime_with_hard_keyboard")
        acquired_reverse = False
        touched_flags = False
        mutated_anim = False
        mutated_ime = False
        walk_failed = False
        try:
            self.adb("reverse", "--no-rebind", "tcp:18099", "tcp:18099")
            acquired_reverse = True
            touched_flags = True
            for flag_name in ("expired", "armed", "noalarm"):
                self.flag(flag_name, False)

            self._ensure_clean_uninstall()
            install_out = self.adb("install", "-R", "-g", self.apk_path).strip()
            if "Success" not in install_out:
                raise RuntimeError(f"APK install did not report Success: {install_out}")
            print(install_out, flush=True)

            self.adb("shell", "settings", "put", "global", "window_animation_scale", "0")
            mutated_anim = True
            self.adb("shell", "settings", "put", "secure", "show_ime_with_hard_keyboard", "0")
            mutated_ime = True

            self.adb("shell", "am", "start", "-W", "-n", f"{EXPECTED_PACKAGE}/.MainActivity")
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
        except BaseException:
            walk_failed = True
            raise
        finally:
            cleanup_errors: list[str] = []

            def run_cleanup(label: str, action) -> None:
                try:
                    action()
                except Exception as exc:
                    cleanup_errors.append(f"{label}: {exc}")

            if touched_flags:
                run_cleanup("reset expired flag", lambda: self.flag("expired", False))
            if acquired_reverse:
                run_cleanup("remove adb reverse", lambda: self.adb("reverse", "--remove", "tcp:18099", timeout=30))
            if mutated_anim:
                run_cleanup(
                    "restore window_animation_scale",
                    lambda: self._restore_setting("global", "window_animation_scale", prior_anim),
                )
            if mutated_ime:
                run_cleanup(
                    "restore show_ime_with_hard_keyboard",
                    lambda: self._restore_setting("secure", "show_ime_with_hard_keyboard", prior_ime),
                )

            if cleanup_errors:
                for message in cleanup_errors:
                    print(f"cleanup error: {message}", file=sys.stderr)
                if not walk_failed:
                    raise RuntimeError("Emulator cleanup failed: " + "; ".join(cleanup_errors))


def main() -> None:
    args = parse_args()
    if not TAG_RE.fullmatch(args.tag or "") or args.tag in {".", ".."}:
        raise SystemExit(f"Invalid build label {args.tag!r}; expected {TAG_RE.pattern}")
    apk_path = args.apk or os.path.join(L, f"{args.tag}.apk")
    EmulatorDriver(args.tag, args.serial, apk_path, args.shots_root, args.flags_dir).run()


if __name__ == "__main__":
    main()
