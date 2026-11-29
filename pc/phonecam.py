#!/usr/bin/env python3
"""PhoneCam for PC - use your Android phone's camera as a webcam over USB.

Plug in the phone -> this app finds it with adb, opens PhoneCam on the
phone, forwards the stream through the cable and publishes it as:
  * a virtual webcam (pick "PhoneCam" / "OBS Virtual Camera" in Zoom, Teams,
    Discord, OBS "Video Capture Device", ...)
  * an MJPEG feed at http://127.0.0.1:8090/video  (OBS: Media Source / Browser)
"""
import argparse
import io
import json
import os
import re
import platform
import queue
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import cv2
import numpy as np
from PIL import Image

APP_NAME = "PhoneCam"


def _read_version():
    for base in (Path(getattr(sys, "_MEIPASS", "")), Path(__file__).resolve().parent.parent,
                 Path(__file__).resolve().parent):
        try:
            return (base / "VERSION").read_text().strip()
        except OSError:
            pass
    return "dev"


APP_VERSION = _read_version()
PHONE_PORT = 4747
FEED_PORT = 8090
PACKAGE = "com.phonecam.app"
SIZES = {"720p": (1280, 720), "1080p": (1920, 1080), "1440p": (2560, 1440), "4K": (3840, 2160)}
IS_WIN = platform.system() == "Windows"
NO_WINDOW = 0x08000000 if IS_WIN else 0  # don't flash console windows for adb on Windows


# ===================================================================== logging
def log_path() -> Path:
    """Where the log file lives (users can send it when something goes wrong)."""
    if IS_WIN:
        base = Path(os.environ.get("LOCALAPPDATA", Path.home())) / "PhoneCam"
    elif platform.system() == "Darwin":
        base = Path.home() / "Library" / "Logs" / "PhoneCam"
    else:
        base = Path(os.environ.get("XDG_STATE_HOME", Path.home() / ".local" / "state")) / "phonecam"
    base.mkdir(parents=True, exist_ok=True)
    return base / "phonecam.log"


class FileLog:
    def __init__(self):
        self.path = None
        self._f = None
        try:
            self.path = log_path()
            if self.path.exists() and self.path.stat().st_size > 2_000_000:
                self.path.replace(self.path.with_suffix(".old.log"))
            self._f = open(self.path, "a", encoding="utf-8", buffering=1)
        except OSError:
            pass

    def write(self, msg):
        if self._f:
            try:
                self._f.write(time.strftime("%Y-%m-%d %H:%M:%S ") + msg + "\n")
            except (OSError, ValueError):
                pass


FILE_LOG = FileLog()


def _config_path():
    try:
        return log_path().parent / "settings.json"
    except OSError:
        return None


def load_config():
    p = _config_path()
    try:
        return json.loads(p.read_text()) if p and p.exists() else {}
    except (OSError, ValueError):
        return {}


def save_config(cfg):
    p = _config_path()
    if p:
        try:
            p.write_text(json.dumps(cfg, indent=2))
        except OSError:
            pass


class WrongCode(Exception):
    pass


DISCOVERY_PORT = 4748


def local_ipv4s():
    ips = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except OSError:
        pass
    try:
        u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        u.connect(("10.255.255.255", 1))
        ips.add(u.getsockname()[0])
        u.close()
    except OSError:
        pass
    return {ip for ip in ips if not ip.startswith("127.")}


def discover_phones(timeout=1.5):
    """Ask the local network 'PHONECAM?' -> [(ip, name, kind)], USB-tethering addresses first.

    kind: "tether" (USB cable network, fast) or "wifi"."""
    targets = {"255.255.255.255"} | {ip.rsplit(".", 1)[0] + ".255" for ip in local_ipv4s()}
    targets |= {t for t in os.environ.get("PHONECAM_DISCOVER_EXTRA", "").split(",") if t}
    found = {}
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        s.bind(("0.0.0.0", 0))
        s.settimeout(0.25)
        end = time.monotonic() + timeout
        next_send = 0.0
        while time.monotonic() < end:
            if time.monotonic() >= next_send:          # repeat: Wi-Fi drops broadcast packets often
                next_send = time.monotonic() + 0.5
                for t in targets:
                    try:
                        s.sendto(b"PHONECAM?", (t, DISCOVERY_PORT))
                    except OSError:
                        pass
            try:
                data, (ip, _) = s.recvfrom(2048)
                info = json.loads(data)
                if info.get("phonecam") == 1:
                    name = info.get("name", "phone")
                    found.setdefault(ip, (name, "wifi"))
                    for a in info.get("addrs", []):          # all of the phone's addresses
                        if a.get("ip"):
                            found[a["ip"]] = (name, a.get("kind", "wifi"))
            except (socket.timeout, ValueError, OSError):
                pass
    finally:
        s.close()
    items = [(ip, n, k) for ip, (n, k) in found.items()]
    return sorted(items, key=lambda t: 0 if t[2] == "tether" else 1)


