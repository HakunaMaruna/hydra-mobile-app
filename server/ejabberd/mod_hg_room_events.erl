%% mod_hg_room_events.erl
%%
%% Ejabberd module: real-time room events for Hydra clients.
%%
%% When a MUC room is destroyed, banned, or settings changed, this module
%% sends an XMPP "headline" message with a JSON body to every affiliated
%% participant of that room only (never to all server users).
%%
%% Example payloads:
%%   {"op":"destroy","jid":"name@conference.localhost","ts":1797786372055}
%%   {"op":"ban","jid":"name@conference.localhost","by":"moderator@localhost","ts":...}
%%
%% Enable in ejabberd.yml:
%%   modules:
%%     mod_hg_room_events: {}
%%
%% The .beam must be placed in the ejabberd ebin directory. Reload ejabberd
%% after adding it.

-module(mod_hg_room_events).
-behaviour(gen_mod).

-export([start/2, stop/1, mod_options/1, mod_doc/0, depends/2,
         on_room_destroyed/3,
         on_room_set_affiliation/5]).

-include("mod_muc.hrl").
-include("xmpp_codec.hrl").

-define(HOOK_SEQ, 50).

start(_Host, _Opts) ->
    ejabberd_hooks:add(muc_room_destroyed, _Host, ?MODULE, on_room_destroyed, ?HOOK_SEQ),
    ejabberd_hooks:add(muc_room_set_affiliation, _Host, ?MODULE, on_room_set_affiliation, ?HOOK_SEQ),
    ok.

stop(_Host) ->
    ejabberd_hooks:delete(muc_room_destroyed, _Host, ?MODULE, on_room_destroyed, ?HOOK_SEQ),
    ejabberd_hooks:delete(muc_room_set_affiliation, _Host, ?MODULE, on_room_set_affiliation, ?HOOK_SEQ),
    ok.

mod_options(_Host) -> [].
mod_doc() -> #{}.
depends(_Host, _Opts) -> [].

%% muc_room_destroyed hook: RoomName, Server, Reason
on_room_destroyed(RoomName, Server, _Reason) ->
    RoomJid = list_to_binary(RoomName ++ "@" ++ Server),
    Event = list_to_binary(iolist_to_binary([
        <<"{\"op\":\"destroy\",\"jid\":\"">>,
        RoomJid,
        <<"\",\"ts\":">>,
        integer_to_binary(erlang:system_time(millisecond)),
        <<"}">>
    ])),
    Members = room_members(RoomName, Server),
    send_event(Members, Event),
    ok.

%% muc_room_set_affiliation hook: RoomName, Server, Nick, Jid, Affiliation
on_room_set_affiliation(RoomName, Server, _Nick, Jid, Affiliation) ->
    case Affiliation of
        outcast ->
            RoomJid = list_to_binary(RoomName ++ "@" ++ Server),
            Event = list_to_binary(iolist_to_binary([
                <<"{\"op\":\"ban\",\"jid\":\"">>,
                RoomJid,
                <<"\",\"by\":\"">>,
                list_to_binary(Jid),
                <<"\",\"ts\":">>,
                integer_to_binary(erlang:system_time(millisecond)),
                <<"}">>
            ])),
            send_event([{list_to_binary(Jid), Server}], Event);
        _ ->
            ok
    end.

%% Get JIDs of all users currently affiliated with the room.
room_members(RoomName, Server) ->
    case ets:info(muc_online_users) of
        undefined ->
            [];
        _ ->
            [ list_to_binary(User ++ "@" ++ Host)
              || #muc_online_users{us = {User, Host}, room = Room, host = Host} <-
                     ets:tab2list(muc_online_users),
                 Room =:= RoomName,
                 Host =:= Server ]
    end.

%% Send a headline XMPP message to each recipient.
send_event(Recipients, Payload) ->
    lists:foreach(fun({User, Server}) ->
        Packet = #message{
            type = headline,
            from = {<<"server">>, Server, <<"events">>},
            to = {User, Server, <<>>},
            body = [#text{data = Payload}]
        },
        ejabberd_sm:route(Packet, {User, Server})
    end, Recipients),
    ok.
