%% mod_hg_room_events.erl
%%
%% Ejabberd module: real-time room events for Hydra clients.
%%
%% When a MUC room is destroyed, a member joins or leaves, or settings change,
%% this module sends an XMPP "headline" message with a JSON body to every
%% participant of that room only (never to all server users).
%%
%% Example payloads:
%%   {"op":"destroy","jid":"name@conference.localhost","ts":1797786372055}
%%   {"op":"member_joined","jid":"name@conference.localhost","by":"alice@localhost","count":42,"ts":...}
%%   {"op":"member_left","jid":"name@conference.localhost","by":"alice@localhost","count":41,"ts":...}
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
%% Hooks (mod_muc_room): join_room/4, leave_room/4 and room_destroyed.
%% room_destroyed takes LServer, Room, Host on 23.10-24.04 and adds Persistent
%% on 24.10 and newer, so the arity is chosen from the running ejabberd
%% version in start/2. The legacy names muc_room_destroyed/3 and
%% muc_room_set_affiliation/5 are registered too: they fire on older builds
%% that kept them. A registered hook that this build never runs is harmless.
%%
%% No ejabberd release fires a hook when a room config or an affiliation
%% changes. op=settings and op=role_changed are therefore taken from the
%% muc_process_iq hook: the IQ addressed to the room is inspected before the
%% room applies it, the sender is checked against the room affiliation, and
%% the change is enqueued for the room members. The event may therefore
%% arrive a moment before the room confirms the change; the client applies
%% both ops idempotently by ts.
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
         on_room_set_affiliation/5,
         on_destroyed_room/3,
         on_destroyed_room4/4,
         on_muc_process_iq/2,
         on_room_joined/4,
         on_room_left/4]).

-include("mod_muc.hrl").
-include("xmpp_codec.hrl").
-include("jid.hrl").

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
    case destroy_arity() of
        4 -> ejabberd_hooks:add(room_destroyed, _Host, ?MODULE, on_destroyed_room4, ?HOOK_SEQ);
        _ -> ejabberd_hooks:add(room_destroyed, _Host, ?MODULE, on_destroyed_room, ?HOOK_SEQ)
    end,
    ejabberd_hooks:add(muc_process_iq, _Host, ?MODULE, on_muc_process_iq, ?HOOK_SEQ),
    ejabberd_hooks:add(join_room, _Host, ?MODULE, on_room_joined, ?HOOK_SEQ),
    ejabberd_hooks:add(leave_room, _Host, ?MODULE, on_room_left, ?HOOK_SEQ),
    ensure_table(?BUFFER, set),
    ensure_table(?SEEN, set),
    start_flusher(),
    ok.

stop(_Host) ->
    ejabberd_hooks:delete(muc_room_destroyed, _Host, ?MODULE, on_room_destroyed, ?HOOK_SEQ),
    ejabberd_hooks:delete(muc_room_set_affiliation, _Host, ?MODULE, on_room_set_affiliation, ?HOOK_SEQ),
    ejabberd_hooks:delete(room_destroyed, _Host, ?MODULE, on_destroyed_room, ?HOOK_SEQ),
    ejabberd_hooks:delete(room_destroyed, _Host, ?MODULE, on_destroyed_room4, ?HOOK_SEQ),
    ejabberd_hooks:delete(muc_process_iq, _Host, ?MODULE, on_muc_process_iq, ?HOOK_SEQ),
    ejabberd_hooks:delete(join_room, _Host, ?MODULE, on_room_joined, ?HOOK_SEQ),
    ejabberd_hooks:delete(leave_room, _Host, ?MODULE, on_room_left, ?HOOK_SEQ),
    ok.

mod_options(_Host) -> [].
mod_doc() -> #{}.
depends(_Host, _Opts) -> [].

%% ---------------------------------------------------------------------------
%% Hooks
%% ---------------------------------------------------------------------------

