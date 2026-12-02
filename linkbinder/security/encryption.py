"""AES-256 PDF encryption (done fully in memory) and atomic file output."""

import io
import os
import secrets
from pathlib import Path

from pypdf import PdfReader, PdfWriter


def encrypt_pdf_bytes(data: bytes, password: str, allow_printing: bool = True, allow_copying: bool = True) -> bytes:
    """Return ``data`` re-written with AES-256 (PDF 2.0 / R6) protection.

    ``password`` may be empty when only print/copy restrictions are wanted: the
    file then opens without a password but readers enforce the restrictions.
    Outlines, link annotations and named destinations are preserved because the
    whole document root is cloned. Requires ``pycryptodome`` (or ``cryptography``).
    """
    from pypdf._crypt_providers import crypt_provider
    from pypdf.constants import UserAccessPermissions as P
    if crypt_provider[0] == "local_crypt_fallback":
        raise RuntimeError("AES encryption needs the 'pycryptodome' package (pip install pycryptodome).")
    perms = P.all()
    if not allow_printing:
        perms &= ~(P.PRINT | P.PRINT_TO_REPRESENTATION)
    if not allow_copying:
        perms &= ~P.EXTRACT
    reader = PdfReader(io.BytesIO(data))
    writer = PdfWriter(clone_from=reader)
    owner = secrets.token_hex(24)  # random: nobody can lift the restrictions
    writer.encrypt(user_password=password or "", owner_password=owner, algorithm="AES-256",
                   permissions_flag=perms)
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
