#!/usr/bin/env python3
"""Вывести тексты на экране, в которых есть подстрока (uiautomator). texts.py "подстрока" """
import subprocess, sys, xml.etree.ElementTree as ET
want = sys.argv[1] if len(sys.argv) > 1 else ""
subprocess.run(["adb", "shell", "uiautomator", "dump", "/sdcard/ui.xml"], capture_output=True)
xml = subprocess.run(["adb", "shell", "cat", "/sdcard/ui.xml"], capture_output=True, text=True).stdout
try:
    root = ET.fromstring(xml[xml.index("<"):])
    print(" | ".join(t for t in (n.get("text") for n in root.iter("node")) if t and want in t)[:900])
except Exception as e:
    print("dump error:", e)
