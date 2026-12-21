%% mod_muc.hrl — CI-only stub.
%%
%% ejabberd ships this header with its source, not with the installed ebin.
%% This copy carries only the records mod_hg_room_events reads, so its beam
%% can be compiled (syntax and field names) in CI. The beam built against
%% this stub is NOT deployed: the check output goes to check-beams/.
-record(muc_online_users, {us, room, host, resource}).
