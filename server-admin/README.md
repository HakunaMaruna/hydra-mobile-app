# Hydra ejabberd Admin — design prototype

Separate prototype on `feature/ejabberd-admin`. **Design only**, ported from `XreyStudioServer`:
`tokens.css`, dark minimalist palette, compact layout, sidebar, header, cards, panels, dense tables, pagination, tabs, modal/form patterns.

Open `index.html`. No backend. No ejabberd API wired.

## Pages in prototype
Dashboard, Users, Channels, Groups, MUC rooms, Sessions, Messages/MAM, Reactions, Offline, Vhosts, ACL, Modules, Logs, Settings.

## Backend next
Require `muc_admin`, `mod_muc`, `mod_muc_admin`, `mod_mam`, `mod_admin_extra`, `mod_http_api`, ACL restricted to admins. Don't expose secrets. Verify ejabberd `mod_http_api` commands before wiring; don't invent API names.

Deploy note (2026-12-15): the API is modular — deploy `api.py` together
with the whole `hg_panel/` package. The systemd service imports
`hg_panel` from its script directory (`/usr/local/bin`) first, so keep
`/usr/local/bin/hg_panel/` and `/opt/haligali-server-admin/hg_panel/`
in sync, then restart `hg-server-admin-api`.

## Shared spaces API

The mobile app stores a local cache and syncs shared spaces through
`/api/me/spaces` (HTTPS Basic auth checked against the Hydra account). Open
spaces are readable at `/api/public/spaces/<slug>` and contain only public
room references. Private links add `?t=<invite-token>`; the server stores only
SHA-256 of that random token. Join, leave, owner deletion, and private-token
rotation are handled by `/api/me/spaces/{join,leave,delete,rotate-token}`.
Join requests (`joinMode=approval`) use `/api/me/spaces/requests/{approve,reject}`,
and private invites use `/api/me/spaces/invites/{create,revoke}`. Moderation
adds `/api/me/spaces/members/{ban,unban}`, a bounded event log (`events`) visible
to owners/admins, and the public catalog at `GET /api/public/spaces?q=...` which
lists only public spaces with `listed=true`.

Deploy note (msc): the `hg-server-admin-api` unit executes
`/usr/local/bin/hg-ejabberd-admin-api.py`, which loads `hg_panel` from
`/opt/haligali-server-admin`. Copy the updated `api.py` to both locations,
place changed modules under `/opt/haligali-server-admin/hg_panel/`, run
`py_compile`, then `systemctl restart hg-server-admin-api`.

Spaces are stored in SQLite (`/var/lib/hg-server-admin/spaces.db`); set
`SPACES_DB` to override it. On first run, data is migrated from the legacy
`spaces.json` (path overridable via `SPACES_FILE`). Space photos live next to
it in `space-photos/`
(JPEG/PNG/WebP, up to 256 KB). Space slugs use the canonical `_space` suffix
(`auto` is stored as and addressed by `auto_space`). Public records deliberately
exclude personal chats and unlisted/private rooms. The Android deep link is
`hydra://my_space/<slug>`; private invites append `?t=<token>`. Deploying the
mobile app alone is not enough: deploy the updated `api.py` and `hg_panel/`
package before shared links, catalog and moderation can work on the live service.
