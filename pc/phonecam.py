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
import os
import platform
import queue
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import numpy as np
from PIL import Image, ImageOps

APP_NAME = "PhoneCam"
PHONE_PORT = 4747
FEED_PORT = 8090
PACKAGE = "com.phonecam.app"
SIZES = {"720p": (1280, 720), "1080p": (1920, 1080), "1440p": (2560, 1440), "4K": (3840, 2160)}
IS_WIN = platform.system() == "Windows"
NO_WINDOW = 0x08000000 if IS_WIN else 0  # don't flash console windows for adb on Windows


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


class Adb:
    def __init__(self, path):
        self.path = path

    def run(self, *args, timeout=10):
        r = subprocess.run([self.path, *args], capture_output=True, text=True,
                           timeout=timeout, creationflags=NO_WINDOW)
        return r.returncode, (r.stdout + r.stderr).strip()

    def devices(self):
        """-> list of (serial, state) e.g. ('R58M...', 'device'|'unauthorized')"""
        _, out = self.run("devices")
        devs = []
        for line in out.splitlines()[1:]:
            parts = line.split()
            if len(parts) >= 2:
                devs.append((parts[0], parts[1]))
        return devs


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
                self.cam = pyvirtualcam.Camera(w, h, self.fps, fmt=pyvirtualcam.PixelFormat.RGB, **a)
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
ROTATE = {90: Image.Transpose.ROTATE_270, 180: Image.Transpose.ROTATE_180, 270: Image.Transpose.ROTATE_90}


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

    # ---- control
    def start(self):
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
                self._set_status("adb not found - reinstall PhoneCam or install Android platform-tools")
                return False
        try:
            devs = self.adb.devices()
        except Exception as e:
            self._set_status(f"adb error: {e}")
            return False
        ready = [s for s, st in devs if st == "device"]
        if not ready:
            if any(st == "unauthorized" for _, st in devs):
                self._set_status("Phone found: tap 'Allow' on the USB debugging prompt on the phone")
            else:
                self._set_status("Plug in your phone with the USB cable (USB debugging on)")
                self._launched_for.clear()
            return False
        serial = ready[0]
        code, out = self.adb.run("-s", serial, "forward", f"tcp:{PHONE_PORT}", f"tcp:{PHONE_PORT}")
        if code != 0:
            self._set_status(f"adb forward failed: {out}")
            return False
        if serial not in self._launched_for:
            self._launched_for.add(serial)
            self._set_status("Phone connected - opening PhoneCam on the phone…")
            self.adb.run("-s", serial, "shell", "am", "start", "-n", f"{PACKAGE}/.MainActivity")
            time.sleep(1.5)
        return True

    def _loop(self):
        while not self._stop.is_set():
            if not self._prepare_usb():
                time.sleep(1.5)
                continue
            try:
                self._stream()
            except (OSError, ConnectionError, struct.error, ValueError) as e:
                if self.connected:
                    self._log(f"Stream ended: {e}")
            self.connected = False
            if not self._stop.is_set():
                if self.use_adb:
                    self._set_status("Waiting for the PhoneCam app on the phone… (open it if it's closed)")
                else:
                    self._set_status(f"Waiting for stream on {self.host}:{PHONE_PORT}…")
                time.sleep(1)

    def _stream(self):
        with socket.create_connection((self.host, PHONE_PORT), timeout=3) as s:
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            s.settimeout(5)
            f = s.makefile("rb", buffering=1 << 20)
            hdr = f.read(5)
            if len(hdr) < 5 or hdr[:4] != b"PCAM":
                raise ConnectionError("phone app not ready")
            self.connected = True
            self._set_status("● Live - phone camera is streaming")
            n, t0 = 0, time.monotonic()
            while not self._stop.is_set():
                head = f.read(8)
                if len(head) < 8:
                    raise ConnectionError("phone disconnected")
                length, rotation, flags = struct.unpack(">IHH", head)
                if length > 64 << 20:
                    raise ValueError("bad frame")
                jpg = f.read(length)
                if len(jpg) < length:
                    raise ConnectionError("phone disconnected")
                self._handle(jpg, rotation, bool(flags & 1))
                n += 1
                now = time.monotonic()
                if now - t0 >= 1:
                    self.fps_now = n / (now - t0)
                    n, t0 = 0, now

    def _handle(self, jpg, rotation, front):
        if self._reopen.is_set():
            self._reopen.clear()
            self.vcam.open()
            self._report_vcam()
        img = Image.open(io.BytesIO(jpg))
        w, h = self.vcam.size
        img.draft("RGB", (w, h))      # fast JPEG downscale while decoding (4K -> 1080p)
        img = img.convert("RGB")
        rot = (rotation + self.extra_rotate) % 360
        if rot in ROTATE:
            img = img.transpose(ROTATE[rot])
        mirror = self.mirror == "on" or (self.mirror == "auto" and front)
        if mirror:
            img = img.transpose(Image.Transpose.FLIP_LEFT_RIGHT)
        self.src_size = f"{img.width}x{img.height}"
        out = img if img.size == (w, h) else ImageOps.pad(img, (w, h), Image.Resampling.BILINEAR, color=(0, 0, 0))
        self.vcam.send(np.asarray(out))
        if self.feed:
            if rot == 0 and not mirror:
                self.feed.publish(jpg)
            else:
                b = io.BytesIO()
                img.save(b, "JPEG", quality=90)
                self.feed.publish(b.getvalue())
        small = img.copy()
        small.thumbnail((640, 360))
        with self.preview_lock:
            self.preview = small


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