# ===================================================================== adb
def find_adb():
    exe = "adb.exe" if IS_WIN else "adb"
    bases = [Path(getattr(sys, "_MEIPASS", "")), Path(__file__).resolve().parent]
    for b in bases:
        for p in (b / exe, b / "platform-tools" / exe):
            if p.is_file():
                return str(p)
    found = shutil.which("adb")
    if found:
        return found
    home = Path.home()
    for p in (home / "AppData/Local/Android/Sdk/platform-tools" / exe,
              home / "Library/Android/sdk/platform-tools" / exe,
              home / "Android/Sdk/platform-tools" / exe):
        if p.is_file():
            return str(p)
    return None


def bundled_apk():
    """The phone app shipped inside the PC app (so the PC can install/update it over USB)."""
    for p in (Path(getattr(sys, "_MEIPASS", "")) / "PhoneCam.apk",
              Path(__file__).resolve().parent / "PhoneCam.apk",
              Path(__file__).resolve().parent.parent / "android/app/build/outputs/apk/release/app-release.apk"):
        if p.is_file():
            return p
    return None


def version_tuple(v):
    try:
        t = tuple(int(x) for x in str(v).strip().lstrip("vV").split("."))
        return t if len(t) == 3 else None
    except ValueError:
        return None


class Adb:
    def __init__(self, path):
        self.path = path

    def run(self, *args, timeout=10):
        r = subprocess.run([self.path, *args], capture_output=True, text=True,
                           timeout=timeout, creationflags=NO_WINDOW)
        return r.returncode, (r.stdout + r.stderr).strip()

    def devices(self):
        """-> (list of (serial, state, details), raw output). state: device | unauthorized | offline | ..."""
        r = subprocess.run([self.path, "devices", "-l"], capture_output=True, text=True,
                           timeout=15, creationflags=NO_WINDOW)
        devs = []
        for line in r.stdout.splitlines():
            line = line.strip()
            if not line or line.startswith("List of devices") or line.startswith("*"):
                continue
            parts = line.split()
            if len(parts) >= 2:
                devs.append((parts[0], parts[1], " ".join(parts[2:])))
        return devs, (r.stdout + r.stderr).strip()

    def restart(self):
        self.run("kill-server", timeout=15)
        self.run("start-server", timeout=20)


# ===================================================================== outputs
class VirtualCam:
    def __init__(self, size, fps, device=None):
        self.size, self.fps, self.device = size, fps, device
        self.cam = None
        self.error = None
        self.name = None

    def open(self):
        self.close()
        try:
            import pyvirtualcam
        except Exception as e:  # pragma: no cover
            self.error = f"pyvirtualcam missing: {e}"
            return
        w, h = self.size
        kw = {}
        if self.device:
            kw["device"] = self.device
        attempts = []
        if IS_WIN:
            # Unity Capture shows up as its own camera; otherwise fall back to OBS's.
            attempts = [{"backend": "unitycapture", **kw}, {"backend": "obs", **kw}]
        elif platform.system() == "Linux" and not self.device:
            attempts = [{"device": d} for d in v4l2loopback_devices()] or [{}]
        else:
            attempts = [kw]
        last = None
        for a in attempts:
            try:
                self.cam = pyvirtualcam.Camera(w, h, self.fps, fmt=pyvirtualcam.PixelFormat.BGR, **a)
                self.name = self.cam.device
                self.error = None
                return
            except Exception as e:
                last = e
        self.error = str(last)

    def send(self, rgb_array):
        if self.cam:
            try:
                self.cam.send(rgb_array)
            except Exception as e:
                self.error = str(e)
                self.close()

    def close(self):
        if self.cam:
            try:
                self.cam.close()
            except Exception:
                pass
        self.cam = None


def v4l2loopback_devices():
    out = []
    for p in sorted(Path("/sys/class/video4linux").glob("video*")):
        try:
            if "loopback" in (p / "device" / "driver" / "module").resolve().name or \
               "PhoneCam" in (p / "name").read_text() or "loopback" in (p / "name").read_text().lower():
                out.append(f"/dev/{p.name}")
        except OSError:
            pass
    return out


