# -*- mode: python ; coding: utf-8 -*-
# PyInstaller spec for LinkBinder.
#   Windows / Linux : single-file windowed executable  -> dist/LinkBinder(.exe)
#   macOS           : windowed .app bundle             -> dist/LinkBinder.app
# Build with:  python build_app.py   (or: pyinstaller --noconfirm LinkBinder.spec)

import os
import sys

from PyInstaller.utils.hooks import collect_all, collect_submodules

ROOT = os.path.abspath(SPECPATH)  # noqa: F821  (provided by PyInstaller)
DEBUG_CONSOLE = os.environ.get("LINKBINDER_DEBUG") == "1"   # set by `build_app.py --debug`
ONEDIR = os.environ.get("LINKBINDER_ONEDIR") == "1"         # set by `build_app.py --onedir`
APP_NAME = "LinkBinder-debug" if DEBUG_CONSOLE else "LinkBinder"

datas = [(os.path.join(ROOT, "assets"), "assets")]
binaries = []
hiddenimports = [
    "lxml.etree", "lxml.html", "lxml._elementpath",
    "bs4.builder._lxml", "bs4.builder._htmlparser", "soupsieve",
    "pypdf", "Crypto", "Crypto.Cipher.AES", "Crypto.Cipher.ARC4", "Crypto.Util.Padding",
    "chardet", "idna", "certifi",
]
hiddenimports += collect_submodules("linkbinder")
hiddenimports += collect_submodules("reportlab.pdfbase")
hiddenimports += collect_submodules("reportlab.graphics.barcode")
hiddenimports += collect_submodules("pypdf")
hiddenimports += collect_submodules("Crypto.Cipher")

# Optional JavaScript rendering support: bundled only if Playwright is installed.
try:
    import playwright  # noqa: F401
    _d, _b, _h = collect_all("playwright")
    datas += _d
    binaries += _b
    hiddenimports += _h
    print("[spec] Playwright found - JavaScript rendering support will be bundled.")
except ImportError:
    print("[spec] Playwright not installed - building without JavaScript rendering support.")

icon_win = os.path.join(ROOT, "assets", "app.ico")
icon_mac = os.path.join(ROOT, "assets", "app.icns")
icon = icon_mac if sys.platform == "darwin" and os.path.exists(icon_mac) else (
    icon_win if os.path.exists(icon_win) else None)

a = Analysis(
    [os.path.join(ROOT, "run_app.py")],
    pathex=[ROOT],
    binaries=binaries,
    datas=datas,
    hiddenimports=hiddenimports,
    hookspath=[],
    runtime_hooks=[],
    excludes=["tkinter", "matplotlib", "numpy", "pandas", "scipy", "IPython", "pytest",
              "PyQt5", "PyQt6", "PySide2",
              # compiled (mypyc) module; requests falls back to pure-Python chardet
              "charset_normalizer", "cryptography"],
    noarchive=False,
)
a.binaries = [b for b in a.binaries if "__mypyc" not in b[0]]
pyz = PYZ(a.pure)

if ONEDIR and sys.platform != "darwin":
    # Folder build: dist/LinkBinder/LinkBinder.exe plus its DLLs. Starts faster and
    # never unpacks to %TEMP% (friendlier to Smart App Control / antivirus).
    exe = EXE(pyz, a.scripts, [], exclude_binaries=True, name=APP_NAME, debug=False,
              strip=False, upx=False, console=DEBUG_CONSOLE, icon=icon)
    coll = COLLECT(exe, a.binaries, a.datas, strip=False, upx=False, name=APP_NAME)
elif sys.platform == "darwin":
    exe = EXE(pyz, a.scripts, [], exclude_binaries=True, name=APP_NAME, debug=False,
              strip=False, upx=False, console=False, icon=icon)
    coll = COLLECT(exe, a.binaries, a.datas, strip=False, upx=False, name=APP_NAME)
    app = BUNDLE(
        coll,
        name=f"{APP_NAME}.app",
        icon=icon,
        bundle_identifier="local.linkbinder.app",
        info_plist={"NSHighResolutionCapable": True, "CFBundleShortVersionString": "1.0.0",
                    "LSApplicationCategoryType": "public.app-category.productivity"},
    )
else:
    exe = EXE(
        pyz, a.scripts, a.binaries, a.datas, [],
        name=APP_NAME,
        debug=False,
        bootloader_ignore_signals=False,
        strip=False,
        upx=False,
        runtime_tmpdir=None,
        console=DEBUG_CONSOLE,  # False == --windowed / --noconsole
        disable_windowed_traceback=False,
        icon=icon,
    )
