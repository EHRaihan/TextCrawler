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

# JavaScript pages are rendered with the Edge/Chrome already on the computer
# (linkbinder/core/headless.py), so nothing extra is bundled for it. Playwright
# (~115 MB with its own Node.js) is only included on explicit request.
WITH_PLAYWRIGHT = os.environ.get("LINKBINDER_WITH_PLAYWRIGHT") == "1"
if WITH_PLAYWRIGHT:
    _d, _b, _h = collect_all("playwright")
    datas += _d
    binaries += _b
    hiddenimports += _h
    print("[spec] Bundling Playwright (large).")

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
              "PyQt5", "PyQt6", "PySide2", "setuptools", "pkg_resources", "toga", "pythonnet",
              # compiled (mypyc) module; requests falls back to pure-Python chardet
              "charset_normalizer", "cryptography",
              # ReportLab imports PIL.Image (core only); images are never embedded,
              # so drop Pillow's optional codecs (AVIF alone is 7.5 MB)
              "PIL._avif", "PIL._webp", "PIL._imagingcms", "PIL._imagingft", "PIL._imagingtk",
              "PIL._imagingmath", "PIL._imagingmorph", "PIL.ImageQt", "PIL.ImageTk",
              "PIL.AvifImagePlugin", "PIL.WebPImagePlugin", "PIL.ImageCms", "PIL.ImageFont",
              # only QtCore/QtGui/QtWidgets are used
              "PySide6.QtNetwork", "PySide6.QtQml", "PySide6.QtQuick", "PySide6.QtPdf",
              "PySide6.QtOpenGL", "PySide6.QtSvg", "PySide6.QtWebEngineCore",
              "lxml.objectify", "lxml.isoschematron"]
             + ([] if WITH_PLAYWRIGHT else ["playwright", "greenlet", "pyee"]),
    noarchive=False,
)


def _keep(entry) -> bool:
    """Drop Qt parts a plain QtWidgets app never loads (each is several MB)."""
    name = entry[0].replace("\\", "/").lower()
    if "__mypyc" in name:
        return False
    if "pyside6/" not in name:
        return True
    leaf = name.rsplit("/", 1)[-1]
    if leaf in ("opengl32sw.dll", "d3dcompiler_47.dll") or "/translations/" in name:
        return False
    if any(leaf.startswith(p) for p in ("qt6quick", "qt6qml", "qt6pdf", "qt6opengl", "qt6network",
                                        "qt6svg", "qt6virtualkeyboard", "qt6websockets")):
        return False
    if "/plugins/" in name:
        keep = ("/plugins/platforms/qwindows.dll", "/plugins/platforms/libqcocoa.dylib",
                "/plugins/platforms/libqxcb.so", "/plugins/platforms/libqwayland",
                "/plugins/styles/", "/plugins/imageformats/qico.dll")
        return any(k in name for k in keep)
    return True


a.binaries = [b for b in a.binaries if _keep(b)]
a.datas = [d for d in a.datas if _keep(d)]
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