class FeedServer:
    """MJPEG over HTTP so OBS (Media Source) or a browser can show the camera."""

    def __init__(self, port):
        self.port = port
        self.cond = threading.Condition()
        self.jpeg = None
        self.viewers = 0
        feed = self

        class H(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_GET(self):
                if self.path.startswith("/video"):
                    self.send_response(200)
                    self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
                    self.send_header("Cache-Control", "no-cache")
                    self.end_headers()
                    feed.viewers += 1
                    try:
                        while True:
                            with feed.cond:
                                feed.cond.wait(2)
                                jpg = feed.jpeg
                            if jpg is None:
                                continue
                            self.wfile.write(b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                                             + str(len(jpg)).encode() + b"\r\n\r\n" + jpg + b"\r\n")
                    except (BrokenPipeError, ConnectionResetError, OSError):
                        return
                    finally:
                        feed.viewers -= 1
                elif self.path in ("/", "/index.html"):
                    body = (b"<!doctype html><title>PhoneCam</title><body style='margin:0;background:#000'>"
                            b"<img src='/video' style='width:100vw;height:100vh;object-fit:contain'>")
                    self.send_response(200)
                    self.send_header("Content-Type", "text/html")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                else:
                    self.send_error(404)

        self.httpd = ThreadingHTTPServer(("127.0.0.1", port), H)
        self.httpd.daemon_threads = True
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    def publish(self, jpg):
        with self.cond:
            self.jpeg = jpg
            self.cond.notify_all()


# ===================================================================== engine
# phone reports how far (clockwise) the picture must be turned to be upright
ROTATE = {90: cv2.ROTATE_90_CLOCKWISE, 180: cv2.ROTATE_180, 270: cv2.ROTATE_90_COUNTERCLOCKWISE}


class Engine:
    def __init__(self, size="1080p", fps=30, mirror="auto", extra_rotate=0,
                 vcam_device=None, use_adb=True, host="127.0.0.1", feed_port=FEED_PORT):
        self.size_name = size
        self.fps = fps
        self.mirror = mirror          # "auto" (front camera only) | "on" | "off"
        self.extra_rotate = extra_rotate
        self.host = host
        self.adb = Adb(find_adb()) if use_adb and find_adb() else None
        self.use_adb = use_adb
        self.vcam = VirtualCam(SIZES[size], fps, vcam_device)
        self.feed = None
        self.feed_port = feed_port
        self.status = "Starting…"
        self.connected = False
        self.fps_now = 0.0
        self.src_size = ""
        self.preview = None            # latest small PIL image for the GUI
        self.preview_lock = threading.Lock()
        self._stop = threading.Event()
        self._reopen = threading.Event()
        self._launched_for = set()
        self.log = queue.Queue()
        self.phone = None               # latest state dict from the phone (caps, settings, lenses…)
        self.phone_version = 0          # bumps on every new state
        self._sock = None
        self._send_lock = threading.Lock()
        self._last_rot = 0
        self._last_mirror = False
        self.proc_ms = 0.0               # PC time per frame (decode + webcam + preview)
        self._src_wh = (0, 0)
        self._canvas = None
        self.receiving = False           # True once camera pictures actually arrive
        self._last_adb_raw = None
        self._no_phone_since = 0.0
        self._apk_checked = set()
        cfg = load_config()
        self.wifi_code = cfg.get("wifi_code")    # 6-digit code shown on the phone
        self.wifi_ip = cfg.get("wifi_ip")        # last address the phone had
        self.wifi_note = ""                      # Wi-Fi status for the window
        self.wifi_wrong = False
        self.link = None                         # "usb" | "wifi" while connected
        self.usb_status = ""
        self._wifi_fails = 0
        self._wifi_kind = cfg.get("wifi_kind", "wifi")
        self._ever_connected = False
        self._last_delay_log = 0.0
        self._usb_fails = 0
        self._usb_bad_until = 0.0     # adb USB recently failed: don't use / switch to it until then
        self._tether_bad_until = 0.0  # same for USB tethering
        self._got_frames = False
        self.phone_status = {}           # heartbeat from the phone (frames seen/encoded, problems)
        self._last_frame_t = 0.0
        self._frame_errors = 0
        self._last_preview = 0.0

    # ---- control
    def start(self):
        self._log(f"PhoneCam {APP_VERSION} starting ({platform.system()} {platform.release()})")
        if self.adb:
            try:
                self._log(f"adb: {self.adb.path}\n" + self.adb.run("version")[1].splitlines()[0])
            except Exception as e:
                self._log(f"adb: {self.adb.path} (version check failed: {e})")
        elif self.use_adb:
            self._log("adb not found")
        try:
            self.feed = FeedServer(self.feed_port)
        except OSError as e:
            self._log(f"OBS feed port {self.feed_port} busy: {e}")
        self.vcam.open()
        self._report_vcam()
        threading.Thread(target=self._loop, daemon=True).start()

    def stop(self):
        self._stop.set()
        self.vcam.close()
        # adb keeps a background server running after we exit; it would lock files for the next update
        if self.adb and self.use_adb:
            try:
                self.adb.run("kill-server", timeout=5)
            except Exception:
                pass

    def restart_usb(self):
        """Restart the adb server (fixes a stuck USB link) and reopen the app on the phone."""
        if self.adb:
            self._log("Restarting the USB connection (adb)…")
            self._launched_for.clear()
            self._last_adb_raw = None
            threading.Thread(target=self.adb.restart, daemon=True).start()

    def set_size(self, name):
        self.size_name = name
        self.vcam.size = SIZES[name]
        self._reopen.set()

    def _report_vcam(self):
        if self.vcam.cam:
            self._log(f"Virtual camera ready: {self.vcam.name} {self.vcam.size[0]}x{self.vcam.size[1]}")
        else:
            self._log("Virtual camera not available: " + (self.vcam.error or "?"))
            self._log(vcam_help())

    def _log(self, msg):
        print(msg, flush=True)
        FILE_LOG.write(msg)
        self.log.put(msg)

    def _set_status(self, s):
        if s != self.status:
            self.status = s
            self._log(s)

    # ---- link
    def _prepare_usb(self):
        """Return True when a phone is ready and port forwarding is in place."""
        if not self.use_adb:
            return True
        if not self.adb:
            self.adb = Adb(find_adb()) if find_adb() else None
            if not self.adb:
                self._usb_msg("adb not found - reinstall PhoneCam or install Android platform-tools")
                return False
        try:
            devs, raw = self.adb.devices()
        except Exception as e:
            self._usb_msg(f"USB tool (adb) error: {e}")
            return False
        if raw != self._last_adb_raw:          # log every change of what adb sees (for support)
            self._last_adb_raw = raw
            self._log("adb devices:\n" + (raw or "(no output)"))
        ready = [d[0] for d in devs if d[1] == "device"]
        if not ready:
            states = {d[1] for d in devs}
            if "unauthorized" in states:
                self._usb_msg("Phone found: tap 'Allow' on the USB debugging popup on the phone "
                                 "(if no popup: Developer options -> Revoke USB debugging authorizations, replug)")
            elif "offline" in states:
                self._usb_msg("Phone found but the USB link is offline - reconnecting… (unplug/replug if it stays)")
                self.adb.run("reconnect", "offline", timeout=15)
            elif "no" in states or "permissions" in raw:
                self._usb_msg("Phone found but no permission to use it (Linux: add a udev rule for the phone)")
            elif devs:
                self._usb_msg(f"Phone found in '{devs[0][1]}' mode - restart the phone normally")
            else:
                if not self._no_phone_since:
                    self._no_phone_since = time.monotonic()
                waited = time.monotonic() - self._no_phone_since
                if waited < 8:
                    self._usb_msg("Plug in your phone with the USB cable (USB debugging on)")
                else:
                    self._usb_msg("No phone found over USB. Check on the phone: USB debugging ON, "
                                     "Samsung 'Auto Blocker' OFF, USB mode 'File transfer', and use a data cable")
                self._launched_for.clear()
            return False
        self._no_phone_since = 0.0
        serial = ready[0]
        if serial not in self._apk_checked:
            self._apk_checked.add(serial)
            try:
                self._ensure_phone_app(serial)
            except Exception:
                self._log("Phone app install/update failed:\n" + traceback.format_exc())
        code, out = self.adb.run("-s", serial, "forward", f"tcp:{PHONE_PORT}", f"tcp:{PHONE_PORT}")
        if code != 0:
            self._usb_msg(f"adb forward failed: {out}")
            return False
        if serial not in self._launched_for:
            self._launched_for.add(serial)
            self._usb_msg("Phone connected - opening PhoneCam on the phone…")
            self.adb.run("-s", serial, "shell", "am", "start", "-n", f"{PACKAGE}/.MainActivity")
            time.sleep(1.5)
        return True

    def _usb_msg(self, msg):
        """USB status; shown as the main status only when Wi-Fi isn't set up."""
        self.usb_status = msg
        if not self.wifi_code:
            self._set_status(msg)

    # ---- Wi-Fi
    def pair_wifi(self, code, ip=None):
        code = "".join(ch for ch in str(code) if ch.isdigit())
        if len(code) != 6:
            self.wifi_note = "The code has 6 digits - look at the Wi-Fi panel on the phone"
            return False
        self.wifi_code, self.wifi_wrong, self._wifi_fails = code, False, 0
        if ip:
            self.wifi_ip = ip.strip()
        self.wifi_note = "Looking for the phone on Wi-Fi…"
        self._save_wifi()
        self._log(f"Wi-Fi code entered{' with address ' + ip if ip else ''}")
        return True

    def forget_wifi(self):
        self.wifi_code = self.wifi_ip = None
        self.wifi_note = ""
        self._save_wifi()
        if self.link in ("wifi", "tether") and self._sock:
            hard_close(self._sock)

    def _save_wifi(self):
        cfg = load_config()
        cfg["wifi_code"], cfg["wifi_ip"], cfg["wifi_kind"] = self.wifi_code, self.wifi_ip, getattr(self, "_wifi_kind", "wifi")
        save_config(cfg)

    def _wifi_candidates(self):
        """[(ip, kind)] to try: USB tethering first (fast cable), then the saved / found Wi-Fi addresses."""
        if self.wifi_ip and self._wifi_fails < 2:
            return [(self.wifi_ip, self._wifi_kind)]
        self.wifi_note = "Looking for the phone (Wi-Fi / USB tethering)…"
        self._set_status("Looking for the phone… (on the phone: open PhoneCam, tap the Wi-Fi button)")
        phones = discover_phones()
        if not phones:
            self.wifi_note = ("Phone not found. Check: PhoneCam open on the phone with its Wi-Fi switch ON, and the phone "
                              "on the same Wi-Fi as this PC (or USB tethering on). You can also type the phone address "
                              "shown under the code.")
            self._set_status("Phone not found - retrying…")
            return []
        self._log("Found: " + ", ".join(f"{n} {i} ({k})" for i, n, k in phones))
        cands = [(ip, k) for ip, _, k in phones]
        tether = [c for c in cands if c[1] == "tether"]
        rest = [c for c in cands if c[1] != "tether"]
        rest.sort(key=lambda c: 0 if c[0] == self.wifi_ip else 1)   # last working Wi-Fi address next
        self._wifi_fails = 0
        return tether + rest

    def _ensure_phone_app(self, serial):
        """Install PhoneCam on the phone, or update it, from the copy bundled in this PC app."""
        apk = bundled_apk()
        mine = version_tuple(APP_VERSION)
        _, out = self.adb.run("-s", serial, "shell", "dumpsys", "package", PACKAGE, timeout=20)
        m = re.search(r"versionName=(\S+)", out)
        installed = m.group(1) if m else None
        self._log(f"Phone app installed: {installed or 'no'}; bundled: {APP_VERSION if apk else 'none'}")
        if not apk:
            return
        if installed and (mine is None or (version_tuple(installed) or (0, 0, 0)) >= mine):
            return                                   # already up to date
        self._set_status(f"Updating PhoneCam on the phone ({installed} -> {APP_VERSION})…" if installed
                         else "Installing PhoneCam on the phone…")
        code, out = self.adb.run("-s", serial, "install", "-r", str(apk), timeout=240)
        if "Success" not in out and ("UPDATE_INCOMPATIBLE" in out or "signatures do not match" in out.lower()):
            # A differently signed copy is installed. Never uninstall it by ourselves (that would wipe the
            # phone's settings and Wi-Fi code); just keep using the app that's there.
            self._log(f"Phone app {installed} has a different signature than the bundled {APP_VERSION} - "
                      "leaving it as it is")
            return
        if "Success" in out:
            self._log(f"PhoneCam {APP_VERSION} installed on the phone")
            self._launched_for.discard(serial)
        else:
            self._log("Installing the phone app failed:\n" + out)
            if "USER_RESTRICTED" in out or "INSTALL_CANCELED" in out:
                self._set_status("The phone blocked the install: allow 'Install via USB' in Developer options, "
                                 "then unplug and replug")
                self._apk_checked.discard(serial)
                time.sleep(3)

    def _loop(self):
        while not self._stop.is_set():
            usb_ok = time.monotonic() > self._usb_bad_until or not self.wifi_code
            usb = self.use_adb and usb_ok and self._prepare_usb()
            if usb:                                   # cable: best picture, least delay
                self._session("127.0.0.1", None, "usb")
                if self._got_frames:
                    self._usb_fails = 0
                else:
                    # adb sees the phone but no pictures came: after 2 tries use Wi-Fi/tethering for a while
                    self._usb_fails += 1
                    if self._usb_fails >= 2 and self.wifi_code:
                        self._usb_bad_until = time.monotonic() + 90
                        self._usb_fails = 0
                        self._log("USB debugging link isn't delivering pictures - using Wi-Fi / tethering for now")
            elif self.wifi_code and not self.wifi_wrong:
                cands = self._wifi_candidates()
                if not cands:
                    time.sleep(2)
                    continue
                if time.monotonic() < self._tether_bad_until:      # tethering failed recently: Wi-Fi first
                    cands = sorted(cands, key=lambda c: 1 if c[1] == "tether" else 0)
                for ip, kind in cands:
                    connected = self._session(ip, self.wifi_code, kind)
                    if kind == "tether" and not self._got_frames:
                        self._tether_bad_until = time.monotonic() + 90
                        if connected:
                            self._log("USB tethering link isn't delivering pictures - using Wi-Fi for now")
                    if (connected and self._got_frames) or self.wifi_wrong or self._stop.is_set():
                        break
                else:
                    self._wifi_fails = 2              # none answered: search the network again next time
                    self.wifi_note = "Can't reach the phone on Wi-Fi - searching again…"
            elif not self.use_adb:                    # developer mode: --no-adb --host
                self._session(self.host, None, "usb")
            else:
                time.sleep(1.5)

    def _session(self, host, code, link):
        """One connection to the phone. Returns True if it connected at all (self._got_frames: pictures came)."""
        was_connected = False
        self._got_frames = False
        try:
            self._stream(host, code, link)
        except WrongCode:
            self.wifi_wrong = True
            self.wifi_note = "Wrong code. Type the code shown on the phone again."
            self._set_status("Wrong Wi-Fi code - type the code shown on the phone")
            self._log("Phone refused the Wi-Fi code")
        except (OSError, ConnectionError, struct.error, ValueError) as e:
            if self.connected:
                self._log(f"Stream ended: {type(e).__name__}: {e}")
            elif link in ("wifi", "tether"):
                self._wifi_fails += 1
                self._log(f"Wi-Fi: no answer from {host} ({type(e).__name__})")
        except Exception:                          # never let the connection thread die
            self._log("Unexpected error in the stream:\n" + traceback.format_exc())
        was_connected = self._ever_connected
        self._ever_connected = False
        self.connected = False
        self.receiving = False
        self.link = None
        self.fps_now = 0.0
        if not self._stop.is_set():
            if link in ("wifi", "tether") and not self.wifi_wrong:
                self._set_status("Reconnecting to the phone…")
            elif link == "usb" and self.use_adb:
                self._set_status("Waiting for the PhoneCam app on the phone… (open it if it's closed)")
            elif not self.use_adb:
                self._set_status(f"Waiting for stream on {host}:{PHONE_PORT}…")
            if was_connected or link not in ("wifi", "tether"):
                time.sleep(1)
        return was_connected

    def _watch_for_cable(self, sock, done):
        """While on Wi-Fi: switch to the cable as soon as it works (adb USB, or USB tethering)."""
        n = 0
        while not done.wait(4):
            n += 1
            if self.adb and time.monotonic() > self._usb_bad_until:
                try:
                    devs, _ = self.adb.devices()
                    if any(d[1] == "device" for d in devs):
                        self._log("USB cable detected - switching from Wi-Fi to the cable")
                        hard_close(sock)
                        return
                except Exception:
                    pass
            if n % 2 == 0 and time.monotonic() > self._tether_bad_until:   # every ~8 s: USB tethering came on?
                try:
                    tether = [p for p in discover_phones(timeout=0.8) if p[2] == "tether"]
                except Exception:
                    tether = []
                if tether:
                    self._log(f"USB tethering detected ({tether[0][0]}) - switching from Wi-Fi to the cable")
                    self.wifi_ip, self._wifi_kind, self._wifi_fails = tether[0][0], "tether", 0
                    hard_close(sock)
                    return

    def send(self, cmd: dict):
        s = self._sock
        if not s:
            return
        try:
            with self._send_lock:
                s.sendall(json.dumps(cmd).encode() + b"\n")
        except OSError:
            pass

    def _ack(self):
        s = self._sock
        if s:
            try:
                with self._send_lock:
                    s.sendall(b'{"a":1}\n')
            except OSError:
                pass

    def set(self, **kv):
        self.send({"set": kv})

    def tap(self, x, y):
        """Focus at (x, y) given in 0..1 coordinates of the picture as shown on the PC."""
        u, v = display_to_raw(x, y, self._last_rot, self._last_mirror)
        self.send({"tap": [round(u, 4), round(v, 4)]})

    def _stream(self, host=None, code=None, link="usb"):
        host = host or self.host
        with socket.create_connection((host, PHONE_PORT), timeout=4 if code else 3) as s:
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            try:   # small receive buffer: never a hidden queue of old frames on the PC side
                s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 512 * 1024)
            except OSError:
                pass
            s.settimeout(10)   # the phone sends a heartbeat every second, so 10 s of silence = really gone
            if code:
                s.sendall(json.dumps({"pair": code}).encode() + b"\n")
            f = s.makefile("rb", buffering=1 << 20)
            hdr = f.read(5)
            if len(hdr) < 5 or hdr[:4] != b"PCAM":
                raise ConnectionError("phone app not ready")
            if hdr[4] == 0xEE:
                raise WrongCode()
            if hdr[4] != 2:
                raise ConnectionError("please update the PhoneCam app on the phone")
            self._sock = s
            self.link = link
            self._ever_connected = True
            done = threading.Event()
            if link in ("wifi", "tether"):
                self._wifi_fails = 0
                self.wifi_note = (f"Connected through the USB cable (tethering, {host})" if link == "tether"
                                  else f"Connected over Wi-Fi ({host})")
                self.wifi_ip, self._wifi_kind = host, link
                self._save_wifi()
                if link == "wifi":
                    threading.Thread(target=self._watch_for_cable, args=(s, done), daemon=True).start()
            self.connected = True
            self.receiving = False
            self.phone_status = {}
            self._log(f"Connected to the phone app via {dict(wifi='Wi-Fi ', tether='USB tethering ').get(link, 'USB')}{host if link != 'usb' else ''}")
            self._set_status("Connected - waiting for the camera picture…")
            n, t0 = 0, time.monotonic()
            self._last_frame_t = time.monotonic()
            try:
                while not self._stop.is_set():
                    kind = f.read(1)
                    if not kind:
                        raise ConnectionError("phone disconnected")
                    if kind == b"\x02":
                        (length,) = struct.unpack(">I", read_exact(f, 4))
                        self.phone = json.loads(read_exact(f, length))
                        self.phone_version += 1
                        continue
                    if kind == b"\x03":           # heartbeat / health report from the phone
                        (length,) = struct.unpack(">I", read_exact(f, 4))
                        st = json.loads(read_exact(f, length))
                        if st.get("problem") and st.get("problem") != self.phone_status.get("problem"):
                            self._log(f"Phone reports: {st['problem']} (frames seen {st.get('seen')}, "
                                      f"sent {st.get('encoded')}, errors {st.get('errors')} {st.get('lastError')})")
                        self.phone_status = st
                        if self.receiving and time.monotonic() - self._last_delay_log > 10:
                            self._last_delay_log = time.monotonic()
                            self._log(f"Delay: camera {st.get('camMs')} ms, phone encode {st.get('encMs')} ms, "
                                      f"{st.get('link')}+PC round trip {st.get('ackMs')} ms, PC processing "
                                      f"{self.proc_ms:.0f} ms, {self.fps_now:.0f} fps, quality {st.get('jpeg')}%")
                        if time.monotonic() - self._last_frame_t > 2:
                            self.receiving = False
                            self.fps_now = 0.0
                            self._set_status("Connected - phone: " + st["problem"] if st.get("problem")
                                             else "Connected - waiting for the camera picture…")
                        continue
                    if kind != b"\x01":
                        raise ValueError("bad message")
                    length, rotation, flags = struct.unpack(">IHH", read_exact(f, 8))
                    if length > 64 << 20:
                        raise ValueError("bad frame")
                    jpg = read_exact(f, length)
                    t_start = time.perf_counter()
                    try:
                        self._handle(jpg, rotation, bool(flags & 1))
                    except Exception:
                        self._frame_errors += 1
                        if self._frame_errors in (1, 10, 100) or self._frame_errors % 1000 == 0:
                            self._log(f"Frame error #{self._frame_errors}:\n" + traceback.format_exc())
                    finally:
                        self._ack()   # always: lets the phone send the next frame (max 2 in flight)
                    self.proc_ms = 0.9 * self.proc_ms + 0.1 * (time.perf_counter() - t_start) * 1000
                    self._last_frame_t = time.monotonic()
                    if not self.receiving:
                        self.receiving = True
                        self._got_frames = True
                        self._log("Receiving camera pictures")
                        self._set_status("Live")
                    n += 1
                    now = time.monotonic()
                    if now - t0 >= 1:
                        self.fps_now = n / (now - t0)
                        n, t0 = 0, now
            finally:
                done.set()
                self._sock = None
                self.phone = None
                self.phone_version += 1

    def _handle(self, jpg, rotation, front):
        """Decode, rotate, mirror, fit to the webcam size and publish. ~5-15 ms at 1080p."""
        if self._reopen.is_set():
            self._reopen.clear()
            self.vcam.open()
            self._report_vcam()
        w, h = self.vcam.size
        buf = np.frombuffer(jpg, np.uint8)
        # 4K phone picture into a 1080p webcam: let the JPEG decoder halve it (much faster)
        sw, sh = self._src_wh
        flag = cv2.IMREAD_REDUCED_COLOR_2 if min(sw, sh) >= 2 * min(w, h) else cv2.IMREAD_COLOR
        img = cv2.imdecode(buf, flag)
        if img is None:
            return
        rot = (rotation + self.extra_rotate) % 360
        if rot in ROTATE:
            img = cv2.rotate(img, ROTATE[rot])
        mirror = self.mirror == "on" or (self.mirror == "auto" and front)
        self._last_rot, self._last_mirror = rot, mirror
        if mirror:
            img = cv2.flip(img, 1)
        ih, iw = img.shape[:2]
        scale_back = 2 if flag == cv2.IMREAD_REDUCED_COLOR_2 else 1
        self._src_wh = (iw * scale_back, ih * scale_back) if rot in (0, 180) else (ih * scale_back, iw * scale_back)
        self.src_size = f"{iw * scale_back}x{ih * scale_back}"

        if self.vcam.cam:
            self.vcam.send(fit(img, w, h, self._canvas_for(w, h)))
        if self.feed and self.feed.viewers:
            if rot == 0 and not mirror and scale_back == 1:
                self.feed.publish(jpg)
            else:
                ok, enc = cv2.imencode(".jpg", img, [cv2.IMWRITE_JPEG_QUALITY, 88])
                if ok:
                    self.feed.publish(enc.tobytes())
        now = time.monotonic()
        if now - self._last_preview >= 1 / 30:         # the window never needs more than 30 fps
            self._last_preview = now
            s = min(1.0, 960 / max(iw, ih))
            small = cv2.resize(img, (int(iw * s), int(ih * s)), interpolation=cv2.INTER_AREA) if s < 1 else img
            pv = Image.fromarray(cv2.cvtColor(small, cv2.COLOR_BGR2RGB))
            with self.preview_lock:
                self.preview = pv

    def _canvas_for(self, w, h):
        c = self._canvas
        if c is None or c.shape[:2] != (h, w):
            c = self._canvas = np.zeros((h, w, 3), np.uint8)
        return c


