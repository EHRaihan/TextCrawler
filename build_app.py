"""One-command build: install dependencies and package LinkBinder with PyInstaller.

Usage:
    python build_app.py              # install requirements + build
    python build_app.py --with-js    # also bundle Playwright (usually unnecessary: installed Edge/Chrome renders JS)
    python build_app.py --skip-install
    python build_app.py --test       # run the offline smoke test before building
"""

import argparse
import os
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent


def run(cmd):
    print("\n> " + " ".join(str(c) for c in cmd), flush=True)
    subprocess.check_call([str(c) for c in cmd], cwd=ROOT)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--with-js", action="store_true",
                    help="also bundle Playwright (+~40 MB); normally the installed Edge/Chrome renders JS pages")
    ap.add_argument("--skip-install", action="store_true", help="don't pip install anything")
    ap.add_argument("--test", action="store_true", help="run tests/smoke_test.py before building")
    ap.add_argument("--keep-build", action="store_true", help="keep previous build/ and dist/ folders")
    ap.add_argument("--onedir", action="store_true",
                    help="Windows/Linux: build a folder (dist/LinkBinder/) instead of a single .exe")
    ap.add_argument("--debug", action="store_true", help="build with a console window to see tracebacks")
    args = ap.parse_args()
    if args.onedir:
        os.environ["LINKBINDER_ONEDIR"] = "1"
    if args.debug:
        os.environ["LINKBINDER_DEBUG"] = "1"

    if sys.version_info < (3, 9):
        print("Python 3.9 or newer is required.")
        return 1

    py = sys.executable
    if not args.skip_install:
        run([py, "-m", "pip", "install", "--upgrade", "pip"])
        run([py, "-m", "pip", "install", "-r", ROOT / "requirements.txt", "pyinstaller>=6.3"])
        if args.with_js:
            run([py, "-m", "pip", "install", "-r", ROOT / "requirements-js.txt"])
    if args.with_js:
        os.environ["LINKBINDER_WITH_PLAYWRIGHT"] = "1"

    if args.test:
        run([py, ROOT / "tests" / "smoke_test.py"])

    if not args.keep_build:
        for d in ("build", "dist"):
            shutil.rmtree(ROOT / d, ignore_errors=True)

    run([py, "-m", "PyInstaller", "--noconfirm", "--clean", ROOT / "LinkBinder.spec"])

    name = "LinkBinder-debug" if args.debug else "LinkBinder"
    ext = ".exe" if sys.platform.startswith("win") else ""
    if sys.platform == "darwin":
        out = ROOT / "dist" / f"{name}.app"
    elif args.onedir:
        out = ROOT / "dist" / name / f"{name}{ext}"
    else:
        out = ROOT / "dist" / f"{name}{ext}"
    if out.exists():
        print(f"\nBuild complete: {out}")
        return 0
    print("\nBuild finished but the expected output was not found; check the PyInstaller log above.")
    return 1


if __name__ == "__main__":
    sys.exit(main())
