#!/usr/bin/env python3
import os
import re
import shutil
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ANDROID_APP = ROOT / "android" / "app" / "src" / "main"
JAVA_DIR = ANDROID_APP / "java" / "com" / "prorun" / "treadmill705"
RES_DIR = ANDROID_APP / "res"
MANIFEST = ANDROID_APP / "AndroidManifest.xml"
ICON_SRC = ROOT / "resources" / "icon.png"

def copy_java_files():
    JAVA_DIR.mkdir(parents=True, exist_ok=True)
    for name in ("MainActivity.java", "ProFormBlePlugin.java", "ProFormBleService.java"):
        src = ROOT / "android-native" / name
        if src.exists():
            shutil.copy2(src, JAVA_DIR / name)
            print(f"[OK] Copied {name}")

def patch_manifest():
    text = MANIFEST.read_text(encoding="utf-8")

    # Add BLE + Foreground Service + WakeLock + Notifications permissions
    perms = [
        '<uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30" />',
        '<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30" />',
        '<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" android:maxSdkVersion="30" />',
        '<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" android:maxSdkVersion="30" />',
        '<uses-permission android:name="android.permission.BLUETOOTH_SCAN" android:usesPermissionFlags="neverForLocation" />',
        '<uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />',
        '<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />',
        '<uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />',
        '<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />',
        '<uses-permission android:name="android.permission.WAKE_LOCK" />',
        '<uses-feature android:name="android.hardware.bluetooth_le" android:required="true" />',
    ]
    missing = [p for p in perms if f'android:name="{p.split(chr(34))[1]}"' not in text]
    if missing:
        inject = "\n    ".join(missing) + "\n"
        text = text.replace("</manifest>", f"    {inject}</manifest>")

    # Ensure usesPermissionFlags works with xmlns:android
    if "android:usesPermissionFlags" in text and 'xmlns:tools=' not in text:
        text = text.replace(
            'xmlns:android="http://schemas.android.com/apk/res/android"',
            'xmlns:android="http://schemas.android.com/apk/res/android"\n    xmlns:tools="http://schemas.android.com/tools"'
        )

    # Add ProFormBleService inside <application>
    if "ProFormBleService" not in text:
        service_xml = (
            '\n        <service\n'
            '            android:name=".ProFormBleService"\n'
            '            android:enabled="true"\n'
            '            android:exported="false"\n'
            '            android:foregroundServiceType="connectedDevice" />\n'
        )
        text = text.replace("</application>", f"{service_xml}    </application>")

    # Keep screen orientation portrait-friendly / flexible & allow background audio/ble
    MANIFEST.write_text(text, encoding="utf-8")
    print("[OK] Patched AndroidManifest.xml")

def patch_app_name():
    strings_xml = RES_DIR / "values" / "strings.xml"
    if strings_xml.exists():
        text = strings_xml.read_text(encoding="utf-8")
        text = re.sub(
            r'<string name="app_name">.*?</string>',
            '<string name="app_name">ProRun 705</string>',
            text
        )
        text = re.sub(
            r'<string name="title_activity_main">.*?</string>',
            '<string name="title_activity_main">ProRun 705</string>',
            text
        )
        strings_xml.write_text(text, encoding="utf-8")
        print("[OK] Updated strings.xml")

def patch_icon_colors():
    bg_xml = RES_DIR / "values" / "ic_launcher_background.xml"
    bg_xml.parent.mkdir(parents=True, exist_ok=True)
    bg_xml.write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<resources>\n'
        '    <color name="ic_launcher_background">#0E141B</color>\n'
        '</resources>\n',
        encoding="utf-8"
    )

def generate_icons():
    if not ICON_SRC.exists():
        print("[WARN] resources/icon.png not found, skipping icon generation")
        return

    densities = {
        "mdpi": (48, 108),
        "hdpi": (72, 162),
        "xhdpi": (96, 216),
        "xxhdpi": (144, 324),
        "xxxhdpi": (192, 432),
    }

    for density, (legacy_px, fg_px) in densities.items():
        d_dir = RES_DIR / f"mipmap-{density}"
        d_dir.mkdir(parents=True, exist_ok=True)

        # Standard square launcher icon
        subprocess.run(
            ["convert", str(ICON_SRC), "-resize", f"{legacy_px}x{legacy_px}", str(d_dir / "ic_launcher.png")],
            check=True,
        )
        # Round launcher icon
        subprocess.run(
            [
                "convert", str(ICON_SRC), "-resize", f"{legacy_px}x{legacy_px}",
                "(", "+clone", "-threshold", "-1", "-negate", "-fill", "white",
                "-draw", f"circle {legacy_px/2},{legacy_px/2} {legacy_px/2},0", ")",
                "-alpha", "off", "-compose", "CopyOpacity", "-composite",
                str(d_dir / "ic_launcher_round.png")
            ],
            check=True,
        )
        # Adaptive icon foreground (scaled inside safe 74% zone on #0E141B background)
        inner_px = int(fg_px * 0.78)
        subprocess.run(
            [
                "convert", "-size", f"{fg_px}x{fg_px}", "xc:#0E141B",
                "(", str(ICON_SRC), "-resize", f"{inner_px}x{inner_px}", ")",
                "-gravity", "center", "-composite",
                str(d_dir / "ic_launcher_foreground.png")
            ],
            check=True,
        )

    anydpi = RES_DIR / "mipmap-anydpi-v26"
    anydpi.mkdir(parents=True, exist_ok=True)
    adaptive_xml = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
        '    <background android:drawable="@color/ic_launcher_background"/>\n'
        '    <foreground android:drawable="@mipmap/ic_launcher_foreground"/>\n'
        '</adaptive-icon>\n'
    )
    (anydpi / "ic_launcher.xml").write_text(adaptive_xml, encoding="utf-8")
    (anydpi / "ic_launcher_round.xml").write_text(adaptive_xml, encoding="utf-8")
    print("[OK] Generated all Android launcher icons")

def patch_gradle_min_sdk():
    vars_gradle = ROOT / "android" / "variables.gradle"
    if vars_gradle.exists():
        text = vars_gradle.read_text(encoding="utf-8")
        text = re.sub(r"minSdkVersion\s*=\s*\d+", "minSdkVersion = 24", text)
        vars_gradle.write_text(text, encoding="utf-8")
        print("[OK] Verified minSdkVersion = 24")

def main():
    copy_java_files()
    patch_manifest()
    patch_app_name()
    patch_icon_colors()
    generate_icons()
    patch_gradle_min_sdk()

if __name__ == "__main__":
    main()
