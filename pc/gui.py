"""Modern PC window for PhoneCam (CustomTkinter)."""
import math
import os
import platform
import subprocess
import time
import traceback

import customtkinter as ctk
from PIL import Image

from phonecam import APP_VERSION, FILE_LOG, SIZES, vcam_help

BG = "#0d0e12"
CARD = "#16171d"
CARD2 = "#1e2028"
ACCENT = "#7c9cff"
ACCENT_HOVER = "#93adff"
TEXT = "#e8eaf2"
MUTED = "#8a90a6"
LIVE = "#34d399"
WAIT = "#fbbf24"

AWB_LABELS = {"auto": "Auto", "daylight": "Daylight", "cloudy": "Cloudy", "shade": "Shade",
              "incandescent": "Warm bulb", "fluorescent": "Fluorescent",
              "warm-fluorescent": "Warm fluorescent", "twilight": "Twilight"}
AB_LABELS = {"auto": "Auto", "50hz": "50 Hz", "60hz": "60 Hz", "off": "Off"}
MODE_LABELS = {"off": "Off", "fast": "Normal", "hq": "High"}


def inv(d, label):
    return next((k for k, v in d.items() if v == label), label)


def log_pos(v, lo, hi):
    return 0.0 if hi <= lo else max(0.0, min(1.0, math.log(v / lo) / math.log(hi / lo)))


def log_val(t, lo, hi):
    return lo * (hi / lo) ** t


def shutter_text(ns):
    s = ns / 1e9
    return f"{s:.1f}s" if s >= 0.3 else f"1/{round(1 / s)}"


def focus_text(f, min_focus):
    d = f * min_focus
    if d <= 0.01:
        return "∞"
    return f"{1 / d:.1f} m" if 1 / d >= 1 else f"{round(100 / d)} cm"


class Section(ctk.CTkFrame):
    """A rounded card with a title and grid rows that can be shown/hidden."""

    def __init__(self, master, title, icon=""):
        super().__init__(master, fg_color=CARD, corner_radius=16)
        self.columnconfigure(0, weight=1)
        ctk.CTkLabel(self, text=f"{icon}  {title}" if icon else title, text_color=TEXT,
                     font=ctk.CTkFont(size=15, weight="bold"), anchor="w").grid(
            row=0, column=0, sticky="ew", padx=16, pady=(14, 6))
        self._row = 1

    def add(self, widget, pady=(4, 4)):
        widget.grid(row=self._row, column=0, sticky="ew", padx=16, pady=pady)
        widget._grid_args = dict(row=self._row, column=0, sticky="ew", padx=16, pady=pady)
        self._row += 1
        return widget

    def finish(self):
        ctk.CTkFrame(self, height=8, fg_color="transparent").grid(row=self._row, column=0)


def show(widget, visible):
    if visible:
        widget.grid(**widget._grid_args)
    else:
        widget.grid_remove()


class SliderRow(ctk.CTkFrame):
    def __init__(self, master, title, command, from_=0, to=1, steps=None):
        super().__init__(master, fg_color="transparent")
        self.columnconfigure(0, weight=1)
        self.title = ctk.CTkLabel(self, text=title, text_color=TEXT, anchor="w")
        self.title.grid(row=0, column=0, sticky="w")
        self.value = ctk.CTkLabel(self, text="", text_color=ACCENT, font=ctk.CTkFont(weight="bold"))
        self.value.grid(row=0, column=1, sticky="e")
        self.slider = ctk.CTkSlider(self, from_=from_, to=to, number_of_steps=steps, command=command,
                                    button_color=ACCENT, button_hover_color=ACCENT_HOVER,
                                    progress_color=ACCENT, fg_color=CARD2, height=18)
        self.slider.grid(row=1, column=0, columnspan=2, sticky="ew", pady=(2, 0))

    def set(self, v, text):
        self.slider.set(v)
        self.value.configure(text=text)


