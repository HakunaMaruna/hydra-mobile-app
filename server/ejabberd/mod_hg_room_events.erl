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
%% Batched delivery: a moderation sweep (one ban per member, a room purge)
%% used to produce one stanza per event per recipient, which a phone on a
%% slow link saw as a burst of mostly identical messages. Events are now
%% buffered for ?FLUSH_MS and delivered as one body per recipient, and an
%% identical {Op, RoomJid} for the same recipient is dropped within
%% ?DEDUPE_MS. A buffer that ends up holding a single event is still sent in
%% the legacy flat shape, so a client that predates batching keeps working.
%%
%% JSON construction and grouping live in hg_room_events_json, which carries
%% no ejabberd dependency and is unit-tested by the CI build.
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

%% Buffered events waiting for the next flush: {{To, Op, RoomJid}, EventJson}.
-define(BUFFER, hg_room_events_buffer).
%% Last time an {Op, RoomJid} was queued for a recipient: {Key, TsMs}.
-define(SEEN, hg_room_events_seen).

%% How long events may sit in the buffer before they are delivered.
-define(FLUSH_MS, 1000).
%% How long the same {Op, RoomJid} is suppressed for one recipient.
-define(DEDUPE_MS, 30000).

start(_Host, _Opts) ->
    ejabberd_hooks:add(muc_room_destroyed, _Host, ?MODULE, on_room_destroyed, ?HOOK_SEQ),
    ejabberd_hooks:add(muc_room_set_affiliation, _Host, ?MODULE, on_room_set_affiliation, ?HOOK_SEQ),
    ensure_table(?BUFFER, set),
    ensure_table(?SEEN, set),
    start_flusher(),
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
    Ts = erlang:system_time(millisecond),
    Event = hg_room_events_json:single_event(destroy, RoomJid, Ts),
    enqueue(room_members(RoomName, Server), {destroy, RoomJid}, Event),
    ok.

%% muc_room_set_affiliation hook: RoomName, Server, Nick, Jid, Affiliation
on_room_set_affiliation(RoomName, Server, _Nick, Jid, Affiliation) ->
    case Affiliation of
        outcast ->
            RoomJid = list_to_binary(RoomName ++ "@" ++ Server),
            Ts = erlang:system_time(millisecond),
            Event = list_to_binary(iolist_to_binary([
                <<"{\"op\":\"ban\",\"jid\":\"">>,
                hg_room_events_json:json_escape(RoomJid),
                <<"\",\"by\":\"">>,
                hg_room_events_json:json_escape(list_to_binary(Jid)),
                <<"\",\"ts\":">>,
                integer_to_binary(Ts),
                <<"}">>
            ])),
            enqueue([{list_to_binary(Jid), Server}], {ban, RoomJid}, Event);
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
              || #muc_online_users{us = {User, Host}, room = Room,
                                   host = RoomHost} <-
                     ets:tab2list(muc_online_users),
                 Room =:= RoomName,
                 RoomHost =:= Server ]
    end.

%% ---------------------------------------------------------------------------
%% Buffering
%% ---------------------------------------------------------------------------

ensure_table(Name, Type) ->
    case ets:info(Name) of
        undefined ->
            try ets:new(Name, [named_table, public, Type,
                               {read_concurrency, true}, {write_concurrency, true}])
            catch error:badarg -> ok
            end;
        _ ->
            ok
    end.

%% Queue one event for each recipient, skipping the ones that already got the
%% same {Op, RoomJid} recently. Public and never raising: this runs from
%% ejabberd hooks, where an exception would abort the moderation action.
enqueue(Recipients, OpKey, Event) ->
    Now = erlang:system_time(millisecond),
    lists:foreach(
        fun(To) ->
            Key = {To, OpKey},
            case ets:lookup(?SEEN, Key) of
                [{_, Last}] when Now - Last < ?DEDUPE_MS ->
                    ok;
                _ ->
                    ets:insert(?SEEN, {Key, Now}),
                    ets:insert(?BUFFER, {{To, OpKey}, Event})
            end
        end, Recipients),
    ok.

start_flusher() ->
    case whereis(?MODULE) of
        undefined ->
            try register(?MODULE, spawn(fun flush_loop/0))
            catch error:badarg -> ok
            end;
        _ ->
            ok
    end.

flush_loop() ->
    receive
    after ?FLUSH_MS -> ok
    end,
    try flush()
    catch Class:Reason:Stack ->
        logger:warning("mod_hg_room_events flush failed: ~p:~p ~p",
                       [Class, Reason, Stack])
    end,
    flush_loop().

%% Group the buffered events per recipient and deliver one body each.
flush() ->
    Entries = [{To, Event} || {{To, _OpKey}, Event} <- ets:tab2list(?BUFFER)],
    case Entries of
        [] ->
            ok;
        _ ->
            Grouped = hg_room_events_json:group(Entries),
            lists:foreach(
                fun({To, Events}) -> deliver(To, Events) end, Grouped),
            [ets:delete(?BUFFER, Key) || {Key, _Event} <- ets:tab2list(?BUFFER)]
    end,
    prune_seen(erlang:system_time(millisecond)).

%% Drop dedupe markers that can no longer suppress anything.
prune_seen(Now) ->
    [ets:delete(?SEEN, Key)
     || {Key, Ts} <- ets:tab2list(?SEEN), Now - Ts >= ?DEDUPE_MS],
    ok.

%% Send one headline message to one recipient.
deliver({User, Server}, Events) ->
    Payload = hg_room_events_json:build_payload(Events),
    Packet = #message{
        type = headline,
        from = {<<"server">>, Server, <<"events">>},
        to = {User, Server, <<>>},
        body = [#text{data = Payload}]
    },
    try
        ejabberd_sm:route(Packet, {User, Server})
    catch Class:Reason ->
        %% A vanished session must not stop the rest of the batch.
        logger:warning("mod_hg_room_events: route to ~p failed: ~p:~p",
                      [{User, Server}, Class, Reason]),
        ok
    end.
