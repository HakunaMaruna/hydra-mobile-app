# Hydra ejabberd Admin — design prototype

Separate prototype on `feature/ejabberd-admin`. **Design only**, ported from `XreyStudioServer`:
`tokens.css`, dark minimalist palette, compact layout, sidebar, header, cards, panels, dense tables, pagination, tabs, modal/form patterns.

Open `index.html`. No backend. No ejabberd API wired.

## Pages in prototype
Dashboard, Users, Channels, Groups, MUC rooms, Sessions, Messages/MAM, Reactions, Offline, Vhosts, ACL, Modules, Logs, Settings.

## Backend next
Require `muc_admin`, `mod_muc`, `mod_muc_admin`, `mod_mam`, `mod_admin_extra`, `mod_http_api`, ACL restricted to admins. Don't expose secrets. Verify ejabberd `mod_http_api` commands before wiring; don't invent API names.
