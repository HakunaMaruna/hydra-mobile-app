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
