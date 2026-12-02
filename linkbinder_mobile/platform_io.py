"""Saving, opening and sharing the finished PDF.

Android: the PDF is written to the public Downloads/LinkBinder folder through
MediaStore (Android 10+, no storage permission needed) and opened/shared with
Intents. Elsewhere (desktop testing) it is written to ~/Documents/LinkBinder.
"""

import os
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Optional, Tuple


def is_android() -> bool:
    return hasattr(sys, "getandroidapilevel") or "ANDROID_DATA" in os.environ


def _activity(app):
    try:
        return app._impl.native
    except Exception:
        from java import jclass
        return jclass("org.beeware.android.MainActivity").singletonThis


def export_pdf(app, src: Path) -> Tuple[Optional[object], str]:
    """Copy ``src`` somewhere the user can reach. Returns (handle, human-readable location)."""
    if not is_android():
        dest_dir = Path.home() / "Documents" / "LinkBinder"
        dest_dir.mkdir(parents=True, exist_ok=True)
        dest = dest_dir / src.name
        if dest.resolve() != src.resolve():
            shutil.copy2(src, dest)
        return dest, str(dest)

    from java import jclass

    activity = _activity(app)
    data = src.read_bytes()
    try:
        ContentValues = jclass("android.content.ContentValues")
        Downloads = jclass("android.provider.MediaStore$Downloads")
        values = ContentValues()
        values.put("_display_name", src.name)
        values.put("mime_type", "application/pdf")
        values.put("relative_path", "Download/LinkBinder")
        resolver = activity.getContentResolver()
        uri = resolver.insert(Downloads.EXTERNAL_CONTENT_URI, values)
        stream = resolver.openOutputStream(uri)
        try:
            step = 1 << 20
            for i in range(0, len(data), step):
                stream.write(data[i:i + step])
            stream.flush()
        finally:
            stream.close()
        return uri, f"Downloads/LinkBinder/{src.name}"
    except Exception:
        # Android 9 and older: app-specific external folder (visible over USB).
        ext = activity.getExternalFilesDir(None)
        dest = Path(str(ext.getAbsolutePath())) / src.name
        dest.write_bytes(data)
        return None, str(dest)


def open_pdf(app, handle) -> Optional[str]:
    """Open the exported PDF in the default viewer. Returns an error message or None."""
    if handle is None:
        return "Opening is not available on this Android version; find the file in your file manager."
    if not is_android():
        p = str(handle)
        if sys.platform.startswith("win"):
            os.startfile(p)  # type: ignore[attr-defined]
        else:
            subprocess.Popen(["open" if sys.platform == "darwin" else "xdg-open", p])
        return None
    from java import jclass
    Intent = jclass("android.content.Intent")
    intent = Intent(Intent.ACTION_VIEW)
    intent.setDataAndType(handle, "application/pdf")
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK)
    try:
        _activity(app).startActivity(intent)
    except Exception:
        return "No PDF viewer app found. Install one (e.g. Google Drive or a PDF reader), or use Share."
    return None


def share_pdf(app, handle) -> Optional[str]:
    if handle is None or not is_android():
        return "Sharing is only available on Android."
    from java import cast, jclass
    Intent = jclass("android.content.Intent")
    Parcelable = jclass("android.os.Parcelable")
    intent = Intent(Intent.ACTION_SEND)
    intent.setType("application/pdf")
    intent.putExtra(Intent.EXTRA_STREAM, cast(Parcelable, handle))
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    chooser = Intent.createChooser(intent, "Share PDF")
    chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    _activity(app).startActivity(chooser)
    return None
