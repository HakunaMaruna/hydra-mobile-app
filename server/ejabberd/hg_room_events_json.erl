%% hg_room_events_json.erl
%%
%% Pure helpers for mod_hg_room_events: JSON body construction and the
%% per-recipient grouping of buffered room events.
%%
%% Kept in its own module (no ejabberd headers, no ETS, no routing) so the
%% batching and escaping rules are unit-tested by the GitHub Actions build
%% instead of only being exercised on a live server.

-module(hg_room_events_json).
-export([build_payload/1, group/1, json_escape/1, single_event/3]).

%% ---------------------------------------------------------------------------
%% Event bodies
%% ---------------------------------------------------------------------------

%% {"op":"destroy","jid":"room@conference.host","ts":123}
single_event(Op, RoomJid, Ts) ->
    iolist_to_binary([
        <<"{\"op\":\"">>, json_escape(atom_to_binary(Op, utf8)),
        <<"\",\"jid\":\"">>, json_escape(RoomJid),
        <<"\",\"ts\":">>, integer_to_binary(Ts),
        <<"}">>
    ]).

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
