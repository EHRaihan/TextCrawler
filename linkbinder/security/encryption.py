"""AES-256 PDF encryption (done fully in memory) and atomic file output."""

import io
import os
from pathlib import Path

from pypdf import PdfReader, PdfWriter


def encrypt_pdf_bytes(data: bytes, password: str) -> bytes:
    """Return ``data`` re-written with AES-256 (PDF 2.0 / R6) password protection.

    Outlines, link annotations and named destinations are preserved because the
    whole document root is cloned. Requires ``pycryptodome`` (or ``cryptography``).
    """
    if not password:
        raise ValueError("Password must not be empty")
    from pypdf._crypt_providers import crypt_provider
    if crypt_provider[0] == "local_crypt_fallback":
        raise RuntimeError("AES encryption needs the 'pycryptodome' package (pip install pycryptodome).")
    reader = PdfReader(io.BytesIO(data))
    writer = PdfWriter(clone_from=reader)
    writer.encrypt(user_password=password, owner_password=None, algorithm="AES-256")
    out = io.BytesIO()
    writer.write(out)
    return out.getvalue()


def write_atomic(path: Path, data: bytes) -> None:
    """Write via a temp file in the destination folder, then rename into place."""
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(f".{path.name}.{os.urandom(4).hex()}.part")
    try:
        with open(tmp, "wb") as fh:
            fh.write(data)
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(tmp, path)
    finally:
        if tmp.exists():
            try:
                tmp.unlink()
            except OSError:
                pass
