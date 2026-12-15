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
         pending_invites_cmd/1]).

%% Copied verbatim (field order is the tuple layout) from
%% ejabberd-26.9.0/include/ejabberd_commands.hrl so this module compiles
%% with a plain OTP toolchain (GitHub Actions), without ejabberd headers.
-record(ejabberd_commands,
        {name, tags = [], desc = "", longdesc = "", version = 0, note = "",
         weight = 1, module, function, args = [], policy = restricted,
         access = [], definer = unknown, result = {res, rescode},
         args_rename = [], args_desc = none, result_desc = none,
         args_example = none, result_example = none}).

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
    ok.

stop(Host) ->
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
        ok -> {ok, done};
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
        ok -> {ok, done};
        {error, Reason} -> {error, Reason}
    end.

reject_invite_cmd(Room, User) ->
    case reject_invite(Room, User) of
        ok -> {ok, done};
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
