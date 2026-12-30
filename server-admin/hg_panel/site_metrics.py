"""Site metrics for hydrachat.online: SEO, performance, security headers."""
import json
import time
import urllib.request
import urllib.parse
import ssl
import socket
import re

SITE_URL = "https://hydrachat.online"

def _fetch_site():
    """Fetch the site and return raw response + timing."""
    import time as _t
    start = _t.time()
    try:
        ctx = ssl.create_default_context()
        req = urllib.request.Request(SITE_URL, headers={
            "User-Agent": "Mozilla/5.0 (compatible; HydraAdminBot/1.0)",
            "Accept": "text/html,application/xhtml+xml",
        })
        with urllib.request.urlopen(req, timeout=15, context=ctx) as resp:
            body = resp.read().decode("utf-8", errors="replace")
            headers = dict(resp.headers)
            code = resp.getcode()
            elapsed = int((_t.time() - start) * 1000)
            return {
                "ok": True,
                "code": code,
                "body": body,
                "headers": headers,
                "elapsed": elapsed,
                "size": len(body.encode("utf-8")),
            }
    except Exception as e:
        elapsed = int((_t.time() - start) * 1000)
        return {
            "ok": False,
            "code": 0,
            "body": "",
            "headers": {},
            "elapsed": elapsed,
            "size": 0,
            "error": str(e),
        }

def _extract_seo(body):
    """Extract SEO metadata from HTML."""
    seo = {}
    # Title
    m = re.search(r"<title[^>]*>(.*?)</title>", body, re.I | re.S)
    seo["title"] = m.group(1).strip() if m else None
    # Meta description
    m = re.search(r'<meta[^>]*name=["\']description["\'][^>]*content=["\'](.*?)["\']', body, re.I)
    if not m:
        m = re.search(r'<meta[^>]*content=["\'](.*?)["\'][^>]*name=["\']description["\']', body, re.I)
    seo["description"] = m.group(1).strip() if m else None
    # Meta keywords
    m = re.search(r'<meta[^>]*name=["\']keywords["\'][^>]*content=["\'](.*?)["\']', body, re.I)
    if not m:
        m = re.search(r'<meta[^>]*content=["\'](.*?)["\'][^>]*name=["\']keywords["\']', body, re.I)
    seo["keywords"] = m.group(1).strip() if m else None
    # Canonical
    m = re.search(r'<link[^>]*rel=["\']canonical["\'][^>]*href=["\'](.*?)["\']', body, re.I)
    seo["canonical"] = m.group(1).strip() if m else None
    # OG Title
    m = re.search(r'<meta[^>]*property=["\']og:title["\'][^>]*content=["\'](.*?)["\']', body, re.I)
    seo["ogTitle"] = m.group(1).strip() if m else None
    # OG Description
    m = re.search(r'<meta[^>]*property=["\']og:description["\'][^>]*content=["\'](.*?)["\']', body, re.I)
    seo["ogDescription"] = m.group(1).strip() if m else None
    # OG Image
    m = re.search(r'<meta[^>]*property=["\']og:image["\'][^>]*content=["\'](.*?)["\']', body, re.I)
    seo["ogImage"] = m.group(1).strip() if m else None
    # Robots
    m = re.search(r'<meta[^>]*name=["\']robots["\'][^>]*content=["\'](.*?)["\']', body, re.I)
    seo["robots"] = m.group(1).strip() if m else None
    # Lang
    m = re.search(r'<html[^>]*lang=["\'](.*?)["\']', body, re.I)
    seo["lang"] = m.group(1).strip() if m else None
    return seo

def _check_ssl():
    """Check SSL certificate."""
    try:
        ctx = ssl.create_default_context()
        with socket.create_connection(("hydrachat.online", 443), timeout=10) as sock:
            with ctx.wrap_socket(sock, server_hostname="hydrachat.online") as ssock:
                cert = ssock.getpeercert()
                return {
                    "valid": True,
                    "issuer": dict(x[0] for x in cert.get("issuer", [])),
                    "subject": dict(x[0] for x in cert.get("subject", [])),
                    "expires": cert.get("notAfter"),
                }
    except Exception as e:
        return {"valid": False, "error": str(e)}

def _check_dns():
    """Check DNS resolution."""
    try:
        ips = socket.gethostbyname_ex("hydrachat.online")[2]
        return {"ok": True, "ips": ips}
    except Exception as e:
        return {"ok": False, "error": str(e)}

def site_metrics():
    """Collect all site metrics."""
    data = _fetch_site()
    seo = _extract_seo(data.get("body", "")) if data.get("ok") else {}
    ssl_info = _check_ssl()
    dns_info = _check_dns()
    headers = data.get("headers", {})

    return {
        "url": SITE_URL,
        "timestamp": int(time.time() * 1000),
        "seo": seo,
        "performance": {
            "responseTime": data.get("elapsed", 0),
            "pageSize": round(data.get("size", 0) / 1024, 1) if data.get("size") else 0,
        },
        "status": {
            "code": data.get("code", 0),
            "ssl": "Валидный" if ssl_info.get("valid") else "Ошибка: " + ssl_info.get("error", ""),
            "dns": "OK: " + ", ".join(dns_info.get("ips", [])) if dns_info.get("ok") else "Ошибка",
            "hsts": headers.get("Strict-Transport-Security", "—"),
            "xFrameOptions": headers.get("X-Frame-Options", "—"),
            "csp": headers.get("Content-Security-Policy", "—")[:100] if headers.get("Content-Security-Policy") else "—",
            "xContentType": headers.get("X-Content-Type-Options", "—"),
        },
        "ssl": ssl_info,
        "error": data.get("error"),
    }
