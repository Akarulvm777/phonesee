# PhoneCam

Use your **Android phone's camera as a webcam for your PC, over the USB cable.**
It uses the phone's real camera: the main rear lens by default, up to 4K, plus
ultra-wide, telephoto or front lens, with autofocus, tap-to-focus, zoom and flashlight.

Plug the phone in and it shows up on the PC as a camera that **OBS, Zoom, Teams,
Discord, Google Meet** and other apps can use. The PC app is also a live **monitor**
for the phone camera, and every camera setting can be changed from either the phone or the PC.

| PC app | Phone app | Phone settings |
|---|---|---|
| ![PC](docs/pc-app.png) | ![Phone](docs/phone-main.png) | ![Settings](docs/phone-settings.png) |

### Camera controls (phone and PC, kept in sync)
* **Lens:** main, ultra-wide, telephoto, front. **Quality:** 720p / 1080p / 1440p / 4K. **Frame rate:** 15–60 fps. **Zoom**
* **Light:** brightness (EV), Manual/Pro mode with **ISO** and **shutter speed**, exposure lock,
  anti-flicker 50/60 Hz for indoor lights, **flashlight**
* **Focus:** continuous autofocus, **click/tap a spot to focus**, **manual focus** distance (far → macro)
* **Color:** white balance presets (daylight, cloudy, shade, warm bulb, fluorescent…), white-balance lock
* **Image:** stabilization, noise reduction, detail enhancement, image quality
* Controls a lens can't do are hidden automatically. Settings are remembered.

### Low lag
* The phone only ever sends the **newest** frame. The PC confirms each frame and at most 2 are on the way,
  so delay **can't build up**. If the PC is busy, old frames are dropped instead of queued.
* The phone doesn't encode frames the PC can't take yet (less heat and battery).
* Measured with the simulator: **~17 ms** from capture to the PC webcam (30 fps, 1080p).
  The PC app shows its own processing time per frame under the picture.
* Best results: **1080p at 30 fps**, cable plugged straight into the PC (not a hub), "Image quality" around 85–90.

```
 Phone (PhoneCam app) ──USB cable (adb)──► PC (PhoneCam app) ──► virtual webcam  → Zoom / Teams / OBS…
                                                              └─► http://127.0.0.1:8090/video  → OBS Media Source
```

## USB cable or Wi-Fi

* **USB cable** (best picture, least delay) is used automatically whenever the phone is plugged in and USB debugging works.
* **Wi-Fi with a code:** on the phone tap the **Wi-Fi** button and switch it on. It shows a 6-digit code.
  Type the code in **Connection** in the PC app and click **Connect**. The PC finds the phone on your network
  (same Wi-Fi needed) and reconnects by itself next time. Without the code, nobody else on the network can connect.
  If the phone isn't found (some networks block searching), also type the phone address shown under the code.
* **Cable without USB debugging (USB tethering):** plug the phone in and turn on *Settings → Network → Hotspot &
  tethering → USB tethering* (Samsung: *Connections → Mobile Hotspot and Tethering*). With the phone's Wi-Fi switch on in
  PhoneCam, the PC connects through the cable with the same code: as smooth as USB, no Developer options.
  Tip: turn off mobile data on the phone so the PC doesn't use it for internet.
* Plugging the cable in (USB debugging or tethering) while on Wi-Fi switches to the cable; unplugging falls back to Wi-Fi.
* **Smoother on Wi-Fi** (on by default): 720p over plain Wi-Fi and picture quality that adapts to how fast the link is;
  the phone also keeps its Wi-Fi at full speed while streaming. The cable always gets full quality.

## Install

| Where   | File                           | How |
|---------|--------------------------------|-----|
| Phone   | `PhoneCam.apk`                 | Copy to the phone, open it, allow "install unknown apps" |
| Windows | `PhoneCam-Setup-Windows.exe`   | Run the installer |
| macOS   | `PhoneCam-macOS.dmg`           | Drag PhoneCam to Applications (first launch: right-click → Open) |
| Linux   | `PhoneCam-Linux.tar.gz`        | Extract, run `./install-linux.sh` |

The files are built automatically by GitHub Actions (`.github/workflows/build.yml`)
on every push to `main`: open the **Actions** tab → latest run → **Artifacts**.
Push a tag like `v1.0.0` to also publish them as a GitHub Release.

### One-time setup

1. **Phone: turn on USB debugging.** Settings → About phone → tap *Build number* 7 times.
   Then Settings → System → Developer options → turn on **USB debugging**.
