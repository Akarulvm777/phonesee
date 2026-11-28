"""Self-update for PhoneCam on the PC.

Checks the latest GitHub Release of the project. On Windows it downloads the new
installer and runs it silently (the installer restarts PhoneCam). On macOS/Linux
it reports the new version so the window can offer a download button.
"""
import json
import os
import platform
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
from pathlib import Path

REPO = "Akarulvm777/phonesee"
LATEST_API = f"https://api.github.com/repos/{REPO}/releases/latest"
RELEASES_PAGE = f"https://github.com/{REPO}/releases/latest"
CHECK_EVERY_S = 6 * 3600
IS_WIN = platform.system() == "Windows"

ASSET_FOR_OS = {
    "Windows": "PhoneCam-Setup-Windows.exe",
    "Darwin": "PhoneCam-macOS.dmg",
    "Linux": "PhoneCam-Linux.tar.gz",
}


def parse_version(v):
    """'v2.10.1' -> (2, 10, 1); anything unparsable -> None."""
    try:
        parts = tuple(int(x) for x in str(v).strip().lstrip("vV").split("."))
        return parts if len(parts) == 3 else None
    except ValueError:
        return None


def is_newer(remote, local):
    r, l = parse_version(remote), parse_version(local)
    return r is not None and l is not None and r > l


class Updater:
    def __init__(self, current_version, log):
        self.current = current_version
        self.log = log
        self.latest = None            # e.g. "2.2.0" when a newer release exists
        self.state = "idle"           # idle | checking | available | downloading | ready | installing | error
        self.progress = 0.0
        self.error = None
        self.page = RELEASES_PAGE
        self._installer = None
        self._lock = threading.Lock()

    @property
    def can_self_install(self):
        return IS_WIN and getattr(sys, "frozen", False)

    def start(self):
        if parse_version(self.current) is None:      # running from source ("dev"): don't update
            return
        threading.Thread(target=self._run, daemon=True).start()

    def _run(self):
        time.sleep(5)                                 # let the app start first
        while True:
            try:
                self.check_and_download()
            except Exception as e:                    # network problems must never bother the user
                self.state, self.error = "error", str(e)
                self.log(f"Update check failed: {e}")
            time.sleep(CHECK_EVERY_S)

    def check_and_download(self):
        with self._lock:
            if self.state in ("downloading", "ready", "installing"):
                return
            self.state = "checking"
        req = urllib.request.Request(LATEST_API, headers={
            "Accept": "application/vnd.github+json", "User-Agent": "PhoneCam-Updater"})
        with urllib.request.urlopen(req, timeout=15) as r:
            rel = json.load(r)
        tag = rel.get("tag_name", "")
        self.page = rel.get("html_url") or RELEASES_PAGE
        if not is_newer(tag, self.current):
            self.state = "idle"
            return
        self.latest = tag.lstrip("vV")
        self.log(f"Update available: {self.current} -> {self.latest}")
        if not self.can_self_install:
            self.state = "available"
            return
        name = ASSET_FOR_OS["Windows"]
        asset = next((a for a in rel.get("assets", []) if a.get("name") == name), None)
        if not asset:
            self.state = "available"
            return
        self.state = "downloading"
        dest = Path(tempfile.gettempdir()) / f"PhoneCam-Setup-{self.latest}.exe"
        self._download(asset["browser_download_url"], dest, asset.get("size") or 0)
        self._installer = dest
        self.state = "ready"
        self.log(f"Update {self.latest} downloaded")

    def _download(self, url, dest, size):
        tmp = dest.with_suffix(".part")
        req = urllib.request.Request(url, headers={"User-Agent": "PhoneCam-Updater"})
        with urllib.request.urlopen(req, timeout=60) as r, open(tmp, "wb") as f:
            total = size or int(r.headers.get("Content-Length") or 0)
            got = 0
            while True:
                chunk = r.read(1 << 16)
                if not chunk:
                    break
                f.write(chunk)
                got += len(chunk)
                if total:
                    self.progress = got / total
        if size and tmp.stat().st_size != size:
            tmp.unlink(missing_ok=True)
            raise IOError("download incomplete")
        os.replace(tmp, dest)

    def install_now(self):
        """Run the downloaded installer silently; it closes PhoneCam and starts the new one."""
        if self.state != "ready" or not self._installer:
            return False
        self.state = "installing"
        self.log(f"Installing update {self.latest}")
        flags = 0x00000008 | 0x00000200  # DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP
        subprocess.Popen([str(self._installer), "/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART",
                          "/CLOSEAPPLICATIONS"], creationflags=flags, close_fds=True)
        return True
