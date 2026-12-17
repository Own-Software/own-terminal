"""Drive the phone UI over adb by visible text (Jetpack Compose exposes texts to uiautomator).

  ui.py dump                 print visible texts with their centre coordinates
  ui.py tap TEXT             tap the element whose text equals TEXT (else the first that contains it)
  ui.py wait TEXT [SECONDS]  wait until TEXT is on screen; exit 1 on timeout
  ui.py scroll               say whether any container's content doesn't fit (Compose marks a container
                             scrollable only when it actually overflows)
"""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET


def root():
    for _ in range(5):
        out = subprocess.run(
            ["adb", "exec-out", "uiautomator", "dump", "/dev/tty"], capture_output=True, text=True
        ).stdout
        start, end = out.find("<?xml"), out.rfind(">")
        if start >= 0:
            try:
                return ET.fromstring(out[start:end + 1].split("UI hierchary dumped")[0])
            except ET.ParseError:
                pass
        time.sleep(0.5)
    return None


def nodes():
    r = root()
    if r is None:
        return []
    found = []
    for n in r.iter("node"):
        label = n.get("text") or n.get("content-desc") or ""
        if label:
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
            found.append((label, (x1 + x2) // 2, (y1 + y2) // 2, n.get("enabled")))
    return found


def find(text):
    ns = nodes()
    exact = [n for n in ns if n[0] == text]
    return (exact or [n for n in ns if text in n[0]] or [None])[0]


def main():
    cmd = sys.argv[1]
    if cmd == "dump":
        for label, x, y, enabled in nodes():
            print(f"{label!r} @({x},{y}){'' if enabled == 'true' else ' [disabled]'}")
    elif cmd == "scroll":
        r = root()
        hits = [n.get("bounds") for n in r.iter("node") if n.get("scrollable") == "true"] if r is not None else []
        print("SCROLLS: " + ", ".join(hits) if hits else "fits, no scrolling")
    elif cmd == "tap":
        n = find(sys.argv[2])
        if not n:
            sys.exit(f"not on screen: {sys.argv[2]}")
        subprocess.run(["adb", "shell", "input", "tap", str(n[1]), str(n[2])], check=True)
    elif cmd == "wait":
        deadline = time.time() + float(sys.argv[3] if len(sys.argv) > 3 else 30)
        while time.time() < deadline:
            if find(sys.argv[2]):
                return
            time.sleep(0.3)
        sys.exit(f"timed out waiting for: {sys.argv[2]}")


main()