def fit(img, w, h, canvas):
    """Scale img to fit w x h keeping its shape; black bars go in the reusable canvas."""
    ih, iw = img.shape[:2]
    if (iw, ih) == (w, h):
        return img
    s = min(w / iw, h / ih)
    nw, nh = max(1, round(iw * s)), max(1, round(ih * s))
    resized = cv2.resize(img, (nw, nh), interpolation=cv2.INTER_AREA if s < 1 else cv2.INTER_LINEAR)
    if (nw, nh) == (w, h):
        return resized
    canvas[:] = 0
    x, y = (w - nw) // 2, (h - nh) // 2
    canvas[y:y + nh, x:x + nw] = resized
    return canvas


def hard_close(sock):
    """Really end a connection that another thread is reading (plain close() isn't enough with makefile())."""
    try:
        sock.shutdown(socket.SHUT_RDWR)
    except OSError:
        pass
    try:
        sock.close()
    except OSError:
        pass


def read_exact(f, n):
    b = f.read(n)
    if len(b) < n:
        raise ConnectionError("phone disconnected")
    return b


def display_to_raw(x, y, rot, mirror):
    """Map a point on the shown picture back to the phone's raw (unrotated) frame."""
    if mirror:
        x = 1 - x
    if rot == 90:
        return y, 1 - x
    if rot == 180:
        return 1 - x, 1 - y
    if rot == 270:
        return 1 - y, x
    return x, y


