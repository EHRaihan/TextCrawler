"""Launcher used both for `python run_app.py` and as the PyInstaller entry script."""

import sys

from linkbinder.main import main

if __name__ == "__main__":
    sys.exit(main())
