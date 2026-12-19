%% mod_hg_clear.erl
%%
%% Shared clear-history hook for ejabberd + HaliGali.
%%
%% The Android client sends an ordinary XMPP chat message whose body starts
%% with "HGCLEAR1:". For a direct chat this hook removes MAM archive entries
%% for BOTH participants with each other, not only one side or only new
%% messages. No XEP extension or ejabberd admin command is invented: purging
%% calls the verified exported mod_mam:remove_mam_for_user_with_peer/3.
%%
%% Enable in ejabberd.yml:
%%   modules:
%%     mod_hg_clear: {}
%%
%% The .beam must be placed in the same ebin directory as ejabberd modules
%% (or another directory on the Erlang code path). Reload ejabberd after
%% adding it. Do not expose admin APIs for this operation.
%%
%% Audit #12 hardening: accepted clears are rate-limited per chat pair
%% (one purge per 15s; the three hooks of a single clear deduplicate into
%% one), every accepted clear is warning-logged, and queued offline
%% messages are removed only when their server timestamp is not later
%% than the timestamp carried by the clear command — messages queued
%% after the clear are never silently swallowed. The "clear for both"
%% semantics themselves remain a product decision, not changed here.

-module(mod_hg_clear).
-behaviour(gen_mod).

-export([start/2, stop/1, mod_options/1, mod_doc/0, depends/2,
         on_user_send_packet/1, on_user_receive_packet/1,
         on_offline_message_hook/1, on_expiring_packet/1]).

-define(CLEAR_PREFIX, <<"HGCLEAR1:">>).
-define(HOOK_SEQ, 100).
-define(COOLDOWN_TABLE, hg_clear_cooldowns).
-define(COOLDOWN_MS, 15000).

