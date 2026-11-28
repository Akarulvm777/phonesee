#!/usr/bin/env python3
"""Simulates the PhoneCam Android app (same wire protocol) for testing the PC app.

    python tools/fake_phone.py &           # pretend phone on 127.0.0.1:4747
    python pc/phonecam.py --no-adb         # PC app connects to it
"""
import io, socket, struct, sys, time
from PIL import Image, ImageDraw

PORT = 4747
rotation = int(sys.argv[1]) if len(sys.argv) > 1 else 90   # phone held upright -> 90

def frame(i):
    img = Image.new("RGB", (1920, 1080), (20, 40, 80))
    d = ImageDraw.Draw(img)
    x = (i * 20) % 1920
    d.rectangle([x, 400, x + 200, 680], fill=(255, 200, 0))
    d.text((40, 40), f"FAKE PHONE frame {i}", fill=(255, 255, 255))
    d.rectangle([0, 0, 60, 60], fill=(255, 0, 0))  # red marker = sensor top-left
    b = io.BytesIO(); img.save(b, "JPEG", quality=85); return b.getvalue()

srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(("127.0.0.1", PORT)); srv.listen(1)
print("fake phone listening", flush=True)
while True:
    c, _ = srv.accept(); print("PC connected", flush=True)
    try:
        c.sendall(b"PCAM\x01"); i = 0
        while True:
            j = frame(i); c.sendall(struct.pack(">IHH", len(j), rotation, 0) + j)
            i += 1; time.sleep(1 / 30)
    except OSError:
        print("PC disconnected", flush=True); c.close()
