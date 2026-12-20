"""A local stand-in for hestia with synthetic data only, for screenshots on an emulator."""
import json
import os
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

FLAGS = sys.argv[1]  # a directory; a file named like a flag switches it on
READY_TOKEN = sys.argv[2] if len(sys.argv) > 2 else ""


def on(flag_name):
    return os.path.exists(os.path.join(FLAGS, flag_name))


now = time.time()


def ev(i, kind, st, ack=None):
    return dict(
        id=f"e{i}", node=i, kind=kind, occurred_at=now - 3600 * 7 * i,
        state=st, acked_by=ack, acked_at=now if ack else None,
    )


EVENTS = (
    [ev(1, "door", "fired"), ev(2, "motion", "fired", "sample"), ev(3, "door", "cancelled")]
    + [ev(i, "door" if i % 2 else "motion", "fired") for i in range(4, 16)]
)


def dev(i, n, p, s, silent):
    return dict(
        device_id=f"d{i}", username="sample", device_name=n, platform=p,
        state=s, last_seen_at=now - 5400 * i, enrolled_at=now - 9e6, silent=silent,
    )


DEVICES = [dev(1, "Sample Pixel", "android", "home", False), dev(2, "Sample iPhone", "ios", "away", True)]


def iso(t):
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(t))


DISC = {
    "summary": {"total": 6, "confirmed": 5, "unknown": 1},
    "mode": "home",
    "globals": {
        "crib_temp": 21.4, "crib_temp_ts": iso(now - 120),
        "outdoor_temp": 4.2, "outdoor_humidity": 71,
        "outdoor_temp_ts": iso(now - 240), "outdoor_battery_ok": True,
    },
    "klima": {"file": "sample.ir", "power_on": {"cool": [20, 21, 22, 23, 24], "heat": [20, 22], "dry": [22]}, "presets": ["off"]},
    "klima_state": {"power": True, "mode": "cool", "temp": 22},
    "devices": {
        "7": {"name": "Ceiling light", "type": "light", "room": "Kitchen", "switch": True, "endpoints": None},
        "8": {"name": "Coffee plug", "type": "plug", "room": "Kitchen", "switch": False, "endpoints": None},
        "9": {"name": "Window blind", "type": "blind", "room": "Living room", "level": 60},
        "10": {"name": "Radiator", "type": "thermostat", "room": "Living room", "thermostat_on": True, "setpoint": 21, "temperature": 20.5},
    },
}
P = time.strftime("%Y-%m")


def budget(path, _q):
    if path.endswith("/categories"):
        return {"categories": [{"id": "food", "name": "Food", "color_hue": 120}, {"id": "home", "name": "Home", "color_hue": 30}, {"id": "fun", "name": "Fun", "color_hue": 280}]}
    if path.endswith("/charts"):
        return {"budget": {"period": P, "currency": "PLN"}, "series": {"months": [{"period": P, "start_budget": "3000.00", "spent": "1249.98"}]}}
    if path.endswith("/overview"):
        return {"period": P, "currencies": [{"currency": "PLN", "net_spending": "1249.98"}], "categories": [{"category_id": "food", "name": "Food", "currency": "PLN", "net_spending": "849.99"}]}
    if path.endswith("/transactions"):
        return {"period": P, "transactions": [], "filtered_total": 0, "next_cursor": None}
    with open(os.path.join(FLAGS, "spend.json"), encoding="utf-8") as handle:
        category_spend = json.load(handle)
    return {
        "period": P, "current_month": P, "currency": "PLN", "available_currencies": ["PLN", "EUR"],
        "summary": {"spent": "1249.98", "start_budget": "3000.00", "remaining": "1750.02"},
        "pace": None, "category_spend": category_spend,
    }


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, _f, *a):
        print(self.command, self.path.split("?")[0], a[1] if len(a) > 1 else "", flush=True)

    def out(self, code, body):
        b = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def handle_any(self):
        u = urlsplit(self.path)
        p = u.path
        n = int(self.headers.get("Content-Length") or 0)
        _ = self.rfile.read(n)
        if p == "/__screens_ready":
            return self.out(200, {"ok": True, "ready_token": READY_TOKEN})
        auth = self.headers.get("Authorization")
        if p == "/api/login":
            return self.out(200, {"ok": True, "user": "sample", "token": "sample-session"})
        if p == "/api/logout":
            return self.out(200, {"ok": True})
        if p == "/api/auth/features":
            return self.out(200, {"auth_contract": 2, "features": ["capabilities", "device_exchange", "budget_native_read"], "qr_origin": None})
        if not auth or on("expired"):
            return self.out(401, {"error": "unauthorized"})
        if p == "/api/whoami":
            return self.out(200, {"user": "sample", "role": "admin"})
        if p == "/api/discovery":
            return self.out(200, DISC)
        if p == "/api/me/capabilities":
            return self.out(200, {
                "user": "sample",
                "installation_permissions": ["ioc.view", "ioc.control", "alarm.view", "alarm.control", "system.manage_users", "presence.report"],
                "own_budget": {"can_view": True, "can_use_receipts": False, "permissions": ["budget.view"]},
                "delegated_receipts": None,
            })
        if p == "/api/auth/device-token":
            return self.out(200, {"token": "hdt1." + "A" * 43, "token_id": "sample-slot", "scope": "device", "actor": "sample", "owner": "sample", "owner_key": "A" * 43, "issued_permissions": ["budget.view"], "expires_at": "2099-01-03T00:00:00Z"})
        if p.endswith("/device-token/revoke"):
            return self.out(200, {"ok": True})
        if p == "/api/alarm/status":
            return self.out(404 if on("noalarm") else 200, {"mode": "auto", "mode_set_by": None, "mode_set_at": now, "effective_armed": on("armed"), "household": "occupied", "members": [{"username": "sample", "presence": "home"}], "last_event": None})
        if p == "/api/alarm/events":
            return self.out(200, {"events": EVENTS, "next_cursor": None})
        if p == "/api/alarm/events/ack" or p == "/api/alarm/mode":
            return self.out(403, {"error": "forbidden"})
        if p == "/api/alarm/devices":
            return self.out(200, {"devices": DEVICES})
        if p.startswith("/api/budget/analytics/"):
            return self.out(200, budget(p, parse_qs(u.query)))
        if p.endswith("/events"):
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Connection", "close")
            self.end_headers()
            try:
                while True:
                    self.wfile.write(b": ping\n\n")
                    self.wfile.flush()
                    time.sleep(5)
            except OSError:
                return
        self.out(404, {"error": "not_found"})

    do_GET = do_POST = do_PUT = do_DELETE = handle_any


if __name__ == "__main__":
    ThreadingHTTPServer(("127.0.0.1", 18099), H).serve_forever()