start(Host, _Opts) ->
    %% Per-pair purge cooldown (audit #12): one named ETS table serves all
    %% hosts; created once, intentionally not deleted in stop/1.
    _ = (catch ets:new(?COOLDOWN_TABLE, [named_table, public, set,
                                         {read_concurrency, true}])),
    ejabberd_hooks:add(user_send_packet, Host, ?MODULE, on_user_send_packet, ?HOOK_SEQ),
    ejabberd_hooks:add(user_receive_packet, Host, ?MODULE, on_user_receive_packet, ?HOOK_SEQ),
    ejabberd_hooks:add(offline_message_hook, Host, ?MODULE, on_offline_message_hook, ?HOOK_SEQ - 1),
    ejabberd_hooks:add(user_send_packet, Host, ?MODULE, on_expiring_packet, ?HOOK_SEQ + 1),
    ejabberd_hooks:add(user_receive_packet, Host, ?MODULE, on_expiring_packet, ?HOOK_SEQ + 1),
    ok.

stop(Host) ->
    ejabberd_hooks:delete(user_send_packet, Host, ?MODULE, on_user_send_packet, ?HOOK_SEQ),
    ejabberd_hooks:delete(user_receive_packet, Host, ?MODULE, on_user_receive_packet, ?HOOK_SEQ),
    ejabberd_hooks:delete(offline_message_hook, Host, ?MODULE, on_offline_message_hook, ?HOOK_SEQ - 1),
    ejabberd_hooks:delete(user_send_packet, Host, ?MODULE, on_expiring_packet, ?HOOK_SEQ + 1),
    ejabberd_hooks:delete(user_receive_packet, Host, ?MODULE, on_expiring_packet, ?HOOK_SEQ + 1),
    ok.

mod_options(_Host) -> [].
mod_doc() -> #{}.
depends(_Host, _Opts) -> [].

%% ejabberd user_send_packet hooks receive {Packet, C2SState}; return it unchanged.
on_user_send_packet({Packet, _State}=Arg)
        when is_tuple(Packet), element(1, Packet) =:= message ->
    try
        case clear_timestamp(packet_body(Packet)) of
            {ok, Ts} -> purge_between(element(5, Packet), element(6, Packet), Ts);
            error -> ok
        end
    catch
        Class:Reason ->
            logger:warning("mod_hg_clear send failed class=~p reason=~p", [Class, Reason])
    end,
    Arg;
on_user_send_packet(Arg) ->
    Arg.

%% Run after mod_mam on the recipient too, removing the clear control itself.
on_user_receive_packet(Packet)
        when is_tuple(Packet), element(1, Packet) =:= message ->
    try
        case clear_timestamp(packet_body(Packet)) of
            {ok, Ts} -> purge_between(element(5, Packet), element(6, Packet), Ts);
            error -> ok
        end
    catch
        Class:Reason ->
            logger:warning("mod_hg_clear recv failed class=~p reason=~p", [Class, Reason])
    end,
    Packet;
on_user_receive_packet(Arg) ->
    Arg.

%% Run after mod_offline queued the packet for an offline recipient. This is
%% essential for clearing old messages already waiting in the offline queue.
on_offline_message_hook({Acc, Packet})
        when is_tuple(Packet), element(1, Packet) =:= message ->
    try
        case clear_timestamp(packet_body(Packet)) of
            {ok, Ts} ->
                purge_between(element(5, Packet), element(6, Packet), Ts);
            error -> ok
        end
    catch
        Class:Reason ->
            logger:warning("mod_hg_clear offline failed class=~p reason=~p", [Class, Reason])
    end,
    Acc;
on_offline_message_hook(Arg) ->
    Arg.

%% Remove a stanza from MAM when the client supplied an absolute expiry.
%% The packet is returned unchanged; local clients still remove their copy if
%% the server is temporarily offline.
on_expiring_packet({Packet, _State}=Arg) ->
    schedule_expiry(Packet), Arg;
on_expiring_packet(Packet) ->
    schedule_expiry(Packet), Packet.

schedule_expiry(Packet) when is_tuple(Packet), tuple_size(Packet) >= 9,
                             element(1, Packet) =:= message ->
    Now = erlang:system_time(millisecond),
    case {expiry_timestamp(Packet), element(5, Packet), element(6, Packet)} of
        {{ok, At}, From, To} when At > Now, is_tuple(From), is_tuple(To) ->
            Id = element(2, Packet),
            spawn(fun() ->
                timer:sleep(max(0, At - erlang:system_time(millisecond))),
                purge_expired_archive(From, To, Id)
            end);
        _ -> ok
    end;
schedule_expiry(_) -> ok.

expiry_timestamp(Packet) ->
    find_expiry(element(10, Packet)).

find_expiry([{xmlel, Name, Attrs, _Children} | Rest]) ->
    case Name of
        <<"expire">> ->
            case attr(<<"at">>, Attrs) of
                undefined -> find_expiry(Rest);
                Value -> parse_expiry(Value)
            end;
        _ -> find_expiry(Rest)
    end;
find_expiry([_ | Rest]) -> find_expiry(Rest);
find_expiry(_) -> error.

attr(_Key, []) -> undefined;
attr(Key, [{Key, Value} | _]) -> Value;
attr(Key, [_ | Rest]) -> attr(Key, Rest).

parse_expiry(Value) when is_binary(Value) ->
    try binary_to_integer(Value) of
        At when At > 0 -> {ok, At};
        _ -> error
    catch _:_ -> error
    end;
parse_expiry(_) -> error.

purge_expired_archive(From, To, Id) when is_binary(Id) ->
    purge_expired_user(element(2, From), element(3, From), Id),
    purge_expired_user(element(2, To), element(3, To), Id),
    ok;
purge_expired_archive(_, _, _) -> ok.

purge_expired_user(User, Host, Id) when is_binary(User), is_binary(Host) ->
    try mod_mam:remove_message_from_archive(User, Host, Id)
    catch Class:Reason ->
        logger:warning("mod_hg_clear expiry purge failed class=~p reason=~p",
                       [Class, Reason])
    end,
    ok;
purge_expired_user(_, _, _) -> ok.

is_clear_body(Body) ->
    clear_timestamp(Body) =/= error.

%% A bare prefix match is not enough: an ordinary message that merely
%% starts with "HGCLEAR1:" used to trigger the destructive purge for both
%% sides. Require the wire form the client sends: prefix + a plausible
%% millisecond timestamp (digits only, not absurdly old/future). Returns
%% {ok, TsMs} so callers can bound deletions by the command time (audit #12).
clear_timestamp(Body) when is_binary(Body) ->
    PrefixSize = byte_size(?CLEAR_PREFIX),
    Size = byte_size(Body),
    case Size > PrefixSize
        andalso binary:part(Body, 0, PrefixSize) =:= ?CLEAR_PREFIX of
        false -> error;
        true ->
            Rest = binary:part(Body, PrefixSize, Size - PrefixSize),
            case byte_size(Rest) > 0 andalso byte_size(Rest) =< 19
                andalso is_digits(Rest) of
                false -> error;
                true ->
                    %% 2000-01-01 in ms; upper bound: now + 24h tolerance
                    %% for fast clocks. (No function calls in guards.)
                    MaxTs = erlang:system_time(millisecond) + 86400000,
                    try binary_to_integer(Rest) of
                        Ts when Ts > 946684800000, Ts =< MaxTs -> {ok, Ts};
                        _ -> error
                    catch
                        _:_ -> error
                    end
            end
    end;
clear_timestamp(_) ->
    error.

is_digits(Bin) ->
    lists:all(fun(C) -> C >= $0 andalso C =< $9 end, binary_to_list(Bin)).

%% xmpp message record: body is field 8; body text uses {text, Lang, Binary}.
packet_body(Packet) ->
    case element(8, Packet) of
        [{text, _Lang, Body} | _] when is_binary(Body) -> Body;
        [{text, Body} | _] when is_binary(Body) -> Body;
        _ -> <<>>
    end.

purge_between(From, To, TsMs) ->
    FromUser = element(2, From),
    FromHost = element(3, From),
    ToUser = element(2, To),
    ToHost = element(3, To),
    FromBare = bare(From),
    ToBare = bare(To),
    case clear_allowed(FromBare, ToBare) of
        false ->
            %% Same clear seen again via another hook (or a purge storm):
            %% the first accepted purge already did the work.
            logger:warning("mod_hg_clear suppressed duplicate/rate-limited "
                           "clear from=~s to=~s ts=~p", [FromBare, ToBare, TsMs]),
            ok;
        true ->
            logger:warning("mod_hg_clear accepted clear from=~s to=~s ts=~p",
                           [FromBare, ToBare, TsMs]),
            purge_for_user(FromUser, FromHost, ToBare),
            purge_for_user(ToUser, ToHost, FromBare),
            %% ejabberd mod_mam purging does not touch queued mod_offline
            %% messages. Remove only this chat pair's messages queued at or
            %% before the clear command — never unrelated offline mail and
            %% never messages queued after the clear (audit #12). The sweep
            %% goes through the configured mod_offline backend API: the
            %% production server uses SQL (default_db: sql, spool table) —
            %% a direct Mnesia table read silently aborted with no_exists
            %% there — and the same API covers the Mnesia backend.
            remove_offline_matching(ToUser, ToHost, FromBare, from_peer, TsMs),
            remove_offline_matching(FromUser, FromHost, ToBare, to_peer, TsMs),
            ok
    end.

pair_key(A, B) when A =< B -> {A, B};
pair_key(A, B) -> {B, A}.

clear_allowed(FromBare, ToBare) ->
    Now = erlang:system_time(millisecond),
    Key = pair_key(FromBare, ToBare),
    case catch ets:lookup(?COOLDOWN_TABLE, Key) of
        [{Key, Last}] when is_integer(Last), Now - Last < ?COOLDOWN_MS ->
            false;
        _ ->
            _ = (catch ets:insert(?COOLDOWN_TABLE, {Key, Now})),
            true
    end.

purge_for_user(User, Host, With)
        when is_binary(User), is_binary(Host), is_binary(With) ->
    %% Verified ejabberd 26 API: mod_mam:remove_mam_for_user_with_peer/3
    %% is registered as ejabberd command remove_mam_for_user_with_peer.
    Result = mod_mam:remove_mam_for_user_with_peer(User, Host, With),
    logger:info("mod_hg_clear removed MAM result=~p", [Result]),
    ok;
purge_for_user(_User, _Host, _With) ->
    ok.

remove_offline_matching(User, Host, With, Direction, TsMs)
        when is_binary(User), is_binary(Host), is_binary(With) ->
    %% Backend-agnostic sweep (audit #12): resolve the configured
    %% mod_offline backend (mod_offline_sql on this server,
    %% mod_offline_mnesia elsewhere) and use its header/remove API.
    %% Headers are {Seq, From, To, Timestamp, PacketEl}; remove_message/3
    %% deletes by the same Seq. If backend resolution fails, fall back to
    %% a direct Mnesia sweep, but only when that table actually exists
    %% (on SQL-backed servers it does not, and the old code's transaction
    %% aborted with {no_exists, offline_msg}, leaving mail behind).
    BackendResult = try backend_sweep(User, Host, With, Direction, TsMs)
                    catch Class:Reason ->
                        logger:warning("mod_hg_clear offline backend sweep "
                                       "failed class=~p reason=~p",
                                       [Class, Reason]),
                        error
                    end,
    case BackendResult of
        error -> mnesia_sweep_if_exists(User, Host, With, Direction, TsMs);
        _ -> ok
    end,
    try ets_cache:clear(offline_msg_counter_cache) catch _:_ -> ok end,
    ok;
remove_offline_matching(_User, _Host, _With, _Direction, _TsMs) ->
    ok.

backend_sweep(User, Host, With, Direction, TsMs) ->
    Mod = gen_mod:db_mod(Host, mod_offline),
    Headers = case Mod:read_message_headers(User, Host) of
                  List when is_list(List) -> List;
                  Other ->
                      logger:warning("mod_hg_clear offline headers "
                                     "unavailable backend=~p result=~p",
                                     [Mod, Other]),
                      []
              end,
    Matched = lists:filtermap(
                fun({Seq, From, To, TS, El}) ->
                    {MatchedFlag, PeerOk, ClearBody, StampMs} =
                        header_evaluation(From, To, TS, El,
                                          With, Direction, TsMs),
                    case PeerOk of
                        true ->
                            logger:info("mod_hg_clear offline candidate "
                                        "seq=~p clear_body=~p stamp_ms=~p "
                                        "raw_stamp=~p ts=~p matched=~p",
                                        [Seq, ClearBody, StampMs,
                                         delay_attr_stamp(El), TsMs,
                                         MatchedFlag]);
                        false -> ok
                    end,
                    case MatchedFlag of
                        true -> {true, Seq};
                        false -> false
                    end
                end, Headers),
    lists:foreach(fun(Seq) -> Mod:remove_message(User, Host, Seq) end,
                  Matched),
    logger:info("mod_hg_clear offline sweep backend=~p dir=~p with=~s "
                "scanned=~p removed=~p ts=~p",
                [Mod, Direction, With, length(Headers), length(Matched), TsMs]),
    {length(Headers), length(Matched)}.

header_evaluation(From, To, TS, El, With, Direction, TsMs) ->
    PeerOk = case Direction of
                 from_peer -> bare(From) =:= With;
                 to_peer -> bare(To) =:= With
             end,
    ClearBody = is_clear_body(offline_el_body(El)),
    StampMs = header_stamp_ms(TS, El),
    Matched = PeerOk andalso (not ClearBody)
        andalso StampMs =/= undefined andalso StampMs =< TsMs,
    {Matched, PeerOk, ClearBody, StampMs}.

%% Queue time bound: the Mnesia backend reports an erlang:timestamp(),
%% the SQL backend leaves Timestamp undefined but stamps the stored
%% packet with a <delay stamp='...Z'> element (Offline Storage), so parse
%% that. When neither proves the age, keep the message (fail-safe).
header_stamp_ms({Mega, Sec, Micro}, _El)
        when is_integer(Mega), is_integer(Sec), is_integer(Micro) ->
    (Mega * 1000000 + Sec) * 1000 + Micro div 1000;
header_stamp_ms(_TS, El) ->
    delay_stamp_ms(El).

offline_el_body({xmlel, _Name, _Attrs, Children}) ->
    offline_xml_body(Children);
offline_el_body(_) ->
    <<>>.

delay_stamp_ms(El) ->
    case delay_attr_stamp(El) of
        undefined -> undefined;
        Stamp -> iso_stamp_ms(Stamp)
    end.

delay_attr_stamp({xmlel, _Name, _Attrs, Children}) when is_list(Children) ->
    case lists:keyfind(<<"delay">>, 2, Children) of
        {xmlel, <<"delay">>, Attrs, _} when is_list(Attrs) ->
            case lists:keyfind(<<"stamp">>, 1, Attrs) of
                {<<"stamp">>, Stamp} when is_binary(Stamp) -> Stamp;
                _ -> undefined
            end;
        _ -> undefined
    end;
delay_attr_stamp(_) ->
    undefined.

%% 62167219200 = gregorian seconds of 1970-01-01T00:00:00.
iso_stamp_ms(<<Yb:4/binary, $-, Mob:2/binary, $-, Db:2/binary, $T,
               Hb:2/binary, $:, Mib:2/binary, $:, Sb:2/binary,
               Rest/binary>>) ->
    try
        Y = binary_to_integer(Yb),
        Mo = binary_to_integer(Mob),
        D = binary_to_integer(Db),
        H = binary_to_integer(Hb),
        Mi = binary_to_integer(Mib),
        S = binary_to_integer(Sb),
        {MsPart, OffsetMs} = frac_and_offset(Rest),
        Greg = calendar:datetime_to_gregorian_seconds(
                 {{Y, Mo, D}, {H, Mi, S}}),
        (Greg - 62167219200) * 1000 + MsPart - OffsetMs
    catch
        _:_ -> undefined
    end;
iso_stamp_ms(_) ->
    undefined.

frac_and_offset(<<$., Frac/binary>>) ->
    {Digits, Tail} = split_digits(Frac, <<>>),
    {frac_ms(Digits), tz_offset_ms(Tail)};
frac_and_offset(Rest) ->
    {0, tz_offset_ms(Rest)}.

split_digits(<<C, Rest/binary>>, Acc) when C >= $0, C =< $9 ->
    split_digits(Rest, <<Acc/binary, C>>);
split_digits(Rest, Acc) ->
    {Acc, Rest}.

frac_ms(<<>>) ->
    0;
frac_ms(Digits) ->
    Padded = <<Digits/binary, "000">>,
    <<Ms:3/binary, _/binary>> = Padded,
    binary_to_integer(Ms).

tz_offset_ms(<<"Z">>) ->
    0;
tz_offset_ms(<<Sign, Hb:2/binary, $:, Mb:2/binary>>)
        when Sign =:= $+; Sign =:= $- ->
    V = (binary_to_integer(Hb) * 60 + binary_to_integer(Mb)) * 60000,
    case Sign of
        $- -> -V;
        _ -> V
    end;
tz_offset_ms(_) ->
    erlang:error(bad_stamp_tz).

%% Legacy direct-Mnesia sweep, used only if backend resolution failed
%% and the offline_msg table really exists (Mnesia-backed servers).
mnesia_sweep_if_exists(User, Host, With, Direction, TsMs) ->
    case catch mnesia:table_info(offline_msg, size) of
        {'EXIT', _} ->
            logger:warning("mod_hg_clear offline sweep skipped: no "
                           "offline_msg Mnesia table (SQL backend?)"),
            ok;
        _ ->
            Match = {offline_msg, {User, Host}, '_', '_', '_', '_', '_'},
            TxResult = mnesia:transaction(fun() ->
                Records = mnesia:match_object(offline_msg, Match, read),
                Matched = [R || R <- Records,
                                offline_matches(R, With, Direction, TsMs)],
                lists:foreach(
                  fun(Record) -> mnesia:delete_object(Record) end, Matched),
                {length(Records), length(Matched)}
            end),
            logger:info("mod_hg_clear offline mnesia sweep dir=~p with=~s "
                        "result=~p", [Direction, With, TxResult]),
            ok
    end.

offline_matches(Record, With, from_peer, TsMs) ->
    bare(element(5, Record)) =:= With
        andalso not is_clear_body(offline_packet_body(Record))
        andalso offline_not_after(Record, TsMs);
offline_matches(Record, With, to_peer, TsMs) ->
    bare(element(6, Record)) =:= With
        andalso not is_clear_body(offline_packet_body(Record))
        andalso offline_not_after(Record, TsMs);
offline_matches(_Record, _With, _Direction, _TsMs) ->
    false.

%% offline_msg field 3 is the queue-time erlang:timestamp(). Only messages
%% queued at or before the clear command may be removed; when the age
%% cannot be proven we keep the record (fail-safe against swallowing mail
%% that arrived after the clear).
offline_not_after(Record, TsMs) ->
    case element(3, Record) of
        {Mega, Sec, Micro} when is_integer(Mega), is_integer(Sec),
                                is_integer(Micro) ->
            (Mega * 1000000 + Sec) * 1000 + Micro div 1000 =< TsMs;
        _ ->
            false
    end.

offline_packet_body(Record) ->
    case element(7, Record) of
        {xmlel, _Name, _Attrs, Children} -> offline_xml_body(Children);
        _ -> <<>>
    end.

offline_xml_body(Children) when is_list(Children) ->
    case lists:keyfind(<<"body">>, 2, Children) of
        {xmlel, <<"body">>, _Attrs, BodyChildren} -> offline_cdata(BodyChildren);
        _ -> <<>>
    end;
offline_xml_body(_) ->
    <<>>.

offline_cdata([{xmlcdata, Body} | _]) when is_binary(Body) -> Body;
offline_cdata([_ | Rest]) -> offline_cdata(Rest);
offline_cdata([]) -> <<>>;
offline_cdata(_) -> <<>>.

bare(Jid) ->
    User = element(2, Jid),
    Server = element(3, Jid),
    jid:to_string(jid:make(User, Server, <<>>)).