class SwitchRow(ctk.CTkFrame):
    def __init__(self, master, title, subtitle, command):
        super().__init__(master, fg_color="transparent")
        self.columnconfigure(0, weight=1)
        ctk.CTkLabel(self, text=title, text_color=TEXT, anchor="w").grid(row=0, column=0, sticky="w")
        if subtitle:
            ctk.CTkLabel(self, text=subtitle, text_color=MUTED, anchor="w",
                         font=ctk.CTkFont(size=11)).grid(row=1, column=0, sticky="w")
        self.switch = ctk.CTkSwitch(self, text="", command=command, width=46,
                                    progress_color=ACCENT, button_hover_color=ACCENT_HOVER)
        self.switch.grid(row=0, column=1, rowspan=2, sticky="e")

    def set(self, on):
        self.switch.select() if on else self.switch.deselect()

    def get(self):
        return bool(self.switch.get())


class ChoiceRow(ctk.CTkFrame):
    def __init__(self, master, title, values, command):
        super().__init__(master, fg_color="transparent")
        self.columnconfigure(0, weight=1)
        ctk.CTkLabel(self, text=title, text_color=TEXT, anchor="w").grid(row=0, column=0, sticky="w")
        self.seg = ctk.CTkSegmentedButton(self, values=values, command=command,
                                          selected_color=ACCENT, selected_hover_color=ACCENT_HOVER,
                                          unselected_color=CARD2, fg_color=CARD2,
                                          text_color=TEXT, dynamic_resizing=False)
        self.seg.grid(row=1, column=0, sticky="ew", pady=(4, 0))
        self._values = list(values)

    def set(self, value, values=None):
        if values is not None and list(values) != self._values:
            self._values = list(values)
            self.seg.configure(values=self._values)
        self.seg.set(value)


class MenuRow(ctk.CTkFrame):
    def __init__(self, master, title, command):
        super().__init__(master, fg_color="transparent")
        self.columnconfigure(1, weight=1)
        ctk.CTkLabel(self, text=title, text_color=TEXT, anchor="w", width=90).grid(row=0, column=0, sticky="w")
        self.menu = ctk.CTkOptionMenu(self, values=["—"], command=command, fg_color=CARD2,
                                      button_color=CARD2, button_hover_color="#2a2d38",
                                      dropdown_fg_color=CARD2, text_color=TEXT, dynamic_resizing=False)
        self.menu.grid(row=0, column=1, sticky="ew")
        self._values = []

    def set(self, value, values):
        if list(values) != self._values:
            self._values = list(values)
            self.menu.configure(values=self._values or ["—"])
        self.menu.set(value)


