"""Build the release files into dist/:
   PhonePCShare.apk                  the Android app
   phone-pc-share-extension.zip      the Chrome extension (the web/ folder)

Usage:  python tools/package.py          (builds the APK with Gradle first)
        python tools/package.py --no-apk (only zips the extension)
"""
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DIST = ROOT / "dist"
WEB = ROOT / "web"
ANDROID = ROOT / "android"


def zip_extension():
    out = DIST / "phone-pc-share-extension.zip"
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        for p in sorted(WEB.rglob("*")):
            if p.is_file():
                # files sit inside a "phone-pc-share" folder, so unzipping gives one folder to load
                z.write(p, Path("phone-pc-share") / p.relative_to(WEB))
    print("  ", out.relative_to(ROOT))


def build_apk():
    gradlew = ANDROID / ("gradlew.bat" if sys.platform == "win32" else "gradlew")
    subprocess.run([str(gradlew), "assembleDebug", "-q"], cwd=ANDROID, check=True)
    src = ANDROID / "app/build/outputs/apk/debug/app-debug.apk"
    shutil.copy2(src, DIST / "PhonePCShare.apk")
    print("  ", (DIST / "PhonePCShare.apk").relative_to(ROOT))


if __name__ == "__main__":
    DIST.mkdir(exist_ok=True)
    print("Packaging into dist/:")
    zip_extension()
    if "--no-apk" not in sys.argv:
        build_apk()
