#!/usr/bin/env python3
"""Нажать на элемент экрана по тексту (uiautomator). tap.py "текст" [номер совпадения, с 0; -1 — последнее]"""
import re, subprocess, sys, time, xml.etree.ElementTree as ET

want = sys.argv[1]
idx = int(sys.argv[2]) if len(sys.argv) > 2 else 0

for attempt in range(4):
    dump = subprocess.run(["adb", "shell", "uiautomator", "dump", "/sdcard/ui.xml"], capture_output=True, text=True)
    xml = subprocess.run(["adb", "shell", "cat", "/sdcard/ui.xml"], capture_output=True, text=True).stdout
    try:
        root = ET.fromstring(xml[xml.index("<"):])
    except Exception:
        time.sleep(1)
        continue
    nodes = [n for n in root.iter("node") if want in (n.get("text") or "") or want in (n.get("content-desc") or "")]
    exact = [n for n in nodes if n.get("text") == want or n.get("content-desc") == want]
    pick = exact or nodes
    if pick:
        n = pick[idx]
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
        subprocess.run(["adb", "shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2)])
        print(f"tap '{want}' at {(x1 + x2) // 2},{(y1 + y2) // 2}")
        sys.exit(0)
    time.sleep(1.5)
print(f"NOT FOUND: {want}; dump: {(dump.stdout + dump.stderr).strip()[:300]}")
try:
    print("texts: " + ", ".join(sorted({n.get("text") for n in root.iter("node") if n.get("text")}))[:600])
except Exception:
    pass
sys.exit(1)