def vcam_help():
    sysname = platform.system()
    if sysname == "Windows":
        return ("To get the webcam: install OBS Studio once (it adds the 'OBS Virtual Camera' driver) "
                "and restart PhoneCam. In OBS itself you can also use Media Source -> "
                f"http://127.0.0.1:{FEED_PORT}/video")
    if sysname == "Darwin":
        return ("To get the webcam: install OBS Studio, open it once and click 'Start Virtual Camera' "
                "(approve the system extension), quit OBS, then restart PhoneCam.")
    return ("To get the webcam run once: sudo apt install v4l2loopback-dkms && "
            "sudo modprobe v4l2loopback devices=1 exclusive_caps=1 card_label=PhoneCam")


def main():
    ap = argparse.ArgumentParser(description="Use your Android phone as a USB webcam")
    ap.add_argument("--size", choices=list(SIZES), default="1080p", help="virtual webcam size")
    ap.add_argument("--fps", type=int, default=30)
    ap.add_argument("--mirror", choices=["auto", "on", "off"], default="auto")
    ap.add_argument("--rotate", type=int, choices=[0, 90, 180, 270], default=0)
    ap.add_argument("--device", help="virtual camera device (Linux: /dev/videoN)")
    ap.add_argument("--feed-port", type=int, default=FEED_PORT)
    ap.add_argument("--nogui", action="store_true", help="run in the terminal only")
    ap.add_argument("--no-adb", action="store_true", help="don't use adb (connect to --host directly)")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--version", action="version", version=f"PhoneCam {APP_VERSION}")
    args = ap.parse_args()

    engine = Engine(args.size, args.fps, args.mirror, args.rotate, args.device,
                    use_adb=not args.no_adb, host=args.host, feed_port=args.feed_port)
    engine.start()
    if args.nogui:
        try:
            while True:
                time.sleep(1)
        except KeyboardInterrupt:
            engine.stop()
    else:
        from gui import run_gui
        run_gui(engine)


if __name__ == "__main__":
    main()
