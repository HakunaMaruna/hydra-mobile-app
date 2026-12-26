%% mod_hg_invites.erl
%%
%% Server-side invite tokens for Hydra MUC rooms (roadmap V2 item 10, phase 1).
%%
%% Why: client-side invite links (ChannelInviteLinks) are theatre — the server
%% never saw the token, so expiry/limits/revocation were unenforced and links
%% created by other admins were invisible on this device.
%%
%% This module is the server truth:
%%   * tokens are generated here and stored ONLY as SHA-256 hashes; the
%%     plaintext is returned exactly once, at creation;
%%   * management API = ejabberdctl commands hg-invite-* (policy restricted,
%%     i.e. local admin only), intended to be driven by server-admin;
%%   * redeem/3 validates expiry/limits/revocation, counts the use and
%%     records attribution {room,user} -> token (idempotent per user+room);
%%   * request-needed links redeem to "pending". Approving flips the status
%%     AND the caller grants the stock MUC member affiliation
%%     (ejabberdctl set_room_affiliation), which is what actually admits the
%%     user into a members-only room. No custom MUC hooks are required.
%%
%% Enable in ejabberd.yml:
%%   modules:
%%     mod_hg_invites: {}
%%
%% Storage: Mnesia disc_copies (single-node server). Tables survive restarts;
%% stop/1 deliberately keeps them.

-module(mod_hg_invites).
-behaviour(gen_mod).

-export([start/2, stop/1, mod_options/1, mod_doc/0, depends/2, commands/0,
         create_invite/5, revoke_invite/1, list_invites/1,
         redeem_invite/3, approve_invite/2, reject_invite/2, pending_invites/1,
         create_invite_cmd/5, revoke_invite_cmd/1, list_invites_cmd/1,
         redeem_invite_cmd/3, approve_invite_cmd/2, reject_invite_cmd/2,
         pending_invites_cmd/1, handle_iq/1, decode_iq_subel/1]).

-define(NS_INVITES, <<"urn:haligali:invites:0">>).

%% Copied verbatim (field order is the tuple layout) from
%% ejabberd-26.9.0/include/ejabberd_commands.hrl so this module compiles
%% with a plain OTP toolchain (GitHub Actions), without ejabberd headers.
-record(ejabberd_commands,
        {name, tags = [], desc = "", longdesc = "", version = 0, note = "",
         weight = 1, module, function, args = [], policy = restricted,
         access = [], definer = unknown, result = {res, rescode},
         args_rename = [], args_desc = none, result_desc = none,
         args_example = none, result_example = none}).