2. **PC: the virtual webcam driver.**
   * **Windows:** install [OBS Studio](https://obsproject.com) once (it adds the
     "OBS Virtual Camera" driver). Some phones (e.g. Samsung) also need the
     maker's USB driver.
   * **macOS:** install OBS Studio, open it once, click *Start Virtual Camera*,
     approve the system extension, then quit OBS.
   * **Linux:** `install-linux.sh` sets up `v4l2loopback` (a camera named "PhoneCam").

## Use

1. Start **PhoneCam** on the PC.
2. Plug in the phone. The first time, tap **Allow** on the phone's "Allow USB debugging?" prompt (tick *Always allow*).
3. The PC opens the PhoneCam app on the phone automatically, and the stream starts.
4. In your video app, pick the camera:
   * Windows: **"OBS Virtual Camera"** (or "Unity Video Capture" if installed)
   * macOS: **"OBS Virtual Camera"**
   * Linux: **"PhoneCam"**

### In OBS
* **Video Capture Device** → choose the camera above (don't start OBS's own virtual camera at the same time), **or**
* **Media Source** → untick *Local File* → Input: `http://127.0.0.1:8090/video`
  (the PC app has a *Copy* button for this URL).

### Tips
* For a landscape picture, turn the phone sideways (or use *Rotate* on the PC).
* Phone **Quality** menu: 1080p is the best balance, 4K gives the most detail but is heavier for the PC.
  The PC **Webcam size** sets what apps see.
* *Image quality* changes the JPEG quality. Higher looks better but uses more of the USB link.
* Tap the phone preview (or click the PC preview) to focus there.
* The moon button dims the phone screen while streaming (saves battery, less heat).
* Front camera is mirrored automatically (*Mirror* setting on the PC).
* Windows installer option "Start with Windows" keeps the camera ready whenever you plug in.

## Troubleshooting

| What you see | Try this |
|---|---|
| PC says **Connected** but no picture | Look at the phone: the status pill says what's wrong. Close other apps using the camera, pick **1080p**, or switch lens and back. |
| Keeps disconnecting when you move the phone | Usually the cable or USB port: use the cable that came with the phone, plug straight into the PC (no hub), and avoid bending the plug. Set the phone's USB mode to **File transfer** if it keeps resetting. |
| Nothing happens when plugging in / "No phone found over USB" | Check **USB debugging** is still on (phones sometimes turn it off), Samsung: turn **Auto Blocker** off, set USB mode to **File transfer**, use a data cable. Then Developer options → **Revoke USB debugging authorizations**, replug and tap **Allow**. The **Restart USB connection** button in the PC app can also help. |
| Webcam not available | Install OBS Studio once (Windows/Mac) and restart PhoneCam. |

The PC app keeps a log (button **Open log file** at the bottom of the right panel):
Windows `%LOCALAPPDATA%\PhoneCam\phonecam.log`, macOS `~/Library/Logs/PhoneCam/phonecam.log`,
Linux `~/.local/state/phonecam/phonecam.log`. Send it along when reporting a problem.

## Project layout

```
android/                 Android app (Kotlin, CameraX, Jetpack Compose) → PhoneCam.apk
pc/phonecam.py           PC engine: adb, stream, virtual webcam, OBS feed (OpenCV, pyvirtualcam)
pc/gui.py                PC window (CustomTkinter)
installer/               Windows Inno Setup script, Linux install script
tools/fake_phone.py      Simulated phone for testing the PC app without a device
.github/workflows/       Builds the APK + Windows/macOS/Linux installers
```

### Run from source
```bash
pip install -r pc/requirements.txt
python pc/phonecam.py              # needs adb on PATH (Android platform-tools)
```
```bash
cd android && gradle assembleRelease   # needs Android SDK; APK in app/build/outputs/apk/release/
```

### Test without a phone
```bash
python tools/fake_phone.py 0 --fast &     # simulated phone, prints measured delay
python pc/phonecam.py --no-adb
```
Phone UI screenshots (no device needed): `cd android && gradle recordRoborazziDebug`, output in `app/build/screens/`.

### Protocol (v2)
The phone app listens on `127.0.0.1:4747`. The PC runs `adb forward tcp:4747 tcp:4747` and connects.
Phone → PC: `"PCAM" + 0x02`, then messages: `0x01` frame (`u32 length, u16 rotation, u16 flags, JPEG`)
or `0x02` state (`u32 length, JSON` with caps, settings, lenses).
PC → phone: one JSON per line: `{"set":{…}}`, `{"lens":n}`, `{"resolution":n}`, `{"tap":[u,v]}`, `{"reset":true}`,
and `{"a":1}` after each processed frame (flow control).
