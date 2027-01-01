"""XEP-0106 JID escaping helpers for email addresses."""

import re

# Characters that need escaping in a JID node (XEP-0106).
_ESCAPE_MAP = {
    " ": r"\20",
    '"': r"\22",
    "&": r"\26",
    "'": r"\27",
    "/": r"\2f",
    ":": r"\3a",
    "<": r"\3c",
    ">": r"\3e",
    "@": r"\40",
    "\\": r"\5c",
}


def escape_email(email):
    """Escape an email address into a JID node (XEP-0106)."""
    email = (email or "").strip().lower()
    out = []
    for ch in email:
        out.append(_ESCAPE_MAP.get(ch, ch))
    return "".join(out)


def unescape_node(node):
    """Unescape a JID node back to the original string."""
    # Process escape sequences \XX
    def repl(m):
        code = m.group(1)
        try:
            return chr(int(code, 16))
        except ValueError:
            return m.group(0)
    # XEP-0106 uses backslash + two hex digits
    return re.sub(r"\\([0-9a-fA-F]{2})", repl, node or "")


def email_to_jid(email, component_domain):
    return escape_email(email) + "@" + component_domain


def jid_to_email(jid):
    """Extract email from a component JID (node@component)."""
    if not jid:
        return ""
    node = str(jid).split("@", 1)[0]
    return unescape_node(node)
