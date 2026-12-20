# Deploy Hydra ejabberd admin panel at xmpp.h2onetwork.pro

Separate from chat. **Do not change** Hydra `XmppDefaults`, XMPP domain,
server, upload URL, ejabberd chat config. Panel domain only.

DNS: `xmpp.h2onetwork.pro` `A` → ejabberd server IP; optional `AAAA`; `CAA`.
Ports `80`,`443`. Caddy obtains/renews TLS. `Caddyfile` `/srv`. Source
`/opt/haligali-server-admin`.

```sh
mkdir -p /opt/haligali-server-admin
cp -a server-admin/. /opt/haligali-server-admin/
docker volume create hg_caddy_data
docker volume create hg_caddy_config
docker run -d --name hg-server-admin --restart unless-stopped \
  -p 80:80 -p 443:443 \
  -v /opt/haligali-server-admin:/srv:ro \
  -v /opt/haligali-server-admin/Caddyfile:/etc/caddy/Caddyfile:ro \
  -v hg_caddy_data:/data -v hg_caddy_config:/config caddy:2
```

Update `cp -a server-admin/. ...`; Caddy serves static; `docker restart`; 
`docker logs`. 

Security: this is a **design prototype**. Before connecting ejabberd API require
server-side admin auth (`basic_auth`, OIDC, trusted proxy), CSRF, rate limits,
RBAC, audit logs, secrets outside repo, backups, renewal checks. 
