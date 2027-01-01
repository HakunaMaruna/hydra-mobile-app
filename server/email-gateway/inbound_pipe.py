#!/usr/bin/env python3
"""Postfix pipe entrypoint: reads raw email from stdin, POSTs to gateway service."""
import os
import sys
import urllib.request

HTTP_URL = os.environ.get("HG_EMAIL_HTTP_URL", "http://127.0.0.1:8795/inbound")


def main():
    data = sys.stdin.buffer.read()
    if not data:
        return
    req = urllib.request.Request(HTTP_URL, data=data, method="POST")
    req.add_header("Content-Type", "application/octet-stream")
    try:
        with urllib.request.urlopen(req, timeout=120):
            pass
    except Exception as e:
        # Fallback: write to a spool file for retry.
        spool = os.environ.get("HG_EMAIL_SPOOL", "/var/spool/hydra-email")
        os.makedirs(spool, exist_ok=True)
        import time
        path = os.path.join(spool, "msg-%d.eml" % int(time.time() * 1000))
        with open(path, "wb") as f:
            f.write(data)
        print("spool", path, e, flush=True)


if __name__ == "__main__":
    main()