# ===================================================================== GUI
def run_gui(engine: Engine):
    import tkinter as tk
    from tkinter import ttk
    from PIL import ImageTk

    root = tk.Tk()
    root.title(APP_NAME)
    root.geometry("700x620")
    root.minsize(520, 480)

    status = tk.StringVar(value=engine.status)
    info = tk.StringVar()
    ttk.Label(root, textvariable=status, font=("", 12, "bold")).pack(pady=(10, 2))
    ttk.Label(root, textvariable=info).pack()

    canvas = tk.Label(root, bg="#111", width=640, height=360)
    canvas.pack(padx=10, pady=8, fill="both", expand=True)

    opts = ttk.Frame(root)
    opts.pack(fill="x", padx=10)
    ttk.Label(opts, text="Webcam size").grid(row=0, column=0, sticky="w")
    size_var = tk.StringVar(value=engine.size_name)
    size_box = ttk.Combobox(opts, textvariable=size_var, values=list(SIZES), state="readonly", width=8)
    size_box.grid(row=0, column=1, padx=6)
    size_box.bind("<<ComboboxSelected>>", lambda e: engine.set_size(size_var.get()))

    ttk.Label(opts, text="Mirror").grid(row=0, column=2, sticky="w", padx=(16, 0))
    mirror_var = tk.StringVar(value=engine.mirror)
    mb = ttk.Combobox(opts, textvariable=mirror_var, values=["auto", "on", "off"], state="readonly", width=5)
    mb.grid(row=0, column=3, padx=6)
    mb.bind("<<ComboboxSelected>>", lambda e: setattr(engine, "mirror", mirror_var.get()))

    ttk.Label(opts, text="Rotate").grid(row=0, column=4, sticky="w", padx=(16, 0))
    rot_var = tk.StringVar(value=str(engine.extra_rotate))
    rb = ttk.Combobox(opts, textvariable=rot_var, values=["0", "90", "180", "270"], state="readonly", width=4)
    rb.grid(row=0, column=5, padx=6)
    rb.bind("<<ComboboxSelected>>", lambda e: setattr(engine, "extra_rotate", int(rot_var.get())))

    obs_url = f"http://127.0.0.1:{engine.feed_port}/video"

    def copy_url():
        root.clipboard_clear()
        root.clipboard_append(obs_url)
        status.set("OBS URL copied")

    row2 = ttk.Frame(root)
    row2.pack(fill="x", padx=10, pady=6)
    ttk.Label(row2, text=f"OBS Media Source URL: {obs_url}").pack(side="left")
    ttk.Button(row2, text="Copy", command=copy_url).pack(side="left", padx=6)

    logbox = tk.Text(root, height=6, state="disabled", wrap="word")
    logbox.pack(fill="x", padx=10, pady=(0, 10))

    photo = {"img": None}

    def tick():
        status.set(engine.status)
        cam = engine.vcam.name if engine.vcam.cam else "not available (see log)"
        live = f"   {engine.src_size} @ {engine.fps_now:.0f} fps" if engine.connected else ""
        info.set(f"Webcam: {cam}{live}")
        while not engine.log.empty():
            logbox.configure(state="normal")
            logbox.insert("end", engine.log.get() + "\n")
            logbox.see("end")
            logbox.configure(state="disabled")
        with engine.preview_lock:
            pv = engine.preview
            engine.preview = None
        if pv is not None:
            photo["img"] = ImageTk.PhotoImage(pv)
            canvas.configure(image=photo["img"])
        root.after(40, tick)

    def on_close():
        engine.stop()
        root.destroy()

    root.protocol("WM_DELETE_WINDOW", on_close)
    tick()
    root.mainloop()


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
        run_gui(engine)


if __name__ == "__main__":
    main()