%% Legacy muc_room_destroyed hook: RoomName, Server, Reason
on_room_destroyed(RoomName, Server, _Reason) ->
    try
        RoomJid = room_jid(RoomName, Server),
        Ts = erlang:system_time(millisecond),
        Members = room_members(RoomName, Server),
        Event = hg_room_events_json:single_event(destroy, RoomJid, Ts),
        enqueue(Members, {destroy, RoomJid}, Event),
        log_event(destroy, RoomJid, length(Members), Ts),
        ok
    catch Class:Reason ->
        logger:warning("mod_hg_room_events destroy failed: ~p:~p", [Class, Reason]),
        ok
    end.

%% room_destroyed hook before 24.10: LServer, Room, Host (MUC service)
on_destroyed_room(_LServer, RoomName, Server) ->
    on_room_destroyed(RoomName, Server, destroyed).

%% room_destroyed hook on 24.10 and newer: LServer, Room, Host, Persistent.
%% The destructions that matter here are the explicit ones either way.
on_destroyed_room4(_LServer, RoomName, Server, _Persistent) ->
    on_room_destroyed(RoomName, Server, destroyed).

%% ---------------------------------------------------------------------------
%% Room IQ inspection (settings, role changes)
%% ---------------------------------------------------------------------------

%% muc_process_iq runs for every IQ addressed to a room, with the decoded IQ
%% and the room state. The IQ is returned unchanged: this module only reads
%% it. Any failure here must not affect the room, so it is caught.
on_muc_process_iq(#iq{type = set, sub_els = SubEls} = IQ, StateData) ->
    try
        room_iq_event(SubEls, IQ, StateData)
    catch Class:Reason ->
        logger:warning("mod_hg_room_events iq hook failed: ~p:~p", [Class, Reason]),
        ok
    end,
    IQ;
on_muc_process_iq(IQ, _StateData) ->
    IQ.

room_iq_event(SubEls, IQ, StateData) ->
    To = IQ#iq.to,
    From = IQ#iq.from,
    case {To, From} of
        {#jid{luser = RoomName, lserver = Server}, #jid{}} when RoomName =/= <<>> ->
            RoomJid = room_jid(RoomName, Server),
            Members = room_members(RoomName, Server),
            Ts = erlang:system_time(millisecond),
            case SubEls of
                [#muc_owner{config = #xdata{type = submit, fields = Fields}}] ->
                    case room_affiliation(From, StateData) of
                        owner -> emit_settings(RoomJid, Members, Fields, From, Ts);
                        _ -> ok
                    end;
                %% A destroy removes every occupant, and the room_destroyed
                %% hook runs after that, with an empty recipient list. Emit
                %% here, while the members are still known; the later hook
                %% event is dropped by the dedupe key {destroy, RoomJid}.
                [#muc_owner{destroy = #muc_destroy{}}] ->
                    case room_affiliation(From, StateData) of
                        owner -> emit_destroy(RoomJid, Members, From, Ts);
                        _ -> ok
                    end;
                [#muc_admin{items = Items}] ->
                    case room_affiliation(From, StateData) of
                        owner -> emit_items(RoomJid, Members, Items, From, StateData, Ts);
                        admin -> emit_items(RoomJid, Members, Items, From, StateData, Ts);
                        _ -> ok
                    end;
                _ ->
                    ok
            end;
        _ ->
            ok
    end.

room_affiliation(From, StateData) ->
    try mod_muc_room:get_affiliation(From, StateData)
    catch _:_ -> none
    end.

%% A config submit carries the whole form, so the title and the description
%% are reported on every save. Applying the same value twice is harmless on
%% the client, and the buffer drops an identical event for 30 seconds.
emit_destroy(RoomJid, Members, ByJid, Ts) ->
    By = to_bin(jid:encode(jid:remove_resource(ByJid))),
    Event = hg_room_events_json:event(destroy, RoomJid, Ts, [{by, By}]),
    enqueue(Members, {destroy, RoomJid}, Event),
    log_event(destroy, RoomJid, length(Members), Ts, By).

emit_settings(RoomJid, Members, Fields, ByJid, Ts) ->
    By = to_bin(jid:encode(jid:remove_resource(ByJid))),
    Changed = lists:append([settings_change(Var, first_value(Vals))
                            || #xdata_field{var = Var, values = Vals} <- Fields]),
    case Changed of
        [] ->
            ok;
        _ ->
            Event = hg_room_events_json:settings_event(RoomJid, Ts, Changed),
            enqueue(Members, {settings, RoomJid, Changed}, Event),
            log_event(settings, RoomJid, length(Members), Ts, By)
    end.

first_value([V | _]) -> V;
first_value(_) -> <<>>.

settings_change(<<"muc#roomconfig_roomname">>, Value) -> [{<<"title">>, Value}];
settings_change(<<"roomname">>, Value) -> [{<<"title">>, Value}];
settings_change(<<"muc#roomconfig_roomdesc">>, Value) -> [{<<"description">>, Value}];
settings_change(<<"roomdesc">>, Value) -> [{<<"description">>, Value}];
settings_change(_Var, _Value) -> [].

%% muc#admin set carries one item per user whose affiliation changes.
emit_items(RoomJid, Members, Items, From, StateData, Ts) ->
    By = to_bin(jid:encode(From)),
    lists:foreach(
        fun(#muc_item{jid = #jid{} = Target, affiliation = Aff}) when Aff =/= undefined ->
                TargetBare = to_bin(jid:encode(jid:remove_resource(Target))),
                AffBin = to_bin(Aff),
                case room_affiliation(Target, StateData) =:= Aff of
                    true ->
                        ok;
                    false ->
                        emit_role(RoomJid, Members, TargetBare, AffBin, By, Ts),
                        case Aff of
                            outcast ->
                                Ban = hg_room_events_json:event(ban, RoomJid, Ts,
                                                                [{by, By}]),
                                enqueue([TargetBare], {ban, RoomJid}, Ban),
                                log_event(ban, RoomJid, 1, Ts, By);
                            _ ->
                                ok
                        end
                end;
           (_) ->
                ok
        end, Items).

emit_role(RoomJid, Members, Target, AffBin, By, Ts) ->
    Role = string:uppercase(AffBin),
    Event = hg_room_events_json:role_event(RoomJid, Ts, Target, AffBin, Role, By),
    enqueue(lists:usort([Target | Members]), {role_changed, RoomJid, Target, AffBin}, Event),
    log_event(role_changed, RoomJid, length(Members), Ts, By).

%% room_destroyed gained a fourth argument (Persistent) in ejabberd 24.10.
destroy_arity() ->
    Vsn = case catch application:get_key(ejabberd, vsn) of
              {ok, V} -> to_bin(V);
              _ -> <<>>
          end,
    case re:run(Vsn, "([0-9]+)\\.([0-9]+)", [{capture, all_but_first, binary}]) of
        {match, [Major, Minor]} ->
            case {binary_to_integer(Major), binary_to_integer(Minor)} of
                {Maj, Min} when Maj > 24; Maj =:= 24, Min >= 10 -> 4;
                _ -> 3
            end;
        _ ->
            %% Unknown build: 26.x is the production target, use its arity.
            4
    end.

%% Legacy muc_room_set_affiliation hook: RoomName, Server, Nick, Jid, Affiliation
on_room_set_affiliation(RoomName, Server, _Nick, Jid, Affiliation) ->
    try
        case Affiliation of
            outcast ->
                RoomJid = room_jid(RoomName, Server),
                Ts = erlang:system_time(millisecond),
                By = to_bin(Jid),
                Event = hg_room_events_json:event(<<"ban">>, RoomJid, Ts,
                                                  [{<<"by">>, By}]),
                enqueue([By], {ban, RoomJid}, Event),
                log_event(ban, RoomJid, 1, Ts, By),
                ok;
            _ ->
                ok
        end
    catch Class:Reason ->
        logger:warning("mod_hg_room_events ban failed: ~p:~p", [Class, Reason]),
        ok
    end.

%% join_room hook: ServerHost, Room, Host, JID. Runs before the user is added
%% to muc_online_users, so the new member is added to the recipient list.
on_room_joined(_ServerHost, RoomName, Server, Jid) ->
    send_membership(member_joined, RoomName, Server, Jid, 1).

%% leave_room hook: ServerHost, Room, Host, JID. Runs before the user is
%% removed from muc_online_users, so the old count includes them.
on_room_left(_ServerHost, RoomName, Server, Jid) ->
    send_membership(member_left, RoomName, Server, Jid, 0).

send_membership(Op, RoomName, Server, Jid, Delta) ->
    try
        RoomJid = room_jid(RoomName, Server),
        Ts = erlang:system_time(millisecond),
        %% The hook passes the full JID with the session resource; recipients
        %% and the "by" field use the bare address.
        Bare = to_bin(jid:encode(jid:remove_resource(Jid))),
        Members = room_members(RoomName, Server),
        Count = length(lists:usort([Bare | Members])) + Delta,
        Event = hg_room_events_json:event(atom_to_binary(Op, utf8), RoomJid, Ts,
                                          [{<<"by">>, Bare},
                                           {<<"count">>, Count}]),
        enqueue(lists:usort([Bare | Members]), {Op, RoomJid}, Event),
        log_event(Op, RoomJid, Count, Ts, Bare),
        ok
    catch Class:Reason ->
        logger:warning("mod_hg_room_events ~p failed: ~p:~p", [Op, Class, Reason]),
        ok
    end.

%% ---------------------------------------------------------------------------
%% Recipients
%% ---------------------------------------------------------------------------

%% Bare JIDs (binaries) of every user currently online in the room.
room_members(RoomName, Server) ->
    RoomB = to_bin(RoomName),
    HostB = to_bin(Server),
    try ets:tab2list(muc_online_users) of
        Rows ->
            [jid_bin(User, Host)
             || #muc_online_users{us = {User, Host}, room = Room, host = RoomHost} <- Rows,
                to_bin(Room) =:= RoomB,
                to_bin(RoomHost) =:= HostB]
    catch _:_ ->
        []
    end.

room_jid(RoomName, Server) ->
    <<(to_bin(RoomName))/binary, "@", (to_bin(Server))/binary>>.

jid_bin(User, Host) ->
    <<(to_bin(User))/binary, "@", (to_bin(Host))/binary>>.

to_bin(V) when is_binary(V) -> V;
to_bin(V) when is_atom(V) -> atom_to_binary(V, utf8);
to_bin(V) when is_list(V) -> list_to_binary(V);
to_bin(#jid{} = V) -> jid:encode(V).

%% 4.1.5 / 9.1.3: every outgoing event leaves a log line for debugging.
log_event(Op, RoomJid, Count, Ts) ->
    logger:info("mod_hg_room_events op=~p room=~ts recipients=~p ts=~p",
                [Op, RoomJid, Count, Ts]).

log_event(Op, RoomJid, Count, Ts, By) ->
    logger:info("mod_hg_room_events op=~p room=~ts recipients=~p ts=~p by=~ts",
                [Op, RoomJid, Count, Ts, By]).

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

%% Send one headline message to one bare JID. ejabberd_router:route/1 reads
%% the addresses back as jid records, so the packet carries records, not raw
%% binaries. jid:make/1 takes a server name, so the whole address is decoded.
deliver(To, Events) ->
    try jid:decode(To) of
        #jid{} = ToJid ->
            Payload = hg_room_events_json:build_payload(Events),
            From = jid:make(<<"events">>, ToJid#jid.lserver, <<>>),
            Packet = #message{
                type = headline,
                from = From,
                to = ToJid,
                body = [#text{data = Payload}]
            },
            try
                ejabberd_router:route(Packet)
            catch Class:Reason ->
                %% A vanished session must not stop the rest of the batch.
                logger:warning("mod_hg_room_events: route to ~ts failed: ~p:~p",
                              [To, Class, Reason]),
                ok
            end
    catch Class:Reason ->
        logger:warning("mod_hg_room_events: bad recipient ~ts: ~p:~p",
                      [To, Class, Reason]),
        ok
    end.