%% Local copies of the xmpp library records (field order is the tuple
%% layout), so the module keeps compiling with plain OTP in CI. iq() layout
%% from xmpp/include/xmpp_codec.hrl, jid() from xmpp/include/jid.hrl.
-record(iq, {id = <<>>, type, lang = <<>>, from, to, sub_els = [],
             meta = #{}}).

-record(jid, {user = <<>>, server = <<>>, resource = <<>>,
              luser = <<>>, lserver = <<>>, lresource = <<>>}).

-record(hg_invite,
        {token_hash, room, creator, created, expires_at, max_uses, uses = 0,
         revoked = false, request_needed = false}).

-record(hg_invite_redemption,
        {key, token_hash, at, status}).
%% key = {Room, User} binaries; status = pending | approved.

-define(TABLES, [hg_invite, hg_invite_redemption]).

start(Host, _Opts) ->
    lists:foreach(fun create_table/1, ?TABLES),
    ok = case mnesia:wait_for_tables(?TABLES, 5000) of
             ok -> ok;
             {timeout, Missing} ->
                 logger:warning("mod_hg_invites tables not ready: ~p", [Missing]),
                 ok
         end,
    %% ejabberd 26.9 gen_mod does not auto-register commands/0; modules
    %% register explicitly (verified live: register_commands(Host, Cmds)).
    catch ejabberd_commands:register_commands(Host, commands()),
    %% User-facing invite operations over XMPP (phase 2): authenticated
    %% clients create/redeem/revoke links and room admins manage requests.
    catch gen_iq_handler:add_iq_handler(ejabberd_sm, Host, ?NS_INVITES,
                                        ?MODULE, handle_iq),
    catch gen_iq_handler:add_iq_handler(ejabberd_local, Host, ?NS_INVITES,
                                        ?MODULE, handle_iq),
    ok.

stop(Host) ->
    catch gen_iq_handler:remove_iq_handler(ejabberd_local, Host, ?NS_INVITES),
    catch gen_iq_handler:remove_iq_handler(ejabberd_sm, Host, ?NS_INVITES),
    catch ejabberd_commands:unregister_commands(Host, ?MODULE),
    ok.

mod_options(_Host) -> [].

mod_doc() -> #{}.

depends(_Host, _Opts) -> [].

create_table(hg_invite) ->
    create_table(hg_invite, record_info(fields, hg_invite));
create_table(hg_invite_redemption) ->
    create_table(hg_invite_redemption, record_info(fields, hg_invite_redemption)).

create_table(Name, Attrs) ->
    case mnesia:create_table(Name, [{disc_copies, [node()]},
                                    {attributes, Attrs},
                                    {type, set}]) of
        {atomic, ok} -> ok;
        {aborted, {already_exists, _}} -> ok;
        {aborted, Reason} ->
            logger:warning("mod_hg_invites create_table ~p failed: ~p", [Name, Reason]),
            ok
    end.

%% ---------------------------------------------------------------------------
%% API
%% ---------------------------------------------------------------------------

create_invite(Room0, Creator0, Days, MaxUses, RequestNeeded) ->
    Room = norm_jid(Room0),
    Creator = norm_jid(Creator0),
    case Room of
        <<>> -> {error, bad_room};
        _ ->
            Token = gen_token(),
            Now = erlang:system_time(second),
            Expires = case Days > 0 of
                          true -> Now + Days * 86400;
                          false -> 0
                      end,
            Rec = #hg_invite{token_hash = hash_token(Token),
                             room = Room,
                             creator = Creator,
                             created = Now,
                             expires_at = Expires,
                             max_uses = MaxUses,
                             uses = 0,
                             revoked = false,
                             request_needed = RequestNeeded =:= true},
            ok = mnesia:dirty_write(Rec),
            {ok, Token}
    end.

revoke_invite(Token0) ->
    case lookup_invite(to_bin(Token0)) of
        none -> {error, not_found};
        {ok, #hg_invite{token_hash = Hash} = Rec} ->
            mnesia:dirty_write(Rec#hg_invite{revoked = true}),
            logger:info("mod_hg_invites revoked hash=~p", [Hash]),
            ok
    end.

list_invites(Room0) ->
    Room = norm_jid(Room0),
    Recs = mnesia:dirty_match_object(
             #hg_invite{room = Room, _ = '_'}),
    lists:sort(fun(A, B) -> A#hg_invite.created =< B#hg_invite.created end, Recs).

redeem_invite(Token0, User0, Room0) ->
    Token = to_bin(Token0),
    User = norm_jid(User0),
    Room = norm_jid(Room0),
    case {User, Room} of
        {<<>>, _} -> {error, bad_user};
        {_, <<>>} -> {error, bad_room};
        _ ->
            Key = {Room, User},
            case mnesia:dirty_read(hg_invite_redemption, Key) of
                [#hg_invite_redemption{status = Status}] ->
                    %% Idempotent: first redemption wins, no extra use spent.
                    {ok, Status};
                [] ->
                    case lookup_invite(Token) of
                        none -> {error, not_found};
                        {ok, #hg_invite{room = Room}} ->
                            redeem_fresh(Token, Key);
                        {ok, _Other} ->
                            {error, room_mismatch}
                    end
            end
    end.

redeem_fresh(Token, Key) ->
    Hash = hash_token(Token),
    Now = erlang:system_time(second),
    Fun = fun() ->
                  case mnesia:read(hg_invite, Hash) of
                      [] -> {error, not_found};
                      [#hg_invite{revoked = true}] -> {error, revoked};
                      [#hg_invite{expires_at = Exp}]
                        when Exp > 0, Now >= Exp -> {error, expired};
                      [#hg_invite{max_uses = Max} = Rec]
                        when Max > 0, Rec#hg_invite.uses >= Max -> {error, exhausted};
                      [#hg_invite{} = Rec] ->
                          Status = case Rec#hg_invite.request_needed of
                                       true -> pending;
                                       false -> approved
                                   end,
                          mnesia:write(Rec#hg_invite{uses = Rec#hg_invite.uses + 1}),
                          mnesia:write(#hg_invite_redemption{
                                          key = Key,
                                          token_hash = Hash,
                                          at = Now,
                                          status = Status}),
                          {ok, Status}
                  end
          end,
    case mnesia:transaction(Fun) of
        {atomic, Result} -> Result;
        {aborted, Reason} -> {error, Reason}
    end.

approve_invite(Room0, User0) ->
    Key = {norm_jid(Room0), norm_jid(User0)},
    Fun = fun() ->
                  case mnesia:read(hg_invite_redemption, Key) of
                      [#hg_invite_redemption{status = pending} = R] ->
                          mnesia:write(R#hg_invite_redemption{status = approved}),
                          ok;
                      [#hg_invite_redemption{status = approved}] ->
                          %% Idempotent re-approve: lets callers retry the
                          %% affiliation grant if it failed earlier (room
                          %% was offline at first approval).
                          ok;
                      [#hg_invite_redemption{}] -> {error, not_pending};
                      [] -> {error, not_found}
                  end
          end,
    case mnesia:transaction(Fun) of
        {atomic, Result} -> Result;
        {aborted, Reason} -> {error, Reason}
    end.

reject_invite(Room0, User0) ->
    Key = {norm_jid(Room0), norm_jid(User0)},
    Fun = fun() ->
                  case mnesia:read(hg_invite_redemption, Key) of
                      [#hg_invite_redemption{status = pending, token_hash = Hash}] ->
                          mnesia:delete({hg_invite_redemption, Key}),
                          case mnesia:read(hg_invite, Hash) of
                              [#hg_invite{uses = U} = Rec] when U > 0 ->
                                  mnesia:write(Rec#hg_invite{uses = U - 1});
                              _ -> ok
                          end,
                          ok;
                      [#hg_invite_redemption{}] -> {error, not_pending};
                      [] -> {error, not_found}
                  end
          end,
    case mnesia:transaction(Fun) of
        {atomic, Result} -> Result;
        {aborted, Reason} -> {error, Reason}
    end.

pending_invites(Room0) ->
    Room = norm_jid(Room0),
    mnesia:dirty_match_object(
      #hg_invite_redemption{key = {Room, '_'}, status = pending, _ = '_'}).

%% ---------------------------------------------------------------------------
%% XMPP IQ interface (urn:haligali:invites:0), phase 2
%%
%% Authenticated clients only (the handler runs under ejabberd_sm).
%%   <create room days maxuses requestneeded/>   room owner/admin
%%       -> <created token room/>
%%   <redeem room token/>                        self-service
%%       -> <redeemed status="approved|pending"/>
%%       A direct (non request-needed) redemption also grants the caller
%%       member affiliation, which is what admits them to a members-only
%%       room. Request-needed links stay pending until an admin approves.
%%   <revoke token/>                             token creator or room admin
%%       -> <revoked/>
%%   <list room/>                                room owner/admin
%%       -> <invites><invite hash creator created expires maxuses uses
%%                        revoked requestneeded/></invites>  (hashes only)
%%   <pending room/>                             room owner/admin
%%       -> <pending><request user at hash/></pending>
%%   <approve room user/> / <reject room user/>  room owner/admin
%%       -> <approved user="..."/> / <rejected user="..."/>
%%       Approve also grants member affiliation.
%% Privileged operations fail closed: when the room has no live process the
%% caller's affiliation cannot be proven, so the operation is denied.
%% ---------------------------------------------------------------------------

%% gen_iq_handler calls this to decode the payload element; our elements are
%% not in the xmpp codec registry, so pass the raw xmlel through untouched
%% (the default xmpp:decode/1 would reject them as unknown tags).
decode_iq_subel(El) -> El.

handle_iq(#iq{type = get, from = From} = IQ) ->
    try dispatch_iq(IQ, From)
    catch
        Class:Reason ->
            logger:warning("mod_hg_invites iq failed class=~p reason=~p",
                           [Class, Reason]),
            iq_error(IQ, <<"internal-server-error">>, <<"invite_error">>)
    end;
handle_iq(IQ) ->
    iq_error(IQ, <<"bad-request">>, <<"bad_request">>).

dispatch_iq(IQ, From) ->
    Caller = bare_of(From),
    case Caller of
        <<>> -> iq_error(IQ, <<"not-authorized">>, <<"not_authorized">>);
        _ ->
            Sub = iq_payload(IQ),
            Op = element(2, Sub),
            Attrs = element(3, Sub),
            dispatch_op(IQ, From, Caller, Op, Attrs)
    end.

%% Legacy Android builds nested the operation element twice
%% (<create xmlns><create room="..."/></create>) because their IQ builder
%% wrote a second element inside the constructor's child. Unwrap one level
%% when the outer element carries no attributes besides xmlns (the raw
%% codec keeps xmlns in the attrs list), so installed builds keep working
%% without an app update.
iq_payload(#iq{sub_els = [{xmlel, Name, Attrs, [{xmlel, Name, InnerAttrs, _} | _]} | _]}) ->
    case [A || A = {K, _} <- Attrs, K =/= <<"xmlns">>] of
        [] -> {xmlel, Name, InnerAttrs, []};
        _ -> {xmlel, Name, Attrs, []}
    end;
iq_payload(#iq{sub_els = [{xmlel, _, _, _} = El | _]}) -> El;
iq_payload(#iq{sub_els = [El | _]}) -> El;
iq_payload(_) -> {xmlel, <<>>, [], []}.

dispatch_op(IQ, From, Caller, <<"create">>, Attrs) ->
    Room = norm_jid(get_attr(<<"room">>, Attrs)),
    case require_privileged(IQ, Room, From) of
        #iq{} = Err -> Err;
        ok ->
            Days = clamp_int(get_attr(<<"days">>, Attrs), 0, 3650),
            MaxUses = clamp_int(get_attr(<<"maxuses">>, Attrs), 0, 1000000),
            Req = truthy(get_attr(<<"requestneeded">>, Attrs)),
            case create_invite(Room, Caller, Days, MaxUses, Req) of
                {ok, Token} ->
                    iq_result(IQ, el(<<"created">>,
                                     [{<<"token">>, Token},
                                      {<<"room">>, Room}]));
                {error, _} ->
                    iq_error(IQ, <<"internal-server-error">>, <<"create_failed">>)
            end
    end;
dispatch_op(IQ, From, Caller, <<"redeem">>, Attrs) ->
    Room = norm_jid(get_attr(<<"room">>, Attrs)),
    Token = to_bin(get_attr(<<"token">>, Attrs)),
    case redeem_invite(Token, Caller, Room) of
        {ok, approved} ->
            %% Direct link: the token itself admits the caller. Never report
            %% approved when the affiliation grant failed (room offline /
            %% outcast): a repeated redeem is idempotent and retries the grant.
            grant_or_iq_error(IQ, Room, Caller, From,
                              el(<<"redeemed">>, [{<<"status">>, <<"approved">>}]));
        {ok, pending} ->
            iq_result(IQ, el(<<"redeemed">>, [{<<"status">>, <<"pending">>}]));
        {error, Reason} ->
            iq_error(IQ, <<"not-allowed">>, err_text(Reason))
    end;
dispatch_op(IQ, From, Caller, <<"revoke">>, Attrs) ->
    Token = to_bin(get_attr(<<"token">>, Attrs)),
    case lookup_invite(Token) of
        none -> iq_error(IQ, <<"item-not-found">>, <<"not_found">>);
        {ok, #hg_invite{creator = Creator, room = Room}} ->
            Priv = privileged(Room, From),
            case Priv orelse Creator =:= Caller of
                true ->
                    case revoke_invite(Token) of
                        ok -> iq_result(IQ, el(<<"revoked">>, []));
                        {error, _} ->
                            iq_error(IQ, <<"internal-server-error">>, <<"revoke_failed">>)
                    end;
                false ->
                    iq_error(IQ, <<"forbidden">>, <<"forbidden">>)
            end
    end;
dispatch_op(IQ, From, _Caller, <<"list">>, Attrs) ->
    Room = norm_jid(get_attr(<<"room">>, Attrs)),
    case require_privileged(IQ, Room, From) of
        #iq{} = Err -> Err;
        _ ->
            Kids = [el(<<"invite">>,
                       [{<<"hash">>, hex(Rec#hg_invite.token_hash)},
                        {<<"creator">>, Rec#hg_invite.creator},
                        {<<"created">>, int_bin(Rec#hg_invite.created)},
                        {<<"expires">>, int_bin(Rec#hg_invite.expires_at)},
                        {<<"maxuses">>, int_bin(Rec#hg_invite.max_uses)},
                        {<<"uses">>, int_bin(Rec#hg_invite.uses)},
                        {<<"revoked">>, bool_bin(Rec#hg_invite.revoked)},
                        {<<"requestneeded">>,
                         bool_bin(Rec#hg_invite.request_needed)}])
                    || Rec <- list_invites(Room)],
            iq_result(IQ, el(<<"invites">>, [], Kids))
    end;
dispatch_op(IQ, From, _Caller, <<"pending">>, Attrs) ->
    Room = norm_jid(get_attr(<<"room">>, Attrs)),
    case require_privileged(IQ, Room, From) of
        #iq{} = Err -> Err;
        _ ->
            Kids = [el(<<"request">>,
                       [{<<"user">>, U},
                        {<<"at">>, int_bin(At)},
                        {<<"hash">>, hex(Hash)}])
                    || #hg_invite_redemption{key = {_R, U}, token_hash = Hash,
                                             at = At} <- pending_invites(Room)],
            iq_result(IQ, el(<<"pending">>, [], Kids))
    end;
dispatch_op(IQ, From, _Caller, <<"approve">>, Attrs) ->
    Room = norm_jid(get_attr(<<"room">>, Attrs)),
    User = norm_jid(get_attr(<<"user">>, Attrs)),
    case require_privileged(IQ, Room, From) of
        #iq{} = Err -> Err;
        _ ->
            case approve_invite(Room, User) of
                ok ->
                    grant_or_iq_error(IQ, Room, User, bare_to_jid(User),
                                      el(<<"approved">>, [{<<"user">>, User}]));
                {error, Reason} ->
                    iq_error(IQ, <<"not-allowed">>, err_text(Reason))
            end
    end;
dispatch_op(IQ, From, _Caller, <<"reject">>, Attrs) ->
    Room = norm_jid(get_attr(<<"room">>, Attrs)),
    User = norm_jid(get_attr(<<"user">>, Attrs)),
    case require_privileged(IQ, Room, From) of
        #iq{} = Err -> Err;
        _ ->
            case reject_invite(Room, User) of
                ok -> iq_result(IQ, el(<<"rejected">>, [{<<"user">>, User}]));
                {error, Reason} ->
                    iq_error(IQ, <<"not-allowed">>, err_text(Reason))
            end
    end;
dispatch_op(IQ, _From, _Caller, _Op, _Attrs) ->
    iq_error(IQ, <<"feature-not-implemented">>, <<"unknown_op">>).

%% --- iq plumbing -----------------------------------------------------------

iq_result(#iq{id = Id, lang = Lang, from = From, to = To}, Sub) ->
    #iq{id = Id, type = result, lang = Lang, from = To, to = From,
        sub_els = [Sub], meta = #{}}.

iq_error(#iq{id = Id, lang = Lang, from = From, to = To}, Condition, Text) ->
    Stanzas = <<"urn:ietf:params:xml:ns:xmpp-stanzas">>,
    Err = {xmlel, <<"error">>, [{<<"type">>, <<"cancel">>}],
           [{xmlel, Condition, [{<<"xmlns">>, Stanzas}], []},
            {xmlel, <<"text">>,
             [{<<"xmlns">>, Stanzas}, {<<"xml:lang">>, Lang}],
             [{xmlcdata, Text}]}]},
    #iq{id = Id, type = error, lang = Lang, from = To, to = From,
        sub_els = [Err], meta = #{}}.

el(Name, Attrs) -> el(Name, Attrs, []).

el(Name, Attrs, Children) ->
    {xmlel, Name, Attrs ++ [{<<"xmlns">>, ?NS_INVITES}], Children}.

get_attr(Key, Attrs) ->
    case lists:keyfind(Key, 1, Attrs) of
        {Key, Value} -> Value;
        false -> <<>>
    end.

bare_of(#jid{user = U, server = S}) ->
    string:lowercase(<<U/binary, "@", S/binary>>);
bare_of(_) ->
    <<>>.

bare_to_jid(Bare) ->
    case binary:split(to_bin(Bare), <<"@">>) of
        [User, Server] -> jid:make(User, Server, <<>>);
        _ -> jid:make(<<>>, <<>>, <<>>)
    end.

%% --- room affiliation ------------------------------------------------------

split_room(Room) ->
    case binary:split(norm_jid(Room), <<"@">>, [global]) of
        [Name, Service] -> {Name, Service};
        _ -> {<<>>, <<>>}
    end.

room_pid(Room) ->
    case split_room(Room) of
        {<<>>, _} -> {error, bad_room};
        {_, <<>>} -> {error, bad_room};
        {Name, Service} ->
            case catch mod_muc:find_online_room(Name, Service) of
                {ok, Pid} when is_pid(Pid) -> {ok, Pid};
                _ -> {error, room_offline}
            end
    end.

%% ejabberd 26.09 has no mod_muc_room:get_room_affiliation/2 (it raises
%% undef, verified against the 26.09 sources); the supported route is the
%% one ejabberd's own mod_muc_admin uses: fetch the room state with
%% get_state/1 and resolve the affiliation purely with get_affiliation/2,
%% which returns a bare affiliation atom. Older builds keep the direct
%% {ok, Aff} form, so fall back to it when the state route is unavailable.
room_affiliation(Pid, Jid) ->
    case catch mod_muc_room:get_state(Pid) of
        {ok, State} ->
            case catch mod_muc_room:get_affiliation(Jid, State) of
                Aff when is_atom(Aff) -> {ok, Aff};
                {Aff, _Reason} when is_atom(Aff) -> {ok, Aff};
                _ -> room_affiliation_legacy(Pid, Jid)
            end;
        _ -> room_affiliation_legacy(Pid, Jid)
    end.

room_affiliation_legacy(Pid, Jid) ->
    case catch mod_muc_room:get_room_affiliation(Pid, Jid) of
        {ok, Aff} when is_atom(Aff) -> {ok, Aff};
        Aff when is_atom(Aff) -> {ok, Aff};
        _ -> {ok, none}
    end.

caller_affiliation(Room, From) ->
    case room_pid(Room) of
        {ok, Pid} -> room_affiliation(Pid, From);
        {error, _} = Err -> Err
    end.

%% Privileged = room owner/admin (by affiliation) or moderator (by role).
%% Moderator is a room role, not a MUC affiliation, so we resolve both from
%% the live room state when the room is online.
privileged(Room, From) ->
    case room_pid(Room) of
        {ok, Pid} ->
            case catch mod_muc_room:get_state(Pid) of
                {ok, State} ->
                    Aff = case catch mod_muc_room:get_affiliation(From, State) of
                        A when is_atom(A) -> A;
                        _ -> none
                    end,
                    Role = catch mod_muc_room:get_role(From, State),
                    (Aff =:= owner orelse Aff =:= admin) orelse (Role =:= moderator);
                _ ->
                    caller_affiliation(Room, From) =:= owner orelse caller_affiliation(Room, From) =:= admin
            end;
        {error, _} ->
            %% Room is offline (no active occupant process). Invite settings
            %% belong to the persistent room owner/admin, so read the stored
            %% affiliations instead of denying every operation in an empty
            %% channel/group.
            OfflineAff = offline_affiliation(Room, From),
            OfflineAff =:= owner orelse OfflineAff =:= admin
    end.

%% Affiliation from the persistent room options (mod_muc SQL backend stores
%% affiliations inside muc_room.opts). Works even when no room process is up.
offline_affiliation(Room, #jid{luser = U, lserver = S})
  when U =/= <<>>, S =/= <<>> ->
    case split_room(Room) of
        {Name, Service} when Name =/= <<>>, Service =/= <<>> ->
            case catch ejabberd_router:host_of_route(Service) of
                ServerHost when is_binary(ServerHost) ->
                    case catch mod_muc:restore_room(ServerHost, Service, Name) of
                        Opts when is_list(Opts) ->
                            Affs = case lists:keyfind(affiliations, 1, Opts) of
                                       {affiliations, A} when is_list(A) -> A;
                                       _ -> []
                                   end,
                            matching_affiliation(Affs, U, S);
                        _ -> none
                    end;
                _ -> none
            end;
        _ -> none
    end;
offline_affiliation(_Room, _From) ->
    none.

matching_affiliation(Affs, U, S) ->
    lists:foldl(
      fun({Key, Value}, Acc) ->
              case offline_key_matches(Key, U, S) of
                  true -> stronger_affiliation(affiliation_value(Value), Acc);
                  false -> Acc
              end;
         (_, Acc) -> Acc
      end, none, Affs).

offline_key_matches({KU, KS, _}, U, S) -> KU =:= U andalso KS =:= S;
offline_key_matches({KU, KS}, U, S) -> KU =:= U andalso KS =:= S;
offline_key_matches(_, _, _) -> false.

affiliation_value({Aff, _}) when is_atom(Aff) -> Aff;
affiliation_value(Aff) when is_atom(Aff) -> Aff;
affiliation_value(_) -> none.

stronger_affiliation(owner, _) -> owner;
stronger_affiliation(admin, owner) -> owner;
stronger_affiliation(admin, _) -> admin;
stronger_affiliation(member, owner) -> owner;
stronger_affiliation(member, admin) -> admin;
stronger_affiliation(member, _) -> member;
stronger_affiliation(_, Acc) -> Acc.

require_privileged(IQ, Room, From) ->
    case Room of
        <<>> -> iq_error(IQ, <<"bad-request">>, <<"bad_room">>);
        _ ->
            case privileged(Room, From) of
                true -> ok;
                false ->
                    case caller_affiliation(Room, From) of
                        {error, room_offline} ->
                            iq_error(IQ, <<"service-unavailable">>, <<"room_offline">>);
                        _ ->
                            iq_error(IQ, <<"forbidden">>, <<"forbidden">>)
                    end
            end
    end.

%% Reply approved only when the affiliation grant actually succeeded.
%% room_offline / grant_failed are retryable (idempotent redeem/approve
%% re-attempts the grant); outcast is terminal for this user.
grant_or_iq_error(IQ, Room, UserBare, UserJid, OkEl) ->
    case grant_member(Room, UserBare, UserJid) of
        ok -> iq_result(IQ, OkEl);
        {error, outcast} -> iq_error(IQ, <<"not-allowed">>, <<"outcast">>);
        {error, room_offline} -> iq_error(IQ, <<"service-unavailable">>, <<"room_offline">>);
        {error, _} -> iq_error(IQ, <<"service-unavailable">>, <<"grant_failed">>)
    end.

%% Grant member affiliation unless the user already outranks it; an outcast
%% is never silently re-admitted by a token.
grant_member(Room, UserBare, UserJid) ->
    case room_pid(Room) of
        {ok, Pid} ->
            Current = case room_affiliation(Pid, UserJid) of
                          {ok, Aff} -> Aff;
                          _ -> none
                      end,
            case Current of
                outcast -> {error, outcast};
                none ->
                    case catch mod_muc_room:change_item(Pid, UserJid,
                                                        affiliation,
                                                        member, <<>>) of
                        {ok, _} -> ok;
                        Other -> {error, Other}
                    end;
                _ -> ok
            end;
        {error, _} = Err -> Err
    end.

%% --- small helpers ---------------------------------------------------------

hex(Bin) -> string:lowercase(binary:encode_hex(Bin)).

int_bin(I) when is_integer(I) -> integer_to_binary(I);
int_bin(_) -> <<"0">>.

bool_bin(true) -> <<"1">>;
bool_bin(_) -> <<"0">>.

truthy(<<"1">>) -> true;
truthy(<<"true">>) -> true;
truthy(true) -> true;
truthy(_) -> false.

err_text(Reason) when is_atom(Reason) -> atom_to_binary(Reason);
err_text(Reason) when is_binary(Reason) -> Reason;
err_text(_) -> <<"invite_error">>.

clamp_int(Value, Min, Max) ->
    N = case catch binary_to_integer(to_bin(Value)) of
            I when is_integer(I) -> I;
            _ -> Min
        end,
    erlang:min(Max, erlang:max(Min, N)).

%% ---------------------------------------------------------------------------
%% ejabberdctl command wrappers
%% ---------------------------------------------------------------------------

create_invite_cmd(Room, Creator, Days, MaxUses, RequestNeeded) ->
    %% ejabberdctl rejects bare true/false for atom args; 1/0 is unambiguous.
    case create_invite(Room, Creator, Days, MaxUses, RequestNeeded =:= 1) of
        {ok, Token} -> {ok, binary_to_list(Token)};
        {error, Reason} -> {error, Reason}
    end.

revoke_invite_cmd(Token) ->
    case revoke_invite(Token) of
        ok -> ok;
        {error, Reason} -> {error, Reason}
    end.

list_invites_cmd(Room) ->
    Lines = [format_invite(R) || R <- list_invites(Room)],
    {ok, join_lines(Lines)}.

redeem_invite_cmd(Token, User, Room) ->
    case redeem_invite(Token, User, Room) of
        {ok, Status} -> {ok, Status};
        {error, Reason} -> {error, Reason}
    end.

approve_invite_cmd(Room, User) ->
    case approve_invite(Room, User) of
        ok -> ok;
        {error, Reason} -> {error, Reason}
    end.

reject_invite_cmd(Room, User) ->
    case reject_invite(Room, User) of
        ok -> ok;
        {error, Reason} -> {error, Reason}
    end.

pending_invites_cmd(Room) ->
    Lines = [format_pending(R) || R <- pending_invites(Room)],
    {ok, join_lines(Lines)}.

commands() ->
    [#ejabberd_commands{
        name = hg_invite_create,
        tags = [hg, invites],
        desc = "Create a server invite token for a room; returns the plaintext token once",
        module = ?MODULE,
        function = create_invite_cmd,
        args = [{room, string}, {creator, string}, {days, integer},
                {maxuses, integer}, {requestneeded, integer}],
        result = {invite_token, string}},
     #ejabberd_commands{
        name = hg_invite_revoke,
        tags = [hg, invites],
        desc = "Revoke an invite token (plaintext or its sha256 hex)",
        module = ?MODULE,
        function = revoke_invite_cmd,
        args = [{token, string}],
        result = {res, rescode}},
     #ejabberd_commands{
        name = hg_invite_list,
        tags = [hg, invites],
        desc = "List invite metadata for a room (token hashes only, never plaintext)",
        module = ?MODULE,
        function = list_invites_cmd,
        args = [{room, string}],
        result = {invites, string}},
     #ejabberd_commands{
        name = hg_invite_redeem,
        tags = [hg, invites],
        desc = "Redeem a token for a user; returns approved or pending",
        module = ?MODULE,
        function = redeem_invite_cmd,
        args = [{token, string}, {user, string}, {room, string}],
        result = {status, atom}},
     #ejabberd_commands{
        name = hg_invite_approve,
        tags = [hg, invites],
        desc = "Approve a pending redemption (caller also grants MUC membership)",
        module = ?MODULE,
        function = approve_invite_cmd,
        args = [{room, string}, {user, string}],
        result = {res, rescode}},
     #ejabberd_commands{
        name = hg_invite_reject,
        tags = [hg, invites],
        desc = "Reject a pending redemption and refund its use",
        module = ?MODULE,
        function = reject_invite_cmd,
        args = [{room, string}, {user, string}],
        result = {res, rescode}},
     #ejabberd_commands{
        name = hg_invite_pending,
        tags = [hg, invites],
        desc = "List pending redemptions for a room",
        module = ?MODULE,
        function = pending_invites_cmd,
        args = [{room, string}],
        result = {pending, string}}].

%% ---------------------------------------------------------------------------
%% Helpers
%% ---------------------------------------------------------------------------

gen_token() ->
    string:lowercase(binary:encode_hex(crypto:strong_rand_bytes(16))).

hash_token(Token) when is_binary(Token) ->
    crypto:hash(sha256, Token).

lookup_invite(Token) when is_binary(Token) ->
    case mnesia:dirty_read(hg_invite, hash_token(Token)) of
        [Rec] -> {ok, Rec};
        [] -> lookup_invite_by_hash_hex(Token)
    end.

lookup_invite_by_hash_hex(Token) ->
    case catch binary:decode_hex(Token) of
        Hash when is_binary(Hash), byte_size(Hash) =:= 32 ->
            case mnesia:dirty_read(hg_invite, Hash) of
                [Rec] -> {ok, Rec};
                [] -> none
            end;
        _ -> none
    end.

format_invite(#hg_invite{token_hash = Hash, creator = Creator,
                         created = Created, expires_at = Expires,
                         max_uses = MaxUses, uses = Uses,
                         revoked = Revoked, request_needed = Req}) ->
    lists:flatten(io_lib:format(
        "hash=~s creator=~s created=~p expires=~p maxuses=~p uses=~p revoked=~p requestneeded=~p",
        [string:lowercase(binary:encode_hex(Hash)), to_list(Creator),
         Created, Expires, MaxUses, Uses, Revoked, Req])).

format_pending(#hg_invite_redemption{key = {_Room, User}, token_hash = Hash,
                                     at = At}) ->
    lists:flatten(io_lib:format("user=~s hash=~s at=~p",
                                [to_list(User),
                                 string:lowercase(binary:encode_hex(Hash)), At])).

join_lines([]) -> "";
join_lines(Lines) -> string:join(Lines, "\n").

to_bin(V) when is_binary(V) -> V;
to_bin(V) when is_list(V) -> unicode:characters_to_binary(V);
to_bin(_) -> <<>>.

to_list(V) when is_binary(V) -> binary_to_list(V);
to_list(V) when is_list(V) -> V;
to_list(_) -> "".

norm_jid(V) ->
    string:lowercase(string:trim(to_bin(V))).
