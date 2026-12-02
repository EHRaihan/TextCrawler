"""Application entry point."""

import atexit
import os
import sys


def _ensure_std_streams() -> None:
    # In a windowed (no-console) build sys.stdout/stderr are None; some libraries
    # (e.g. Playwright's driver launcher) need real file handles.
    if sys.stdout is None:
        sys.stdout = open(os.devnull, "w", encoding="utf-8")
    if sys.stderr is None:
        sys.stderr = open(os.devnull, "w", encoding="utf-8")


def main() -> int:
    _ensure_std_streams()

    if "--selftest" in sys.argv:
        from .selftest import run_selftest
        idx = sys.argv.index("--selftest")
        report = sys.argv[idx + 1] if len(sys.argv) > idx + 1 else "linkbinder_selftest.txt"
        return run_selftest(report)

    from PySide6.QtGui import QIcon
    from PySide6.QtWidgets import QApplication

    from . import __app_name__
    from .resources import resource_path
    from .security.scratch import ScratchSpace
    from .ui.main_window import MainWindow
    from .ui.style import STYLESHEET, light_palette

    app = QApplication(sys.argv)
    app.setApplicationName(__app_name__)
    app.setStyle("Fusion")
    app.setPalette(light_palette())
    app.setStyleSheet(STYLESHEET)
    for icon_name in ("app.ico", "app.png"):
        icon_path = resource_path("assets", icon_name)
        if icon_path.exists():
            app.setWindowIcon(QIcon(str(icon_path)))
            break

    ScratchSpace.purge_stale()
    scratch = ScratchSpace()
    atexit.register(scratch.wipe)

    window = MainWindow(scratch)
    window.show()
    code = app.exec()
    scratch.wipe()
    return code


if __name__ == "__main__":
    sys.exit(main())
