"""AES-256-GCM helpers for bridge session blobs.

Key is provided via HG_BRIDGE_KEY (base64 or hex) in environment.
The module never logs or returns the key.
"""
from __future__ import annotations

import base64
import hashlib
import os
from typing import Tuple

from cryptography.hazmat.primitives.ciphers.aead import AESGCM


class BridgeCryptoError(RuntimeError):
    pass


def _load_key() -> bytes:
    raw = os.environ.get("HG_BRIDGE_KEY", "").strip()
    if not raw:
        raise BridgeCryptoError("HG_BRIDGE_KEY is not configured")
    # Accept hex (64 chars), base64, or raw passphrase (derived via SHA-256).
    if len(raw) == 64:
        try:
            return bytes.fromhex(raw)
        except ValueError:
            pass
    try:
        b = base64.b64decode(raw, validate=False)
        if len(b) == 32:
            return b
    except Exception:
        pass
    # Fallback: derive deterministic 32-byte key from passphrase.
    return hashlib.sha256(raw.encode("utf-8")).digest()


def encrypt_text(plaintext: str) -> Tuple[str, str]:
    """Returns (ciphertext_b64, nonce_b64)."""
    if plaintext is None:
        plaintext = ""
    key = _load_key()
    nonce = os.urandom(12)
    ct = AESGCM(key).encrypt(nonce, plaintext.encode("utf-8"), None)
    return base64.b64encode(ct).decode("ascii"), base64.b64encode(nonce).decode("ascii")


def decrypt_text(ciphertext_b64: str, nonce_b64: str) -> str:
    key = _load_key()
    try:
        ct = base64.b64decode(ciphertext_b64)
        nonce = base64.b64decode(nonce_b64)
        pt = AESGCM(key).decrypt(nonce, ct, None)
        return pt.decode("utf-8")
    except Exception as e:
        raise BridgeCryptoError("decrypt failed") from e
