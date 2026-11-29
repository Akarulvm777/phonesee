#!/usr/bin/env python3
"""Simulates the PhoneCam Android app (same wire protocol, v2) for testing the PC app.

    python tools/fake_phone.py &           # pretend phone on 127.0.0.1:4747
    python pc/phonecam.py --no-adb         # PC app connects to it

Test modes:  --stall    connect but never send camera frames (like a stuck camera)
             --corrupt  send a broken frame every 10th frame
             --usb-broken    with --code: drop "USB" (no-code) connections at once, like a half-working adb link
             --kind-file F   with --code: report the address kind written in file F ("wifi" or "tether")
             --code 123456   Wi-Fi mode: answer discovery on UDP 4748 and require this code
                             (a PC that sends nothing within 0.5 s is treated as USB)

Commands from the PC are printed and applied to the fake settings, so the
PC's camera controls can be tested end to end.
"""
import io
import json
import socket
import struct
import sys
import threading
import time

from PIL import Image, ImageDraw

PORT = 4747
MAX_IN_FLIGHT = 2          # same flow control as the real app
rotation = int(sys.argv[1]) if len(sys.argv) > 1 else 90   # phone held upright -> 90

CAPS = {"evSupported": True, "evMin": -12, "evMax": 12, "evStep": 1 / 6, "manualSensor": True,
        "isoMin": 50, "isoMax": 3200, "expMinNs": 100000, "expMaxNs": 250000000, "aeLock": True,
        "antibanding": ["auto", "50hz", "60hz", "off"], "manualFocus": True, "minFocusDist": 10.0,
        "awb": ["auto", "daylight", "cloudy", "shade", "incandescent", "fluorescent"], "awbLock": True,
        "fps": [15, 24, 30, 60], "stabilization": True, "noise": ["off", "fast", "hq"],
        "edge": ["off", "fast", "hq"], "zoomMin": 1.0, "zoomMax": 10.0, "hasFlash": True}
settings = {"ev": 0, "manualExposure": False, "iso": 200, "exposureNs": 16666666, "aeLock": False,
            "antibanding": "auto", "torch": False, "manualFocus": False, "focus": 0.0, "awb": "auto",
            "awbLock": False, "fps": 30, "stabilization": False, "jpeg": 88, "noise": "fast",
            "edge": "fast", "zoom": 1.0}
state = {"lens": 1, "resolution": 1}
LENSES = ["Ultra-wide · 13mm · 12 MP", "Main · 24mm · 50 MP", "Telephoto · 70mm · 10 MP", "Front · 25mm · 12 MP"]
dirty = threading.Event()
dirty.set()
permits = threading.Semaphore(MAX_IN_FLIGHT)
inflight = []              # capture times of frames sent but not yet acknowledged
lat = []                   # capture -> PC done, in ms


def state_msg():
    st = {"caps": CAPS, "settings": settings, "lenses": LENSES, "lens": state["lens"],
          "resolutions": ["720p", "1080p", "1440p", "4K"], "resolution": state["resolution"],
          "device": "Fake Phone (simulator)"}
    b = json.dumps(st).encode()
    return b"\x02" + struct.pack(">I", len(b)) + b


