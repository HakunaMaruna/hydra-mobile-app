# Hydra Email Gateway

XEP-0114 external component bridging email <-> Hydra XMPP.

## Components
- `gateway_service.py` — long-lived service: holds the XMPP component connection and the HTTP API for inbound email.
- `inbound_pipe.py` — Postfix pipe entrypoint (reads raw email from stdin, POSTs to gateway, spools on failure).
- `escape.py` — XEP-0106 JID escaping (`\40` etc.).
- `store.py` — SQLite store for inbound deduplication (30 days) and per-user/peer email threads.

## Behavior
- Inbound: mail to `<user>@hydrachat.online` is delivered by Postfix to Dovecot LMTP and to the gateway. The gateway
  skips senders on `hydrachat.online` / internal domains, dedupes by Message-ID, records the thread
  (`Subject`, `In-Reply-To`, `References`), sends the text to the Hydra user from peer
  `<escaped-external-email>@email.localhost`, and encrypts each attachment (AES-256-GCM, IV(12)+ciphertext,
  random 256-bit key) before uploading it to Hydra media. The chat receives an `HGMEDIA1:{...}` descriptor
  with `url`, `key`, `mime`, `name`, `kind` — the same format the Android client uses.
- Outbound: XMPP messages to a peer on `email.localhost` are sent as email from `<user>@hydrachat.online`
  through local Postfix. `Subject`/`In-Reply-To`/`References` are restored from the thread store
  (falling back to the last thread for that user+peer/subject). `HGMEDIA1` single attachments and albums
  (`items`) are downloaded from allowlisted Hydra media hosts, decrypted, and attached to the email.
  Attachments are capped at 10 MB (`HG_EMAIL_MAX_ATTACHMENT`); media URLs must be under `/files/` on an
  allowlisted host.
- Logger output never includes message bodies, keys, or passwords.

## Environment
See `gateway.env.example` (deployed as `/etc/hydra-email-gateway/config`, mode 600).

## Deployment (msc)
Files live in `/opt/hydra-email-gateway`; systemd unit `hydra-email-gateway.service` reads
`/etc/hydra-email-gateway/config`. Ensure `/var/lib/hydra-email-gateway` (mode 700) and
`/var/spool/hydra-email` (vmail:vmail) exist.

ejabberd: `ejabberd_service` listener on port 5347, host `email.localhost`, shared secret in config.

Postfix:
- `transport_maps = hash:/etc/postfix/transport_hydra` (`gateway@localhost -> hydra-email` pipe)
- `recipient_bcc_maps = regexp:/etc/postfix/recipient_bcc_hydra` (copy all `@hydrachat.online` mail to `gateway@localhost`)
- `master.cf`: `hydra-email unix - n n - - pipe flags=R user=vmail argv=/opt/hydra-email-gateway/inbound_pipe.py`

Dovecot app passwords use a second passdb in `/etc/dovecot/local.conf`:
```
passdb {
  driver = passwd-file
  args = scheme=SHA512-CRYPT username_format=%u /etc/dovecot/app-users
}
```
`/etc/dovecot/app-users` is managed by `hg_panel.mail_admin` and is mode 640 root:dovecot.

Server-admin: `register_public` creates the mailbox with the same password; password change/reset syncs the
mailbox password; mailbox/account deletion removes the mailbox, maildir and app password. Account security API:
`GET/POST /api/me/security/app-password`, `POST /api/me/security/app-password/revoke` (the generated password is
shown once; only a SHA512-CRYPT hash is stored).

## Email authentication (DNS on spaceweb.ru)

DKIM is signed on `msc` with OpenDKIM (selector `hydra`, key `/etc/dkimkeys/hydra.private`, socket
`/var/spool/postfix/opendkim/opendkim.sock`, Postfix milter configured). Publish this TXT record:

- Name: `hydra._domainkey.hydrachat.online`
- Value:
```
v=DKIM1; h=sha256; k=rsa; p=MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA6rQCaKBbN2JUZvgzP/yvLnywHu4gaWYQg+LrCHYk4qvbxlqN0VjJVvyLgbGXOH7DKMSzZzBNqpOSMsKVJDXNftsC2whHaHT2peDXOUpMVyQxmiDdlY/l0Au5WGwe4nKPGHwUDESXPB7eIymXAc3AZlh4RQGq42Z2tukUwbMueP4DUz9ZknMVsZ8EGCKEzSbJeaj1D9jLTlvAEpWEEf4xy+htbVoZUeZGLSQ+/f4H4PiggtnpbFB8hvPxI4fVEnHDJV24Nqb8SU51U7Gq7LwuTaaT3BtMBKQjbdf4BXN1F16VFT40DjuaG+qvDnyxhAqEa35Gm2vq+6f+Ek9tNTjy3wIDAQAB
```

SPF: currently there are **two** conflicting TXT records on `hydrachat.online`
(`v=spf1 a:mail.hydrachat.online ip4:213.171.30.186 ~all` and
`v=spf1 include:_spf.spaceweb.ru ~all`), which causes a PermError. Replace both with one record:
```
v=spf1 a:mail.hydrachat.online ip4:213.171.30.186 include:_spf.spaceweb.ru ~all
```
DMARC already exists: `v=DMARC1; p=quarantine; rua=mailto:postmaster@hydrachat.online`.
After changing DNS, re-test outbound delivery to an external mailbox.
