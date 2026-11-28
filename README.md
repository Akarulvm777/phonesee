# PhoneCam

Use your **Android phone's camera as a webcam for your PC, over the USB cable.**
It uses the phone's real camera: the main rear lens by default, up to 4K, plus
ultra-wide, telephoto or front lens, with autofocus, tap-to-focus, zoom and flashlight.

Plug the phone in and it shows up on the PC as a camera that **OBS, Zoom, Teams,
Discord, Google Meet** and other apps can use.

```
 Phone (PhoneCam app) ──USB cable (adb)──► PC (PhoneCam app) ──► virtual webcam  → Zoom / Teams / OBS…
                                                              └─► http://127.0.0.1:8090/video  → OBS Media Source
```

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
* Phone **Quality** menu: 1080p is the best balance, 4K gives the most detail.
  The PC **Webcam size** sets what apps see.
* *Sharpness* changes the JPEG quality. Higher looks better but uses more of the USB link.
* Tap the phone preview to focus. Tap the status bar to show the controls again after hiding them.
* Front camera is mirrored automatically (*Mirror* setting on the PC).
* Windows installer option "Start with Windows" keeps the camera ready whenever you plug in.

## Project layout

```
android/                 Android app (Kotlin, CameraX) → PhoneCam.apk
pc/phonecam.py           PC app (Python, Tk GUI, pyvirtualcam, adb)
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

### Protocol
The phone app listens on `127.0.0.1:4747`. The PC runs `adb forward tcp:4747 tcp:4747` and connects.
The phone sends `"PCAM" + 0x01`, then for each frame: `u32 length, u16 rotation, u16 flags (bit0 = front camera), JPEG`.
Only the newest frame is sent, so the delay stays low.