def frame(i):
    level = int(max(0, min(255, 90 + settings["ev"] * 10)))
    img = Image.new("RGB", (1920, 1080), (level // 4, level // 2, level))
    d = ImageDraw.Draw(img)
    x = (i * 20) % 1920
    d.rectangle([x, 400, x + 200, 680], fill=(255, 200, 0))
    d.text((40, 40), f"FAKE PHONE frame {i}  lens={LENSES[state['lens']]}  ev={settings['ev']}", fill=(255, 255, 255))
    d.rectangle([0, 0, 60, 60], fill=(255, 0, 0))  # red marker = sensor top-left
    b = io.BytesIO()
    img.save(b, "JPEG", quality=85)
    return b.getvalue()


def reader(c):
    try:
        handle_commands(c)
    except OSError:
        pass


def handle_commands(c):
    for line in c.makefile("r"):
        cmd = json.loads(line)
        if cmd == {"a": 1}:
            if inflight:
                lat.append((time.monotonic() - inflight.pop(0)) * 1000)
                if len(lat) == 60:
                    lat.sort()
                    print(f"latency capture->PC webcam: median {lat[30]:.0f} ms, worst {lat[-1]:.0f} ms", flush=True)
                    lat.clear()
            permits.release()
            continue
        print("PC command:", cmd, flush=True)
        if "set" in cmd:
            settings.update(cmd["set"])
        for k in ("lens", "resolution"):
            if k in cmd:
                state[k] = cmd[k]
        dirty.set()


CODE = sys.argv[sys.argv.index("--code") + 1] if "--code" in sys.argv else None


def discovery():
    u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    u.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    u.bind(("0.0.0.0", 4748))
    while True:
        data, addr = u.recvfrom(256)
        if data.startswith(b"PHONECAM?"):
            kind = "wifi"
            if "--kind-file" in sys.argv:
                try:
                    kind = open(sys.argv[sys.argv.index("--kind-file") + 1]).read().strip() or "wifi"
                except OSError:
                    pass
            u.sendto(json.dumps({"phonecam": 1, "name": "Fake Phone", "port": PORT,
                                 "addrs": [{"ip": "127.0.0.1", "kind": kind}]}).encode(), addr)


if CODE:
    threading.Thread(target=discovery, daemon=True).start()

srv = socket.socket()
srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(("127.0.0.1", PORT))
srv.listen(1)
print("fake phone listening", flush=True)
while True:
    c, _ = srv.accept()
    if CODE:
        c.settimeout(0.5)
        try:
            first = c.recv(256)
        except socket.timeout:
            first = b""
        c.settimeout(None)
        if first:
            try:
                ok = json.loads(first.split(b"\n")[0]).get("pair") == CODE
            except ValueError:
                ok = False
            if not ok:
                print("PC sent a WRONG code", flush=True)
                c.sendall(b"PCAM\xee")
                c.close()
                continue
            print("PC paired over Wi-Fi", flush=True)
        else:
            print("PC connected without code (USB)", flush=True)
            if "--usb-broken" in sys.argv:
                c.close()
                continue
    print("PC connected", flush=True)
    threading.Thread(target=reader, args=(c,), daemon=True).start()
    try:
        c.sendall(b"PCAM\x02")
        dirty.set()
        permits = threading.Semaphore(MAX_IN_FLIGHT)
        inflight.clear()
        i = 0
        frames = [frame(k) for k in range(30)] if "--fast" in sys.argv else None
        next_t = time.monotonic()
        last_status = 0.0
        while True:
            if time.monotonic() - last_status >= 1:          # heartbeat, like the real app
                last_status = time.monotonic()
                st = {"seen": 0 if "--stall" in sys.argv else i, "encoded": i, "errors": 0, "lastError": "",
                      "camMs": 35, "encMs": 12, "ackMs": int(sorted(lat)[len(lat) // 2]) if lat else 0, "jpeg": 88,
                      "link": "tether",
                      "problem": "Camera isn't sending frames" if "--stall" in sys.argv else ""}
                b = json.dumps(st).encode()
                c.sendall(b"\x03" + struct.pack(">I", len(b)) + b)
            if dirty.is_set():
                dirty.clear()
                c.sendall(state_msg())
            # camera runs at 30 fps; a frame is only sent when the PC has room for it
            next_t += 1 / 30
            time.sleep(max(0, next_t - time.monotonic()))
            if "--stall" in sys.argv:
                continue
            if not permits.acquire(blocking=False):
                continue                     # PC busy: drop this frame (like the real app)
            captured = time.monotonic()
            j = frames[i % 30] if frames else frame(i)
            if "--corrupt" in sys.argv and i % 10 == 5:
                j = b"\xff\xd8 this is not a real jpeg"
            inflight.append(captured)
            c.sendall(b"\x01" + struct.pack(">IHH", len(j), rotation, 0) + j)
            i += 1
    except OSError:
        print("PC disconnected", flush=True)
        c.close()