class App(ctk.CTk):
    def __init__(self, engine, updater=None):
        super().__init__(fg_color=BG)
        self.e = engine
        self.up = updater
        self.title(f"PhoneCam {APP_VERSION}")
        self.geometry("1280x800")
        self.minsize(980, 640)
        self.columnconfigure(0, weight=1)
        self.rowconfigure(1, weight=1)
        self._seen_version = -1
        self._local_edit = 0.0
        self._pending = {}
        self._flush_job = None
        self._img_box = (0, 0, 1, 1)
        self._photo = None
        self._blank = Image.new("RGB", (2, 2), (0, 0, 0))

        self._build_header()
        self._build_preview()
        self._build_sidebar()
        self.protocol("WM_DELETE_WINDOW", self._close)
        self.after(50, self._tick)

    # ------------------------------------------------------------------ layout
    def _build_header(self):
        bar = ctk.CTkFrame(self, fg_color="transparent")
        bar.grid(row=0, column=0, columnspan=2, sticky="ew", padx=20, pady=(16, 8))
        bar.columnconfigure(1, weight=1)
        logo = ctk.CTkFrame(bar, fg_color=ACCENT, corner_radius=10, width=36, height=36)
        logo.grid(row=0, column=0, rowspan=2)
        logo.grid_propagate(False)
        ctk.CTkLabel(logo, text="●", text_color=BG, font=ctk.CTkFont(size=18)).place(relx=.5, rely=.5, anchor="center")
        title = ctk.CTkFrame(bar, fg_color="transparent")
        title.grid(row=0, column=1, sticky="w", padx=12)
        ctk.CTkLabel(title, text="PhoneCam", text_color=TEXT, font=ctk.CTkFont(size=20, weight="bold")).pack(side="left")
        ctk.CTkLabel(title, text=f"  v{APP_VERSION}", text_color=MUTED, font=ctk.CTkFont(size=12)).pack(side="left", pady=(6, 0))
        self.device_lbl = ctk.CTkLabel(bar, text="No phone", text_color=MUTED, font=ctk.CTkFont(size=12))
        self.device_lbl.grid(row=1, column=1, sticky="w", padx=12)

        self.update_box = ctk.CTkFrame(bar, fg_color=CARD2, corner_radius=999)
        self.update_lbl = ctk.CTkLabel(self.update_box, text="", text_color=TEXT, font=ctk.CTkFont(size=12))
        self.update_lbl.pack(side="left", padx=(14, 8), pady=6)
        self.update_btn = ctk.CTkButton(self.update_box, text="", width=90, height=26, corner_radius=999,
                                        fg_color=ACCENT, hover_color=ACCENT_HOVER, text_color=BG,
                                        command=self._update_clicked)
        self.update_btn.pack(side="left", padx=(0, 6), pady=4)
        self._update_shown = False

        self.pill = ctk.CTkFrame(bar, fg_color=CARD, corner_radius=999)
        self.pill.grid(row=0, column=3, rowspan=2, sticky="e")
        self.dot = ctk.CTkLabel(self.pill, text="●", text_color=WAIT, font=ctk.CTkFont(size=14))
        self.dot.pack(side="left", padx=(14, 4), pady=6)
        self.status_lbl = ctk.CTkLabel(self.pill, text="Starting…", text_color=TEXT,
                                       font=ctk.CTkFont(size=13, weight="bold"))
        self.status_lbl.pack(side="left", padx=(0, 16), pady=6)

    def _build_preview(self):
        wrap = ctk.CTkFrame(self, fg_color=CARD, corner_radius=20)
        wrap.grid(row=1, column=0, sticky="nsew", padx=(20, 10), pady=(0, 20))
        wrap.rowconfigure(0, weight=1)
        wrap.columnconfigure(0, weight=1)
        self.preview = ctk.CTkLabel(wrap, text="", fg_color="#000000", corner_radius=14)
        self.preview.grid(row=0, column=0, sticky="nsew", padx=10, pady=(10, 6))
        self.preview.bind("<Button-1>", self._on_preview_click)
        self.preview.bind("<Configure>", lambda e: None)

        self.placeholder = ctk.CTkLabel(
            wrap, fg_color="#000000", text_color=MUTED, justify="center", font=ctk.CTkFont(size=15), wraplength=620,
            text="📱  Plug your phone into this PC with the USB cable\n\n"
                 "1.  Turn on USB debugging on the phone (one time)\n"
                 "2.  Tap “Allow” on the phone when asked\n"
                 "3.  PhoneCam opens on the phone and the picture appears here")
        self.placeholder.place(relx=.5, rely=.45, anchor="center")

        info = ctk.CTkFrame(wrap, fg_color="transparent")
        info.grid(row=1, column=0, sticky="ew", padx=16, pady=(0, 10))
        self.info_lbl = ctk.CTkLabel(info, text="", text_color=MUTED, font=ctk.CTkFont(size=12), anchor="w")
        self.info_lbl.pack(side="left")
        ctk.CTkLabel(info, text="Click the picture to focus there", text_color=MUTED,
                     font=ctk.CTkFont(size=12)).pack(side="right")

    def _build_sidebar(self):
        side = ctk.CTkScrollableFrame(self, fg_color="transparent", width=360,
                                      scrollbar_button_color=CARD2)
        side.grid(row=1, column=1, sticky="nsew", padx=(10, 12), pady=(0, 20))
        side.columnconfigure(0, weight=1)
        self.phone_widgets = []

        def section(title, icon):
            s = Section(side, title, icon)
            s.pack(fill="x", pady=(0, 12))
            return s

        # Connection: cable (automatic) or Wi-Fi with the phone's code
        conn = section("Connection", "🔌")
        self.link_lbl = conn.add(ctk.CTkLabel(conn, text="", text_color=TEXT, anchor="w",
                                              font=ctk.CTkFont(weight="bold")))
        conn.add(ctk.CTkLabel(conn, text="USB cable is used automatically (best picture, least delay). "
                                         "No USB debugging? Turn on USB tethering on the phone, or use Wi-Fi: "
                                         "tap the Wi-Fi button on the phone and type its code here:",
                              text_color=MUTED, font=ctk.CTkFont(size=11), anchor="w", justify="left",
                              wraplength=310))
        row = ctk.CTkFrame(conn, fg_color="transparent")
        row.columnconfigure(0, weight=1)
        self.code_entry = ctk.CTkEntry(row, placeholder_text="Wi-Fi code (6 digits)", fg_color=CARD2, border_width=0,
                                       text_color=TEXT, font=ctk.CTkFont(size=16, weight="bold"), height=38)
        self.code_entry.grid(row=0, column=0, sticky="ew")
        self.code_entry.bind("<Return>", lambda e: self._connect_wifi())
        ctk.CTkButton(row, text="Connect", width=90, height=38, fg_color=ACCENT, hover_color=ACCENT_HOVER,
                      text_color=BG, command=self._connect_wifi).grid(row=0, column=1, padx=(8, 0))
        conn.add(row)
        self.ip_entry = conn.add(ctk.CTkEntry(conn, placeholder_text="Phone address (optional, e.g. 192.168.1.42)",
                                              fg_color=CARD2, border_width=0, text_color=TEXT, height=30))
        self.wifi_lbl = conn.add(ctk.CTkLabel(conn, text="", text_color=MUTED, font=ctk.CTkFont(size=11),
                                              anchor="w", justify="left", wraplength=310))
        self.forget_btn = conn.add(ctk.CTkButton(conn, text="Forget Wi-Fi phone", fg_color=CARD2, hover_color="#2a2d38",
                                                 text_color=TEXT, height=28, command=self.e.forget_wifi))
        conn.finish()

        # Camera
        cam = section("Camera", "📷")
        self.lens = cam.add(MenuRow(cam, "Lens", lambda v: self._send_now(
            {"lens": self.lens._values.index(v)})))
        self.res = cam.add(ChoiceRow(cam, "Quality", ["720p", "1080p", "1440p", "4K"],
                                     lambda v: self._send_now({"resolution": self.res._values.index(v)})))
        self.fps = cam.add(ChoiceRow(cam, "Frame rate", ["30"], lambda v: self._set(fps=int(v))))
        self.zoom = cam.add(SliderRow(cam, "Zoom", lambda v: self._set(zoom=round(v, 2)), 1, 2))
        cam.finish()

        # Light
        light = section("Light", "☀")
        self.exp_mode = light.add(ChoiceRow(light, "Exposure", ["Auto", "Manual"],
                                            lambda v: self._set(manualExposure=v == "Manual")))
        self.ev = light.add(SliderRow(light, "Brightness", lambda v: self._set(ev=round(v)), -2, 2, 4))
        self.iso = light.add(SliderRow(light, "ISO", self._on_iso))
        self.shutter = light.add(SliderRow(light, "Shutter speed", self._on_shutter))
        self.ae_lock = light.add(SwitchRow(light, "Lock exposure", "Keep brightness fixed",
                                           lambda: self._set(aeLock=self.ae_lock.get())))
        self.antiband = light.add(ChoiceRow(light, "Anti-flicker", ["Auto"],
                                            lambda v: self._set(antibanding=inv(AB_LABELS, v))))
        self.torch = light.add(SwitchRow(light, "Flashlight", "Phone LED on",
                                         lambda: self._set(torch=self.torch.get())))
        light.finish()

        # Focus
        focus = section("Focus", "◎")
        self.focus_mode = focus.add(ChoiceRow(focus, "Mode", ["Auto", "Manual"],
                                              lambda v: self._set(manualFocus=v == "Manual")))
        self.focus = focus.add(SliderRow(focus, "Distance  (far → near)", lambda v: self._set(focus=round(v, 3))))
        self.focus_hint = focus.add(ctk.CTkLabel(focus, text="Tip: click the picture to focus on that spot",
                                                 text_color=MUTED, font=ctk.CTkFont(size=11), anchor="w"))
        focus.finish()

        # Color
        color = section("Color", "🎨")
        self.awb = color.add(MenuRow(color, "White bal.", lambda v: self._set(awb=inv(AWB_LABELS, v))))
        self.awb_lock = color.add(SwitchRow(color, "Lock white balance", "Stop colors shifting",
                                            lambda: self._set(awbLock=self.awb_lock.get())))
        color.finish()

        # Image
        img = section("Image", "✦")
        self.jpeg = img.add(SliderRow(img, "Image quality", lambda v: self._set(jpeg=round(v)), 50, 98, 48))
        self.stab = img.add(SwitchRow(img, "Stabilization", "Reduce shake",
                                      lambda: self._set(stabilization=self.stab.get())))
        self.noise = img.add(ChoiceRow(img, "Noise reduction", ["Off", "Normal", "High"],
                                       lambda v: self._set(noise=inv(MODE_LABELS, v))))
        self.edge = img.add(ChoiceRow(img, "Detail enhancement", ["Off", "Normal", "High"],
                                      lambda v: self._set(edge=inv(MODE_LABELS, v))))
        img.add(ctk.CTkButton(img, text="Reset camera settings", fg_color=CARD2, hover_color="#2a2d38",
                              text_color=TEXT, command=lambda: self._send_now({"reset": True})), pady=(10, 4))
        img.finish()

        self.phone_sections = [cam, light, focus, color, img]

        # PC output (always available)
        out = section("PC webcam output", "🖥")
        self.size = out.add(ChoiceRow(out, "Webcam size", list(SIZES), lambda v: self.e.set_size(v)))
        self.size.set(self.e.size_name)
        self.mirror = out.add(ChoiceRow(out, "Mirror", ["Auto", "On", "Off"],
                                        lambda v: setattr(self.e, "mirror", v.lower())))
        self.mirror.set(self.e.mirror.capitalize())
        self.rotate = out.add(ChoiceRow(out, "Extra rotation", ["0°", "90°", "180°", "270°"],
                                        lambda v: setattr(self.e, "extra_rotate", int(v[:-1]))))
        self.rotate.set(f"{self.e.extra_rotate}°")
        self.vcam_lbl = out.add(ctk.CTkLabel(out, text="", text_color=MUTED, font=ctk.CTkFont(size=11),
                                             anchor="w", justify="left", wraplength=310))
        url = f"http://127.0.0.1:{self.e.feed_port}/video"
        obs = ctk.CTkFrame(out, fg_color="transparent")
        obs.columnconfigure(0, weight=1)
        ctk.CTkLabel(obs, text="OBS Media Source URL", text_color=TEXT, anchor="w").grid(row=0, column=0, sticky="w")
        entry = ctk.CTkEntry(obs, fg_color=CARD2, border_width=0, text_color=MUTED)
        entry.insert(0, url)
        entry.configure(state="readonly")
        entry.grid(row=1, column=0, sticky="ew", pady=(4, 0))
        ctk.CTkButton(obs, text="Copy", width=64, fg_color=ACCENT, hover_color=ACCENT_HOVER, text_color=BG,
                      command=lambda: (self.clipboard_clear(), self.clipboard_append(url))).grid(
            row=1, column=1, padx=(8, 0), pady=(4, 0))
        out.add(obs)
        out.add(ctk.CTkButton(out, text="Restart USB connection", fg_color=CARD2, hover_color="#2a2d38",
                              text_color=TEXT, command=self.e.restart_usb), pady=(10, 0))
        out.add(ctk.CTkButton(out, text="Open log file (send it if something goes wrong)", fg_color=CARD2,
                              hover_color="#2a2d38", text_color=TEXT, command=self._open_log), pady=(10, 4))
        out.finish()

        self._set_phone_enabled(False)

    def _connect_wifi(self):
        ip = self.ip_entry.get().strip() or None
        if self.e.pair_wifi(self.code_entry.get(), ip):
            self.code_entry.delete(0, "end")

    def _update_connection_card(self):
        e = self.e
        if e.connected and e.link == "tether":
            link = "● Connected by USB cable (tethering)"
        elif e.connected and e.link == "wifi":
            link = f"● Connected over Wi-Fi ({e.wifi_ip})"
        elif e.connected:
            link = "● Connected by USB cable"
        elif e.wifi_code and not e.wifi_wrong:
            link = f"Wi-Fi code {e.wifi_code[:3]} {e.wifi_code[3:]} saved - waiting for the phone"
        else:
            link = "Not connected"
        if self.link_lbl.cget("text") != link:
            self.link_lbl.configure(text=link, text_color=LIVE if e.connected else TEXT)
        note = e.wifi_note if (e.wifi_code or e.wifi_wrong or e.wifi_note) and not (e.connected and e.link == "usb") else ""
        if self.wifi_lbl.cget("text") != note:
            self.wifi_lbl.configure(text=note, text_color=WAIT if e.wifi_wrong else MUTED)
        show(self.forget_btn, bool(e.wifi_code))

    # ------------------------------------------------------------------ sending
    def _set(self, **kv):
        """Batch slider moves: at most one command every 60 ms."""
        self._local_edit = time.monotonic()
        self._pending.update(kv)
        if self._flush_job is None:
            self._flush_job = self.after(60, self._flush)

    def _flush(self):
        self._flush_job = None
        if self._pending:
            self.e.set(**self._pending)
            self._pending = {}

    def _send_now(self, cmd):
        self._local_edit = time.monotonic()
        self.e.send(cmd)

    def _on_iso(self, t):
        c = (self.e.phone or {}).get("caps", {})
        v = round(log_val(t, c.get("isoMin", 100), c.get("isoMax", 1600)))
        self.iso.value.configure(text=str(v))
        self._set(iso=v)

    def _on_shutter(self, t):
        c = (self.e.phone or {}).get("caps", {})
        v = round(log_val(t, c.get("expMinNs", 1e5), c.get("expMaxNs", 1e8)))
        self.shutter.value.configure(text=shutter_text(v))
        self._set(exposureNs=v)

    def _on_preview_click(self, ev):
        x0, y0, w, h = self._img_box
        if not self.e.connected or w <= 1:
            return
        x, y = (ev.x - x0) / w, (ev.y - y0) / h
        if 0 <= x <= 1 and 0 <= y <= 1:
            self.e.tap(x, y)

    # ------------------------------------------------------------------ state -> widgets
    def _set_phone_enabled(self, on):
        for s in self.phone_sections:
            for child in s.winfo_children():
                self._enable(child, on)

    def _enable(self, w, on):
        try:
            if isinstance(w, (ctk.CTkSlider, ctk.CTkSwitch, ctk.CTkSegmentedButton,
                              ctk.CTkOptionMenu, ctk.CTkButton)):
                w.configure(state="normal" if on else "disabled")
        except Exception:
            pass
        for c in w.winfo_children():
            self._enable(c, on)

    def _apply_phone_state(self, st):
        caps, s = st.get("caps", {}), st.get("settings", {})
        pv = st.get("appVersion")
        self.device_lbl.configure(text=st.get("device", "Android phone") + (f"  ·  phone app v{pv}" if pv else "  ·  phone app is outdated, please update it"))

        lenses = st.get("lenses", [])
        if lenses:
            self.lens.set(lenses[st.get("lens", 0)], lenses)
        res = st.get("resolutions", ["720p", "1080p", "1440p", "4K"])
        self.res.set(res[st.get("resolution", 1)], res)
        fps = [str(f) for f in caps.get("fps", [30])]
        self.fps.set(str(s.get("fps", 30)), fps)
        show(self.fps, len(fps) > 1)

        zmin, zmax = caps.get("zoomMin", 1), caps.get("zoomMax", 1)
        show(self.zoom, zmax > zmin)
        if zmax > zmin:
            self.zoom.slider.configure(from_=zmin, to=zmax)
            self.zoom.set(s.get("zoom", 1), f"{s.get('zoom', 1):.1f}×")

        manual = s.get("manualExposure", False)
        show(self.exp_mode, caps.get("manualSensor", False))
        self.exp_mode.set("Manual" if manual else "Auto")
        show(self.ev, caps.get("evSupported", False) and not manual)
        if caps.get("evSupported"):
            lo, hi = caps["evMin"], caps["evMax"]
            self.ev.slider.configure(from_=lo, to=hi, number_of_steps=max(1, hi - lo))
            ev = s.get("ev", 0)
            self.ev.set(ev, "0 EV" if ev == 0 else f"{ev * caps.get('evStep', 1):+.1f} EV")
        show(self.iso, manual)
        show(self.shutter, manual)
        if manual:
            self.iso.set(log_pos(s["iso"], caps["isoMin"], caps["isoMax"]), str(s["iso"]))
            self.shutter.set(log_pos(s["exposureNs"], caps["expMinNs"], caps["expMaxNs"]),
                             shutter_text(s["exposureNs"]))
        show(self.ae_lock, caps.get("aeLock", False) and not manual)
        self.ae_lock.set(s.get("aeLock", False))
        ab = caps.get("antibanding", [])
        show(self.antiband, len(ab) > 1)
        if len(ab) > 1:
            self.antiband.set(AB_LABELS.get(s.get("antibanding"), "Auto"), [AB_LABELS.get(a, a) for a in ab])
        show(self.torch, caps.get("hasFlash", False))
        self.torch.set(s.get("torch", False))

        has_focus = caps.get("minFocusDist", 0) > 0
        mf = s.get("manualFocus", False)
        show(self.focus_mode, caps.get("manualFocus", False))
        self.focus_mode.set("Manual" if mf else "Auto")
        show(self.focus, mf)
        self.focus.set(s.get("focus", 0), focus_text(s.get("focus", 0), caps.get("minFocusDist", 0)))
        self.focus_hint.configure(text="Tip: click the picture to focus on that spot" if has_focus
                                  else "This lens has fixed focus")

        awb = caps.get("awb", ["auto"])
        self.awb.set(AWB_LABELS.get(s.get("awb", "auto"), "Auto"), [AWB_LABELS.get(a, a) for a in awb])
        show(self.awb_lock, caps.get("awbLock", False))
        self.awb_lock.set(s.get("awbLock", False))

        self.jpeg.set(s.get("jpeg", 88), f"{s.get('jpeg', 88)}%")
        show(self.stab, caps.get("stabilization", False))
        self.stab.set(s.get("stabilization", False))
        for row, key in ((self.noise, "noise"), (self.edge, "edge")):
            opts = caps.get(key, [])
            show(row, len(opts) > 1)
            if len(opts) > 1:
                row.set(MODE_LABELS.get(s.get(key), "Normal"), [MODE_LABELS.get(o, o) for o in opts])

    # ------------------------------------------------------------------ loop
    def _tick(self):
        try:
            self._update()
        except Exception:      # an error must never freeze the window
            FILE_LOG.write("Window update error:\n" + traceback.format_exc())
        finally:
            self.after(33, self._tick)

    def report_callback_exception(self, exc, val, tb):
        FILE_LOG.write("Window error:\n" + "".join(traceback.format_exception(exc, val, tb)))

    def _update_clicked(self):
        up = self.up
        if not up:
            return
        if up.state == "ready":
            if up.install_now():
                self.after(800, self._close)
        else:
            import webbrowser
            webbrowser.open(up.page)

    def _update_banner(self):
        up = self.up
        text, btn = None, None
        if up and up.state == "downloading":
            text = f"Downloading update v{up.latest}… {int(up.progress * 100)}%"
        elif up and up.state == "ready":
            if not self.e.receiving:                 # not in use: update right away
                text = f"Installing update v{up.latest}…"
                if up.install_now():
                    self.after(1500, self._close)
            else:
                text, btn = f"Update v{up.latest} ready", "Restart now"
        elif up and up.state == "installing":
            text = f"Installing update v{up.latest}…"
        elif up and up.state == "available":
            text, btn = f"New version v{up.latest}", "Download"
        if text:
            self.update_lbl.configure(text=text)
            if btn:
                self.update_btn.configure(text=btn)
                self.update_btn.pack(side="left", padx=(0, 6), pady=4)
            else:
                self.update_btn.pack_forget()
            if not self._update_shown:
                self.update_box.grid(row=0, column=2, rowspan=2, sticky="e", padx=(0, 10))
                self._update_shown = True
        elif self._update_shown:
            self.update_box.grid_remove()
            self._update_shown = False

    def _update(self):
        e = self.e
        self._update_banner()
        self._update_connection_card()
        live = e.receiving                     # pictures are really arriving
        self.dot.configure(text_color=LIVE if live else WAIT)
        self.status_lbl.configure(text="Live" if live else ("Connected" if e.connected else "Not connected"))
        cam = e.vcam.name if e.vcam.cam else None
        self.vcam_lbl.configure(
            text=f"✓ Webcam ready: {cam}" if cam else "Webcam not available. " + vcam_help())
        if live:
            via = {"wifi": "Wi-Fi", "tether": "USB tethering"}.get(e.link, "USB")
            ps = e.phone_status
            delay = ""
            if "camMs" in ps:
                total = ps.get("camMs", 0) + ps.get("encMs", 0) + ps.get("ackMs", 0)
                delay = (f"  ·  delay ≈ {total} ms  (camera {ps.get('camMs')} · encode {ps.get('encMs')} · "
                         f"{'Wi-Fi' if e.link == 'wifi' else 'cable'}+PC {ps.get('ackMs')})")
            self.info_lbl.configure(text=f"via {via}  ·  {e.src_size}  ·  {e.fps_now:.0f} fps{delay}")
        elif e.connected:
            ps = e.phone_status
            self.info_lbl.configure(text=f"Phone camera frames: {ps.get('seen', '?')}  ·  sent: {ps.get('encoded', '?')}"
                                         + (f"  ·  errors: {ps['errors']}" if ps.get("errors") else ""))
        else:
            self.info_lbl.configure(text="")

        if e.phone_version != self._seen_version:
            self._seen_version = e.phone_version
            st = e.phone
            self._set_phone_enabled(bool(st))
            # don't fight the user while they drag a slider
            if st and time.monotonic() - self._local_edit > 0.6:
                self._apply_phone_state(st)
            elif st:
                self._seen_version = -1  # re-apply later

        with e.preview_lock:
            pv = e.preview
            e.preview = None
        if pv is not None and live:
            self._show_frame(pv)
        if live:
            self.placeholder.place_forget()
        else:
            if e.connected:
                problem = e.phone_status.get("problem")
                text = ("✓  Connected to the phone\n\nWaiting for the camera picture…"
                        + (f"\n\nPhone says: {problem}" if problem else "")
                        + "\n\nIf this stays: look at the phone screen, close other camera apps,\n"
                          "or pick 1080p in Quality.")
            else:
                text = (f"📱  {e.status}\n\n"
                        "Cable:  turn on USB debugging on the phone, plug it in and tap “Allow”.\n\n"
                        "No cable / USB not working?  On the phone open PhoneCam, tap the Wi-Fi button,\n"
                        "and type the code it shows in “Connection” on the right.")
            if self.placeholder.cget("text") != text:
                self.placeholder.configure(text=text)
            self.placeholder.place(relx=.5, rely=.45, anchor="center")
            if self._photo is not None:
                self._photo = ctk.CTkImage(light_image=self._blank, dark_image=self._blank, size=(2, 2))
                self.preview.configure(image=self._photo)   # never image=None (Tk error on Windows)
                self._photo = None

    def _show_frame(self, img: Image.Image):
        sf = self.preview._get_widget_scaling()  # CTkImage sizes are in logical (unscaled) units
        W = max(self.preview.winfo_width() / sf - 4, 2)
        H = max(self.preview.winfo_height() / sf - 4, 2)
        scale = min(W / img.width, H / img.height)
        w, h = max(1, int(img.width * scale)), max(1, int(img.height * scale))
        self._photo = ctk.CTkImage(light_image=img, dark_image=img, size=(w, h))
        self.preview.configure(image=self._photo)
        self._img_box = ((self.preview.winfo_width() - w * sf) / 2, (self.preview.winfo_height() - h * sf) / 2,
                         w * sf, h * sf)

    def _open_log(self):
        path = FILE_LOG.path
        if not path:
            return
        try:
            if platform.system() == "Windows":
                os.startfile(str(path))  # noqa: S606
            elif platform.system() == "Darwin":
                subprocess.Popen(["open", "-R", str(path)])
            else:
                subprocess.Popen(["xdg-open", str(path.parent)])
        except Exception:
            pass

    def _close(self):
        self.e.stop()
        self.destroy()


def run_gui(engine):
    from updater import Updater
    ctk.set_appearance_mode("dark")
    up = Updater(APP_VERSION, engine._log)
    up.start()
    App(engine, up).mainloop()
