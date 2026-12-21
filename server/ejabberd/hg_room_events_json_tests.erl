%% hg_room_events_json_tests.erl
%%
%% Self-contained checks for the batching helpers, run by the
%% build-server-modules workflow:
%%
%%   erlc -o beams server/ejabberd/hg_room_events_json*.erl
%%   erl -noshell -pa beams -eval 'ok = hg_room_events_json_tests:run(), halt(0).'
%%
%% Deliberately no eunit header: the module compiles and runs with a bare OTP
%% install, so the same command works locally and in CI.
-module(hg_room_events_json_tests).
-export([run/0]).

-define(ROOM, <<"news@conference.localhost">>).

run() ->
    single_event_is_valid_json(),
    one_event_keeps_the_legacy_flat_shape(),
    two_events_become_a_batch(),
    empty_buffer_still_produces_json(),
    grouping_keeps_first_seen_order_and_all_events(),
    grouping_of_an_empty_buffer_is_empty(),
    quotes_and_backslashes_are_escaped(),
    control_characters_are_escaped_as_unicode(),
    newlines_use_the_short_form(),
    utf8_passes_through(),
    invalid_utf8_is_dropped_instead_of_breaking_the_body(),
    a_jid_with_special_characters_survives_escaping(),
    membership_event_carries_count_and_author(),
    membership_event_escapes_the_author(),
    settings_event_carries_fields(),
    settings_event_escapes_values(),
    role_event_carries_target_and_role(),
    ok.

single_event_is_valid_json() ->
    eq(<<"{\"op\":\"destroy\",\"jid\":\"news@conference.localhost\",\"ts\":1797786372055}">>,
       hg_room_events_json:single_event(destroy, ?ROOM, 1797786372055)).

one_event_keeps_the_legacy_flat_shape() ->
    One = <<"{\"op\":\"destroy\",\"jid\":\"a@b\",\"ts\":1}">>,
    eq(One, hg_room_events_json:build_payload([One])).

two_events_become_a_batch() ->
    A = <<"{\"op\":\"destroy\",\"jid\":\"a@b\",\"ts\":1}">>,
    B = <<"{\"op\":\"destroy\",\"jid\":\"c@d\",\"ts\":2}">>,
    eq(<<"{\"op\":\"batch\",\"events\":[", A/binary, ",", B/binary, "]}">>,
       hg_room_events_json:build_payload([A, B])).

empty_buffer_still_produces_json() ->
    eq(<<"{\"op\":\"batch\",\"events\":[]}">>, hg_room_events_json:build_payload([])).

grouping_keeps_first_seen_order_and_all_events() ->
    U1 = {<<"alice">>, <<"localhost">>},
    U2 = {<<"bob">>, <<"localhost">>},
    A = <<"a">>, B = <<"b">>, C = <<"c">>,
    eq([{U1, [A, C]}, {U2, [B]}],
       hg_room_events_json:group([{U1, A}, {U2, B}, {U1, C}])).

grouping_of_an_empty_buffer_is_empty() ->
    eq([], hg_room_events_json:group([])).

quotes_and_backslashes_are_escaped() ->
    eq(<<"a\\\"b\\\\c">>, hg_room_events_json:json_escape(<<"a\"b\\c">>)).

control_characters_are_escaped_as_unicode() ->
    eq(<<"a\\u0001b">>, hg_room_events_json:json_escape(<<"a", 1, "b">>)).

newlines_use_the_short_form() ->
    eq(<<"a\\nb\\tc">>, hg_room_events_json:json_escape(<<"a\nb\tc">>)).

utf8_passes_through() ->
    eq(<<"канал"/utf8>>, hg_room_events_json:json_escape(<<"канал"/utf8>>)).

invalid_utf8_is_dropped_instead_of_breaking_the_body() ->
    eq(<<"ok">>, hg_room_events_json:json_escape(<<"o", 16#FF, "k">>)).

a_jid_with_special_characters_survives_escaping() ->
    Jid = <<"we\"ird@conference.localhost">>,
    eq(<<"{\"op\":\"destroy\",\"jid\":\"we\\\"ird@conference.localhost\",\"ts\":1}">>,
       hg_room_events_json:single_event(destroy, Jid, 1)).

membership_event_carries_count_and_author() ->
    eq(<<"{\"op\":\"member_joined\",\"jid\":\"news@conference.localhost\",\"ts\":5,\"by\":\"alice@localhost\",\"count\":42}">>,
       hg_room_events_json:event(<<"member_joined">>, ?ROOM, 5,
                                 [{<<"by">>, <<"alice@localhost">>},
                                  {<<"count">>, 42}])).

membership_event_escapes_the_author() ->
    eq(<<"{\"op\":\"member_left\",\"jid\":\"news@conference.localhost\",\"ts\":7,\"by\":\"a\\\"b@localhost\",\"count\":1}">>,
       hg_room_events_json:event(member_left, ?ROOM, 7,
                                 [{by, <<"a\"b@localhost">>},
                                  {count, 1}])).

settings_event_carries_fields() ->
    %% Values stay ASCII here: this check is about the shape and the order of
    %% the fields. utf8_passes_through/0 already covers non-ASCII bytes.
    eq(<<"{\"op\":\"settings\",\"jid\":\"news@conference.localhost\",\"ts\":9,"
         "\"fields\":{\"title\":\"News\",\"description\":\"short\"}}">>,
       hg_room_events_json:settings_event(?ROOM, 9,
                                          [{title, <<"News">>},
                                           {description, <<"short">>}])).

settings_event_escapes_values() ->
    eq(<<"{\"op\":\"settings\",\"jid\":\"news@conference.localhost\",\"ts\":3,"
         "\"fields\":{\"title\":\"a\\\"b\"}}">>,
       hg_room_events_json:settings_event(?ROOM, 3, [{<<"title">>, <<"a\"b">>}])).

role_event_carries_target_and_role() ->
    eq(<<"{\"op\":\"role_changed\",\"jid\":\"news@conference.localhost\",\"ts\":11,"
         "\"user\":\"alice@localhost\",\"affiliation\":\"admin\","
         "\"role\":\"ADMIN\",\"by\":\"owner@localhost\"}">>,
       hg_room_events_json:role_event(?ROOM, 11, <<"alice@localhost">>,
                                      <<"admin">>, <<"ADMIN">>, <<"owner@localhost">>)).

%% Minimal assertion: a mismatch carries both sides in the crash report.
eq(Expected, Expected) -> ok;
eq(Expected, Got) ->
    erlang:error({assertion_failed, [{expected, Expected}, {got, Got}]}).
