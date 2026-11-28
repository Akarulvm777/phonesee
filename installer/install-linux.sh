#!/usr/bin/env bash
# Installs PhoneCam for the current user and sets up the virtual webcam driver.
set -e
cd "$(dirname "$0")"
mkdir -p ~/.local/bin ~/.local/share/applications
cp phonecam ~/.local/bin/phonecam && chmod +x ~/.local/bin/phonecam
cat > ~/.local/share/applications/phonecam.desktop <<D
[Desktop Entry]
Name=PhoneCam
Comment=Use your phone as a webcam over USB
Exec=$HOME/.local/bin/phonecam
Icon=camera-web
Terminal=false
Type=Application
Categories=AudioVideo;
D
echo "Setting up the virtual webcam (needs sudo)…"
if command -v apt-get >/dev/null; then sudo apt-get install -y v4l2loopback-dkms
elif command -v dnf >/dev/null; then sudo dnf install -y v4l2loopback
elif command -v pacman >/dev/null; then sudo pacman -S --needed v4l2loopback-dkms; fi
echo "options v4l2loopback devices=1 exclusive_caps=1 card_label=PhoneCam" | sudo tee /etc/modprobe.d/phonecam.conf >/dev/null
echo "v4l2loopback" | sudo tee /etc/modules-load.d/phonecam.conf >/dev/null
sudo modprobe -r v4l2loopback 2>/dev/null || true
sudo modprobe v4l2loopback
echo "Done. Start 'PhoneCam' from your app menu, then plug in the phone."
