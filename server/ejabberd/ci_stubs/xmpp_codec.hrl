%% xmpp_codec.hrl — CI-only stub.
%%
%% Real xmpp_codec.hrl is generated from the xmpp library used by ejabberd.
%% This copy keeps the record names and fields mod_hg_room_events reads, so a
%% wrong field name or a syntax error fails the build. The beam built against
%% this stub is NOT deployed.

-record(jid, {user, server, resource,
              luser, lserver, lresource}).

-record(iq, {id, type, from, to, lang, sub_els}).

-record(message, {id, type, from, to, lang, subject, body, thread, sub_els}).

-record(text, {lang, data}).

-record(xdata_field, {var, type, label, values}).

-record(xdata, {type, title, instructions, fields}).

-record(muc_item, {affiliation, role, nick, jid, reason}).

-record(muc_admin, {items}).

-record(muc_owner, {config, items, destroy}).
