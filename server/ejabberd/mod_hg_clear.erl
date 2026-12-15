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

-module(mod_hg_clear).
-behaviour(gen_mod).

-export([start/2, stop/1, mod_options/1, mod_doc/0, depends/2,
         on_user_send_packet/1, on_user_receive_packet/1,
         on_offline_message_hook/1]).

-define(CLEAR_PREFIX, <<"HGCLEAR1:">>).
-define(HOOK_SEQ, 100).

start(Host, _Opts) ->
    ejabberd_hooks:add(user_send_packet, Host, ?MODULE, on_user_send_packet, ?HOOK_SEQ),
    ejabberd_hooks:add(user_receive_packet, Host, ?MODULE, on_user_receive_packet, ?HOOK_SEQ),
    ejabberd_hooks:add(offline_message_hook, Host, ?MODULE, on_offline_message_hook, ?HOOK_SEQ - 1),
    ok.

stop(Host) ->
    ejabberd_hooks:delete(user_send_packet, Host, ?MODULE, on_user_send_packet, ?HOOK_SEQ),
    ejabberd_hooks:delete(user_receive_packet, Host, ?MODULE, on_user_receive_packet, ?HOOK_SEQ),
    ejabberd_hooks:delete(offline_message_hook, Host, ?MODULE, on_offline_message_hook, ?HOOK_SEQ - 1),
    ok.

mod_options(_Host) -> [].
mod_doc() -> #{}.
depends(_Host, _Opts) -> [].

%% ejabberd user_send_packet hooks receive {Packet, C2SState}; return it unchanged.
on_user_send_packet({Packet, _State}=Arg)
        when is_tuple(Packet), element(1, Packet) =:= message ->
    try
        case is_clear_body(packet_body(Packet)) of
            true -> purge_between(element(5, Packet), element(6, Packet));
            false -> ok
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
        case is_clear_body(packet_body(Packet)) of
            true -> purge_between(element(5, Packet), element(6, Packet));
            false -> ok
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
        case is_clear_body(packet_body(Packet)) of
            true ->
                purge_between(element(5, Packet), element(6, Packet));
            false -> ok
        end
    catch
        Class:Reason ->
            logger:warning("mod_hg_clear offline failed class=~p reason=~p", [Class, Reason])
    end,
    Acc;
on_offline_message_hook(Arg) ->
    Arg.

is_clear_body(Body) when is_binary(Body) ->
    %% A bare prefix match is not enough: an ordinary message that merely
    %% starts with "HGCLEAR1:" used to trigger the destructive purge for both
    %% sides. Require the wire form the client sends: prefix + a plausible
    %% millisecond timestamp (digits only, not absurdly old/future).
    PrefixSize = byte_size(?CLEAR_PREFIX),
    byte_size(Body) > PrefixSize
        andalso binary:part(Body, 0, PrefixSize) =:= ?CLEAR_PREFIX
        andalso clear_rest(binary:part(Body, PrefixSize, byte_size(Body) - PrefixSize));
is_clear_body(_) ->
    false.

clear_rest(Rest) when byte_size(Rest) > 0, byte_size(Rest) =< 19 ->
    is_digits(Rest) andalso clear_ts_plausible(Rest);
clear_rest(_) ->
    false.

is_digits(Bin) ->
    lists:all(fun(C) -> C >= $0 andalso C =< $9 end, binary_to_list(Bin)).

clear_ts_plausible(Bin) ->
    try binary_to_integer(Bin) of
        Ts when Ts > 946684800000 ->
            %% 2000-01-01 in ms; upper bound: now + 24h tolerance for fast clocks.
            Ts =< erlang:system_time(millisecond) + 86400000;
        _ ->
            false
    catch
        _:_ -> false
    end.

%% xmpp message record: body is field 8; body text uses {text, Lang, Binary}.
packet_body(Packet) ->
    case element(8, Packet) of
        [{text, _Lang, Body} | _] when is_binary(Body) -> Body;
        [{text, Body} | _] when is_binary(Body) -> Body;
        _ -> <<>>
    end.

purge_between(From, To) ->
    FromUser = element(2, From),
    FromHost = element(3, From),
    ToUser = element(2, To),
    ToHost = element(3, To),
    FromBare = bare(From),
    ToBare = bare(To),
    purge_for_user(FromUser, FromHost, ToBare),
    purge_for_user(ToUser, ToHost, FromBare),
    %% ejabberd mod_mam purging does not touch queued mod_offline messages.
    %% Remove only this chat pair, never unrelated offline mail. Verified
    %% mod_offline_mnesia uses offline_msg records and offline_msg_counter_cache.
    remove_offline_matching(ToUser, ToHost, FromBare, from_peer),
    remove_offline_matching(FromUser, FromHost, ToBare, to_peer),
    ok.

purge_for_user(User, Host, With)
        when is_binary(User), is_binary(Host), is_binary(With) ->
    %% Verified ejabberd 26 API: mod_mam:remove_mam_for_user_with_peer/3
    %% is registered as ejabberd command remove_mam_for_user_with_peer.
    Result = mod_mam:remove_mam_for_user_with_peer(User, Host, With),
    logger:info("mod_hg_clear removed MAM result=~p", [Result]),
    ok;
purge_for_user(_User, _Host, _With) ->
    ok.

remove_offline_matching(User, Host, With, Direction)
        when is_binary(User), is_binary(Host), is_binary(With) ->
    Match = {offline_msg, {User, Host}, '_', '_', '_', '_', '_'},
    _ = mnesia:transaction(fun() ->
        Records = mnesia:match_object(offline_msg, Match, read),
        lists:foreach(fun(Record) ->
            case offline_matches(Record, With, Direction) of
                true -> mnesia:delete_object(Record);
                false -> ok
            end
        end, Records)
    end),
    try ets_cache:clear(offline_msg_counter_cache) catch _:_ -> ok end,
    ok;
remove_offline_matching(_User, _Host, _With, _Direction) ->
    ok.

offline_matches(Record, With, from_peer) ->
    bare(element(5, Record)) =:= With
        andalso not is_clear_body(offline_packet_body(Record));
offline_matches(Record, With, to_peer) ->
    bare(element(6, Record)) =:= With
        andalso not is_clear_body(offline_packet_body(Record));
offline_matches(_Record, _With, _Direction) ->
    false.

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
