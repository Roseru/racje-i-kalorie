"""Install the exact release APK on a disposable emulator and open registration."""

import argparse
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path


SCREEN = "/sdcard/calorie-registration-check.xml"


def adb(*args, timeout=30):
    return subprocess.check_output(("adb", *args), timeout=timeout, encoding="utf-8").strip()


def wait_for_text(*expected, enabled=False):
    end = time.monotonic() + 90
    last = []
    while time.monotonic() < end:
        try:
            adb("shell", "rm", "-f", SCREEN, timeout=5)
            adb("shell", "uiautomator", "dump", SCREEN, timeout=12)
            xml = adb("shell", "cat", SCREEN, timeout=5)
            nodes = list(ET.fromstring(xml).iter("node"))
        except (ET.ParseError, subprocess.SubprocessError):
            time.sleep(2)
            continue
        texts = {text: node for node in nodes for text in
                 (node.get("text"), node.get("content-desc")) if text}
        last = sorted(text for text in texts if text)
        if any("mailpit" in text.casefold() for text in last):
            raise ValueError("Mailpit hint visible on production registration.")
        if all(text in texts and (not enabled or texts[text].get("enabled") == "true")
               for text in expected):
            return texts
    raise ValueError(f"Expected {expected!r}, last visible text was {last!r}")


def tap(node):
    left, top, right, bottom = map(int, re.findall(r"\d+", node.attrib["bounds"]))
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--application-id", required=True, choices=["pl.roseru.kalorie.play"])
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", adb("get-serialno")):
        parser.error("Use an isolated, disposable emulator.")
    packages = adb("shell", "pm", "list", "packages", "--user", "0", args.application_id).splitlines()
    if f"package:{args.application_id}" in packages:
        parser.error("Use a fresh emulator without an existing copy of the release.")
    adb("install", str(args.apk), timeout=120)
    adb("shell", "am", "start", "-W", "-n", f"{args.application_id}/pl.roseru.kalorie.MainActivity")
    tap(wait_for_text("Profil", enabled=True)["Profil"])
    tap(wait_for_text("Konto i logowanie", enabled=True)["Konto i logowanie"])
    tap(wait_for_text("Utwórz konto", enabled=True)["Utwórz konto"])
    wait_for_text("Utwórz konto", "Adres e-mail", "Wyślij kod")
    print("Signed release installed. The emulator opened the public email registration screen.")


if __name__ == "__main__":
    main()
