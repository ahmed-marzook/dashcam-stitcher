#!/usr/bin/env python3
"""Checks every dashcam profile in app/src/main/assets/dashcams/.

For each profile: required fields are present, values are known, the regexes compile, and every
example name parses (clip names give a valid date and time; file names give a known camera).
Exit code 1 if anything is wrong. Standard library only.
"""
import datetime
import json
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
PROFILES = ROOT / "app" / "src" / "main" / "assets" / "dashcams"
SOURCES = {"NORMAL", "PARKING", "MANUAL", "IMPACT"}
ROLES = {"front", "rear", "interior"}
GPS = {"none", "nmea-folder", "novatek"}
CLOCKS = {"JAPAN", "UTC", "PHONE"}


def java_to_python(rx: str) -> str:
    # Java named groups (?<name>...) -> Python (?P<name>...), leaving look-behinds (?<= / (?<! alone.
    return re.sub(r"\(\?<(?![=!])", "(?P<", rx)


def check(path: pathlib.Path) -> list[str]:
    errors = []
    try:
        p = json.loads(path.read_text(encoding="utf-8"))
    except Exception as e:  # noqa: BLE001
        return [f"not valid JSON: {e}"]
    for key in ("id", "name", "sources", "clipName", "cameras"):
        if key not in p:
            errors.append(f"missing \"{key}\"")
    if errors:
        return errors
    if p["id"] != path.stem:
        errors.append(f"id \"{p['id']}\" should match the file name \"{path.stem}\"")
    if not isinstance(p["sources"], dict) or not p["sources"]:
        errors.append("\"sources\" must name at least one folder")
    else:
        for s, folders in p["sources"].items():
            if s not in SOURCES:
                errors.append(f"unknown source \"{s}\" (use {sorted(SOURCES)})")
            if not isinstance(folders, list) or not all(isinstance(f, str) and f for f in folders):
                errors.append(f"sources.{s} must be a list of folder paths")
    for code, role in p["cameras"].items():
        if role not in ROLES:
            errors.append(f"camera \"{code}\" has unknown role \"{role}\" (use {sorted(ROLES)})")
    if p.get("gps", "none") not in GPS:
        errors.append(f"unknown gps \"{p.get('gps')}\" (use {sorted(GPS)})")
    if p.get("clock") and p["clock"] not in CLOCKS:
        errors.append(f"unknown clock \"{p['clock']}\" (use {sorted(CLOCKS)})")

    def compile_(key):
        try:
            return re.compile(java_to_python(p[key]), re.IGNORECASE)
        except re.error as e:
            errors.append(f"{key} is not a valid regex: {e}")
            return None

    clip = compile_("clipName")
    file = compile_("fileName") if p.get("fileName") else clip
    if clip is not None:
        for g in ("y", "M", "d", "h", "m", "s"):
            if g not in clip.groupindex:
                errors.append(f"clipName needs a named group \"{g}\"")
    if file is not None and "cam" not in file.groupindex and "" not in p["cameras"]:
        errors.append("fileName needs a \"cam\" group (or cameras needs a \"\" entry)")

    examples = p.get("examples", {})
    if not examples.get("clipName"):
        errors.append("add at least one examples.clipName (a real clip or folder name from the card)")
    for name in examples.get("clipName", []):
        m = clip.search(name) if clip else None
        if not m:
            errors.append(f"example \"{name}\" doesn't match clipName")
            continue
        y = int(m["y"]) + (2000 if len(m["y"]) == 2 else 0)
        try:
            datetime.datetime(y, int(m["M"]), int(m["d"]), int(m["h"]), int(m["m"]), int(m["s"]))
        except ValueError as e:
            errors.append(f"example \"{name}\" gives a bad date/time: {e}")
        if not p.get("fileName") and not p.get("folderPerClip"):
            code = (m.groupdict().get("cam") or "").upper()
            if code not in {k.upper() for k in p["cameras"]}:
                errors.append(f"example \"{name}\" has camera code \"{code}\", which isn't in cameras")
    for name in examples.get("fileName", []):
        m = file.search(name) if file else None
        if not m:
            errors.append(f"example \"{name}\" doesn't match fileName")
            continue
        code = (m.groupdict().get("cam") or "").upper()
        if code not in {k.upper() for k in p["cameras"]}:
            errors.append(f"example \"{name}\" has camera code \"{code}\", which isn't in cameras")
    return errors


def main() -> int:
    files = sorted(PROFILES.glob("*.json"))
    if not files:
        print(f"No profiles found in {PROFILES}")
        return 1
    bad = 0
    for f in files:
        errs = check(f)
        print(("FAIL " if errs else "ok   ") + f.name)
        for e in errs:
            print("     - " + e)
        bad += bool(errs)
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
