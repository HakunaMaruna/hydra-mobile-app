# Folder sync requirements (Hydra chat folders)

Current state: chat folders are **local-only**. `ChatFolders` stores per-chat
folder assignment (`K_ASSIGN`), archived chats (`K_ARCHIVED`), favorites
(`K_FAVORITES`, message-ids), and user folder names (`K_FOLDERS`) in Android
`SharedPreferences`. They are not synchronized between devices and are not stored
in ejabberd.

## What is needed for cross-device folder synchronization

1. **Choose server format.** Prefer XEP-0402 Bookmarks / MUC Bookmarks
   (`urn:xmpp:bookmarks:1`, PubSub node `urn:xmpp:bookmarks:1`, or ejabberd
   supported `storage:bookmarks` / `storage:bookmarks` private XML fallback).
   Define how private chat bookmarks + `conference` rooms map to HG `peer`.
2. **Custom fields for HG folders.** Bookmarks standard fields may not include
   arbitrary folders. Options: per-folder bookmarks + `tags`, custom private PEP
   node, or ejabberd `mod_private`, or a server `hg_folders` REST API. Preserve
   `ChatFolders.folderName`, `folderOf`, `assign`, `remove`, `archived`,
   `isArchived`, `setArchived`, `isFavorite`, `toggleFavorite`.
3. **Sync model.** Local `SharedPreferences` cache + server source of truth,
   versioning `rev`, `updated_at`, `device_id`, `etag`, tombstones, conflict
   resolution `last-write-wins` or per-field merge. Sync on login, `XmppForegroundService`,
   connect, app start, `PubSub` event. Keep offline queue + retry. Do not leak
   folder names/archived JIDs to other users; server must only expose own data.
4. **Ejabberd requirements.** `mod_pubsub`, `mod_private`, `mod_mam`, `muc`,
   `muc_admin`, `register`, `auth`; ACL restricts PubSub own node; backups;
   migration of existing `SharedPreferences`. No new server API names until
   verified against ejabberd docs.
5. **UI semantics.** `ChatsActivity`, `renderFolderStrip`, `FOLDER_ARCHIVED`,
   `selectedFolder`, `showFolderPicker`, `promptNewFolder`, `ChatFolders`. Keep
   folder order stable. `archived`. `ChatFolders`. 
6. **Message favorites.** `K_FAVORITES` message-ids need separate sync; not
   automatically covered by chat-folder bookmarks.
7. **Tests.** Two+ test accounts `alice`,`bob`. Local persistence. Offline
   edits. Conflict. Re-login. Reinstall. New device. Empty channel. Shop.
   Direct/group/channel. Archived + folder membership interaction. Relogin
   `ChatStore`. `apply`. `Room`. 

**Server DNS note.** Server `194.226.187.109`. Panel domain `xmpp` `ejabberd`
is separate from chat domain `localhost`; don't change chat XMPP host while
working on folder sync.
