%% -*- coding: utf-8 -*-
%%% mod_hg_fcm_push.erl
%%%
%%% Sends FCM data push via local hg-server-admin-api when an XMPP message is
%%% stored offline (recipient has no active session that consumed it).
%%% This complements bridge_worker FCM (Telegram bridge) and covers normal
%%% XMPP chats when the app is closed.
%%%
%%% Hook: offline_message_hook/1 ({offlined, #message{}} | Acc) -> Acc.
%%% Acc is returned unchanged. Failures are logged and never affect delivery.
%%%
%%% ejabberd.yml:
%%%   modules:
%%%     mod_hg_fcm_push:
%%%       url: "http://172.17.0.1:8787/api/internal/push/fcm"
%%%       token: "<shared-secret>"

-module(mod_hg_fcm_push).
-behaviour(gen_mod).

-export([start/2, stop/1, mod_options/1, mod_opt_type/1, mod_doc/0, depends/2,
         offline_message/1]).

-include_lib("xmpp/include/xmpp.hrl").

-define(DEFAULT_URL, <<"http://172.17.0.1:8787/api/internal/push/fcm">>).

start(Host, Opts) ->
    catch application:ensure_all_started(inets),
    Url = opt_bin(Opts, url, ?DEFAULT_URL),
    Token = opt_bin(Opts, token, <<"">>),
    persistent_term:put({?MODULE, url}, Url),
    persistent_term:put({?MODULE, token}, Token),
    ejabberd_hooks:add(offline_message_hook, Host, ?MODULE, offline_message, 50),
    ok.

stop(Host) ->
    ejabberd_hooks:delete(offline_message_hook, Host, ?MODULE, offline_message, 50),
    ok.

mod_options(_Host) ->
    [{url, ?DEFAULT_URL},
     {token, <<"">>}].

mod_opt_type(url) ->
    econf:binary();
mod_opt_type(token) ->
    econf:binary().

mod_doc() -> #{}.
depends(_Host, _Opts) -> [].

opt_bin(Opts, Key, Default) when is_map(Opts) ->
    case maps:get(Key, Opts, Default) of
        V when is_binary(V) -> V;
        V when is_list(V) -> unicode:characters_to_binary(V);
        _ -> Default
    end;
opt_bin(Opts, Key, Default) when is_list(Opts) ->
    case proplists:get_value(Key, Opts, Default) of
        V when is_binary(V) -> V;
        V when is_list(V) -> unicode:characters_to_binary(V);
        _ -> Default
    end;
opt_bin(_, _, Default) -> Default.

offline_message({offlined, Msg} = Acc) ->
    try
        maybe_push(Msg)
    catch Class:Reason ->
        logger:warning("mod_hg_fcm_push failed: ~p:~p", [Class, Reason])
    end,
    Acc;
offline_message(Acc) ->
    Acc.

maybe_push(Msg) ->
    case catch xmpp:get_meta(Msg, mam_archived, false) of
        true -> ok;
        _ -> maybe_push2(Msg)
    end.

maybe_push2(Msg) ->
    Type = catch xmpp:get_type(Msg),
    case Type == chat orelse Type == normal orelse Type == groupchat of
        false -> ok;
        true -> maybe_push3(Msg)
    end.

maybe_push3(Msg) ->
    Body = body_text(Msg),
    case push_text(Body) of
        skip -> ok;
        PushText ->
            From = catch xmpp:get_from(Msg),
            To = catch xmpp:get_to(Msg),
            case {From, To} of
                {#jid{luser = FU, lserver = FS}, #jid{luser = TU, lserver = TS}}
                        when is_binary(TU), TU =/= <<>>, is_binary(FU), FU =/= <<>> ->
                    FromBare = <<FU/binary, "@", FS/binary>>,
                    ToBare = <<TU/binary, "@", TS/binary>>,
                    case FromBare =:= ToBare of
                        true -> ok;
                        false ->
                            Id = msg_id(Msg),
                            Title = sender_title(FromBare),
                            spawn(fun() -> post_push(ToBare, FromBare, Title, PushText, Id) end),
                            ok
                    end;
                _ -> ok
            end
    end.

body_text(Msg) ->
    case catch xmpp:get_text(xmpp:get_body(Msg)) of
        Text when is_binary(Text) -> Text;
        _ -> <<>>
    end.

msg_id(Msg) ->
    case catch xmpp:get_id(Msg) of
        Id when is_binary(Id), Id =/= <<>> -> Id;
        _ -> <<>>
    end.

%% Decide whether an offline message should produce a push notification and
%% what preview text to show. Control payloads are skipped; encrypted chat
%% messages (HGENC1 / OMEMO hint body) still notify with a generic label so
%% an offline recipient is not left completely silent.
push_text(<<>>) -> skip;
push_text(Body) when not is_binary(Body) -> skip;
push_text(Body) ->
    ControlPrefixes = [<<"HGCLEAR1:">>, <<"HGKEY1:">>, <<"HGDEL1:">>,
                       <<"HGREACT1:">>, <<"HGREPOST1:">>, <<"HGVOTE1:">>,
                       <<"HGVIEW1:">>, <<"HGEDIT1:">>, <<"HGCALL1:">>,
                       <<"HGCALL1">>, <<"HGBERR1:">>, <<"HGMETA1:">>,
                       <<"HGSYS1:">>],
    case lists:any(fun(P) -> binary:prefix(Body, P) =/= nomatch end, ControlPrefixes) of
        true -> skip;
        false ->
            case Body of
                <<"HGENC1:on">> -> skip;
                <<"HGENC1:off">> -> skip;
                <<"HGENC1:", _/binary>> -> <<"Новое зашифрованное сообщение">>;
                <<"HGMEDIA1:", _/binary>> -> <<"Медиа">>;
                <<"I sent you an OMEMO encrypted message", _/binary>> ->
                    <<"Новое зашифрованное сообщение">>;
                _ -> Body
            end
    end.

post_push(ToBare, FromBare, Title, Body, Id) ->
    Url = persistent_term:get({?MODULE, url}, ?DEFAULT_URL),
    Token = persistent_term:get({?MODULE, token}, <<"">>),
    Text = truncated(Body, 300),
    Payload = iolist_to_binary([
        "{",
        "\"to\":", json_string(ToBare), ",",
        "\"peer\":", json_string(FromBare), ",",
        "\"title\":", json_string(Title), ",",
        "\"text\":", json_string(Text), ",",
        "\"id\":", json_string(Id),
        "}"
    ]),
    Headers = [{"content-type", "application/json"},
               {"x-hg-internal-token", binary_to_list_safe(Token)}],
    Req = {binary_to_list_safe(Url), Headers, "application/json", binary_to_list_safe(Payload)},
    case catch httpc:request(post, Req, [{timeout, 5000}, {connect_timeout, 3000}], []) of
        {ok, {{_, Code, _}, _RespHeaders, _RespBody}} when Code >= 200, Code < 300 ->
            ok;
        {ok, {{_, Code, _}, _, RespBody}} ->
            logger:warning("mod_hg_fcm_push http ~p for ~ts: ~p", [Code, ToBare, RespBody]);
        {error, Reason} ->
            logger:warning("mod_hg_fcm_push error for ~ts: ~p", [ToBare, Reason]);
        Other ->
            logger:warning("mod_hg_fcm_push unexpected for ~ts: ~p", [ToBare, Other])
    end.

sender_title(FromBare) ->
    case binary:split(FromBare, <<"@">>) of
        [User, _] when User =/= <<>> -> User;
        _ -> <<"Hydra">>
    end.

truncated(Bin, Max) when is_binary(Bin), byte_size(Bin) > Max ->
    binary:part(Bin, 0, Max);
truncated(Bin, _Max) when is_binary(Bin) -> Bin;
truncated(_, _Max) -> <<>>.

json_string(Bin) when is_binary(Bin) ->
    <<"\"", (escape_json(Bin, <<>>))/binary, "\"">>;
json_string(Other) ->
    json_string(to_bin(Other)).

escape_json(<<>>, Acc) -> Acc;
escape_json(<<"\\", Rest/binary>>, Acc) -> escape_json(Rest, <<Acc/binary, "\\\\">>);
escape_json(<<"\"", Rest/binary>>, Acc) -> escape_json(Rest, <<Acc/binary, "\\\"">>);
escape_json(<<"\n", Rest/binary>>, Acc) -> escape_json(Rest, <<Acc/binary, "\\n">>);
escape_json(<<"\r", Rest/binary>>, Acc) -> escape_json(Rest, <<Acc/binary, "\\r">>);
escape_json(<<"\t", Rest/binary>>, Acc) -> escape_json(Rest, <<Acc/binary, "\\t">>);
escape_json(<<C/utf8, Rest/binary>>, Acc) when C < 32 ->
    escape_json(Rest, <<Acc/binary, " ">>);
escape_json(<<C/utf8, Rest/binary>>, Acc) ->
    escape_json(Rest, <<Acc/binary, C/utf8>>);
escape_json(<<_, Rest/binary>>, Acc) ->
    escape_json(Rest, <<Acc/binary, "?">>).

to_bin(V) when is_binary(V) -> V;
to_bin(V) when is_list(V) -> unicode:characters_to_binary(V);
to_bin(V) when is_atom(V) -> atom_to_binary(V, utf8);
to_bin(V) -> iolist_to_binary(io_lib:format("~p", [V])).

binary_to_list_safe(V) when is_binary(V) -> binary_to_list(V);
binary_to_list_safe(V) when is_list(V) -> V;
binary_to_list_safe(V) -> binary_to_list(to_bin(V)).
