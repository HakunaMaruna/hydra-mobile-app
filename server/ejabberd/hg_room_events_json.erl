%% hg_room_events_json.erl
%%
%% Pure helpers for mod_hg_room_events: JSON body construction and the
%% per-recipient grouping of buffered room events.
%%
%% Kept in its own module (no ejabberd headers, no ETS, no routing) so the
%% batching and escaping rules are unit-tested by the GitHub Actions build
%% instead of only being exercised on a live server.

-module(hg_room_events_json).
-export([build_payload/1, group/1, json_escape/1, single_event/3, event/4,
         settings_event/3, role_event/6]).

%% ---------------------------------------------------------------------------
%% Event bodies
%% ---------------------------------------------------------------------------

%% {"op":"destroy","jid":"room@conference.host","ts":123}
single_event(Op, RoomJid, Ts) ->
    event(Op, RoomJid, Ts, []).

%% Same shape plus extra fields, in the given order:
%%   event(<<"member_joined">>, Jid, Ts, [{<<"by">>, User}, {<<"count">>, 42}])
%%   -> {"op":"member_joined","jid":...,"ts":...,"by":"...","count":42}
%% Integers stay numbers, binaries and strings are quoted and escaped.
event(Op, RoomJid, Ts, Extra) ->
    iolist_to_binary([
        <<"{\"op\":\"">>, json_escape(op_bin(Op)),
        <<"\",\"jid\":\"">>, json_escape(RoomJid),
        <<"\",\"ts\":">>, integer_to_binary(Ts),
        [[<<",\"">>, json_escape(op_bin(K)), <<"\":">>, json_value(V)]
         || {K, V} <- Extra],
        <<"}">>
    ]).

%% {"op":"settings","jid":...,"ts":...,"fields":{"title":"...","description":"..."}}
%% Fields keep the given order; both keys and values are escaped.
settings_event(RoomJid, Ts, Fields) ->
    iolist_to_binary([
        <<"{\"op\":\"settings\",\"jid\":\"">>, json_escape(RoomJid),
        <<"\",\"ts\":">>, integer_to_binary(Ts),
        <<",\"fields\":{">>,
        join([[<<"\"">>, json_escape(op_bin(K)), <<"\":\"">>, json_escape(V), <<"\"">>]
              || {K, V} <- Fields], <<",">>),
        <<"}}">>
    ]).

%% {"op":"role_changed","jid":...,"ts":...,"user":"a@host",
%%  "affiliation":"admin","role":"ADMIN","by":"owner@host"}
role_event(RoomJid, Ts, User, Affiliation, Role, By) ->
    iolist_to_binary([
        <<"{\"op\":\"role_changed\",\"jid\":\"">>, json_escape(RoomJid),
        <<"\",\"ts\":">>, integer_to_binary(Ts),
        <<",\"user\":\"">>, json_escape(User),
        <<"\",\"affiliation\":\"">>, json_escape(Affiliation),
        <<"\",\"role\":\"">>, json_escape(Role),
        <<"\",\"by\":\"">>, json_escape(By),
        <<"\"}">>
    ]).

op_bin(V) when is_atom(V) -> atom_to_binary(V, utf8);
op_bin(V) when is_binary(V) -> V;
op_bin(V) when is_list(V) -> list_to_binary(V).

json_value(V) when is_integer(V) ->
    integer_to_binary(V);
json_value(V) when is_binary(V) ->
    [<<"\"">>, json_escape(V), <<"\"">>];
json_value(V) when is_list(V) ->
    [<<"\"">>, json_escape(list_to_binary(V)), <<"\"">>].

%% One JSON body per recipient. A single queued event keeps the legacy flat
%% shape so a client that predates batching still understands it; two or more
%% become {"op":"batch","events":[...]}.
build_payload([One]) -> One;
build_payload([]) -> <<"{\"op\":\"batch\",\"events\":[]}">>;
build_payload(Events) ->
    iolist_to_binary([<<"{\"op\":\"batch\",\"events\":[">>,
                      join(Events, <<",">>),
                      <<"]}">>]).

%% ---------------------------------------------------------------------------
%% Grouping
%% ---------------------------------------------------------------------------

%% Turn the ETS bag dump [{{User, Server}, Event}] into
%% [{{User, Server}, [Event, ...]}] preserving first-seen order.
group(Entries) ->
    {Order, Acc} = lists:foldl(
        fun({To, Event}, {Seen, Map}) ->
            case maps:is_key(To, Map) of
                true -> {Seen, maps:update_with(To, fun(L) -> [Event | L] end, Map)};
                false -> {[To | Seen], Map#{To => [Event]}}
            end
        end, {[], #{}}, Entries),
    [{To, lists:reverse(maps:get(To, Acc))} || To <- lists:reverse(Order)].

join([], _Sep) -> [];
join([H], _Sep) -> [H];
join([H | T], Sep) -> [H, Sep | join(T, Sep)].

%% ---------------------------------------------------------------------------
%% Escaping
%% ---------------------------------------------------------------------------

%% Escape a binary for a JSON string body. Invalid UTF-8 bytes are dropped
%% rather than emitted as broken JSON.
json_escape(Bin) when is_binary(Bin) ->
    json_escape(Bin, <<>>).

json_escape(<<>>, Acc) -> Acc;
json_escape(<<C/utf8, Rest/binary>>, Acc) ->
    Esc = case C of
              $" -> <<"\\\"">>;
              $\\ -> <<"\\\\">>;
              $\n -> <<"\\n">>;
              $\r -> <<"\\r">>;
              $\t -> <<"\\t">>;
              _ when C < 16#20 ->
                  iolist_to_binary(io_lib:format("\\u~4.16.0b", [C]));
              _ -> <<C/utf8>>
          end,
    json_escape(Rest, <<Acc/binary, Esc/binary>>);
json_escape(<<_, Rest/binary>>, Acc) ->
    json_escape(Rest, Acc).
