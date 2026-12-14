# Unified Modals Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make message context menu Telegram-like (existing actions only) and unify all modals/menus/bottom sheets to one Hydra style.

**Architecture:** Add shared modal styling helpers/resources (`ModalUi`, drawable/style/dimens tokens) and a dedicated `MessageActionSheet` for the message long-press menu. Migrate existing PopupWindow/AlertDialog/BottomSheet call sites to these helpers/layout tokens without changing business logic.

**Tech Stack:** Android Java (View system), XML layouts/drawables/styles, existing PopupWindow/AlertDialog/BottomSheetDialog.

**Spec:** `docs/plans/2026-12-08-unified-modals-design.md`

## Global Constraints
- Keep brand colors/icons/borders (`@color/hg_*`, `@drawable/island_bg` semantics, existing icons). No reactions/plugins.
- Message menu must include read/status time line: outgoing `Прочитано/Доставлено/Отправлено в HH:mm` (`Msg.status`, `Msg.timestamp`), incoming `Получено в HH:mm`.
- Blur fallback: scrim + translucent card; no mandatory platform blur.
- No XMPP/storage behavior changes. Keep key view IDs used by handlers.
- Build/test via GitHub Actions workflow; provide APK links.

## Review Focus
- Long-press near screen top/bottom: menu should stay on-screen (flip above/below anchor), no crash.
- Delete action still works and uses danger styling (not default text color).
- Forward/save hidden cases remain (`protectedChannel`, no media) without layout gaps.
- Dark/light theme: text/icons remain readable on `hg_surface` with `hg_outline`.
- Existing AlertDialog flows (retry/delete/account/share) still trigger same actions.

---

### Task 1: Shared modal tokens/helpers

**Files:**
- Modify: `app/src/main/res/values/dimens.xml`
- Modify: `app/src/main/res/values/colors.xml` (only if missing scrim token; prefer existing)
- Modify: `app/src/main/res/values/styles.xml`
- Create: `app/src/main/res/drawable/bg_app_modal.xml`
- Create: `app/src/main/res/drawable/bg_app_bottom_sheet.xml`
- Create: `app/src/main/res/anim/modal_in.xml`, `app/src/main/res/anim/modal_out.xml` (or style anim)
- Create: `app/src/main/java/com/haligali/messenger/ui/modal/ModalUi.java`
- Modify: `app/src/main/java/com/haligali/messenger/ui/PopupKit.java`

- [ ] **Step 1: Add/confirm tokens**
  Add dimens: `hg_menu_radius=18dp`, `hg_menu_stroke=1dp`, `hg_menu_row_h=52dp`, `hg_menu_icon=24dp`, `hg_menu_pad_h=16dp`, `hg_menu_icon_gap=12dp`, `hg_menu_quick_icon=24dp`. Add color `hg_scrim=#66000000` if needed.

- [ ] **Step 2: Add shared drawables/styles**
  `bg_app_modal` uses `@color/hg_surface`, `1dp @color/hg_outline`, radius token. `bg_app_bottom_sheet` same with top corners rounded. Add popup animation style `HgPopupAnimation`.

- [ ] **Step 3: Implement `ModalUi` helpers**
  Signatures in `com.haligali.messenger.ui.modal.ModalUi`:
  - `static int dp(Context c, int v)`
  - `static int menuWidthPx(Context c)` (min 240dp, max 65% screen width, cap 320dp)
  - `static void styleCard(View card)`
  - `static PopupWindow showAnchoredPopup(View anchor, View content, int preferredWidthDp, boolean dimBackground)`
  - `static void dismissWithDim(PopupWindow popup)`
  - `static void bindHapticTap(View v, Runnable action)`
  - `static String statusLine(Context c, Msg msg)` (uses `msg.outgoing`, `msg.status`, `msg.timestamp`)

- [ ] **Step 4: Wire PopupKit to shared animation**
  Keep `close()` behavior; add optional `apply(...)` for animation/elevation/background defaults.

- [ ] **Step 5: Commit**
  `git add ... && git commit -m "ui: add shared modal style tokens and helpers"`

### Task 2: Telegram-style message context menu

**Files:**
- Create: `app/src/main/res/layout/msg_action_row.xml` (or reuse updated `menu_row.xml`)
- Modify: `app/src/main/res/layout/msg_context_menu.xml`
- Modify: `app/src/main/res/layout/delete_msg_menu.xml`
- Create: `app/src/main/java/com/haligali/messenger/ui/modal/MessageActionSheet.java`
- Modify: `app/src/main/java/com/haligali/messenger/ui/ChatKitChatActivity.java`
- Modify: `app/src/main/java/com/haligali/messenger/ui/MessageAdapter.java` (pass anchor view to action callback)

- [ ] **Step 1: Update menu layout structure**
  `msg_context_menu.xml`: vertical container; info header (icon+text+divider, non-clickable); main action rows (existing IDs kept: `actionReply/actionPin/actionCopy/actionSelect/actionForward/actionFavorite/actionSave/actionJumpFirst/actionDelete`); bottom quick-action row (`quickReply/quickCopy/quickDelete/quickEdit` where applicable). No reactions/plugins.

- [ ] **Step 2: Change callback to include anchor**
  `MessageAdapter.ActionListener.onMessageAction(Msg msg, View anchor)` (or overload). Update adapter long-click and `ChatKitChatActivity`.

- [ ] **Step 3: Implement `MessageActionSheet.show(...)`**
  Signature: `static void show(Activity activity, View anchor, View root, Msg msg, boolean protectedChannel, boolean favorite, boolean pinned, Callbacks cb)`.
  Positions near anchor (below/above), applies scrim, scale+fade animation, haptics. Wires existing IDs.

- [ ] **Step 4: Replace center popup in `ChatKitChatActivity.showMessageActions`**
  Use `MessageActionSheet`; keep existing action handlers (`setReply`, copy, forward, favorite, save, jumpToFirstMessage, confirmDeleteMessage`).

- [ ] **Step 5: Restyle delete confirmation**
  Make delete menu same card style/tokens; keep `actionDeleteLocal/actionDeleteAll`.

- [ ] **Step 6: Manual smoke check by source + compile in CI**
  Ensure IDs unchanged and no missing imports.

- [ ] **Step 7: Commit**
  `git commit -m "ui: redesign message context menu"`

### Task 3: Migrate remaining popups/menus

**Files:**
- Modify: `app/src/main/java/com/haligali/messenger/ui/ChatKitChatActivity.java` (attach/send photo/forward picker)
- Modify: `app/src/main/java/com/haligali/messenger/ui/ChatsActivity.java`
- Modify: `app/src/main/java/com/haligali/messenger/ui/ChannelSettingsActivity.java`
- Modify: `app/src/main/res/layout/attach_menu.xml`
- Modify: `app/src/main/res/layout/chat_context_menu.xml`
- Modify: `app/src/main/res/layout/new_chat_menu.xml`
- Modify: `app/src/main/res/layout/confirm_delete_menu.xml`
- Modify: `app/src/main/res/layout/dialog_list_menu.xml`
- Modify: `app/src/main/res/layout/dialog_send_photo.xml`
- Modify: `app/src/main/res/layout/dialog_caption.xml`
- Modify: `app/src/main/res/layout/dialog_new_chat.xml`
- Modify: `app/src/main/res/layout/dialog_input_name.xml`
- Modify: `app/src/main/res/layout/dialog_channel_invite.xml`
- Modify: `app/src/main/res/layout/dialog_downloads.xml`
- Modify: `app/src/main/res/layout/dialog_download_progress.xml`
- Modify: `app/src/main/res/layout/menu_row.xml`, `app/src/main/res/layout/menu_section.xml`, `app/src/main/res/layout/menu_divider.xml`

- [ ] **Step 1: Normalize layout tokens**
  Apply shared radius/padding/row-height/icon-size/text colors/stroke via resources.

- [ ] **Step 2: Replace ad-hoc PopupWindow setup with ModalUi defaults**
  Use `ModalUi.showAnchoredPopup` / shared styling where appropriate; keep dismiss + haptic.

- [ ] **Step 3: Keep behavior unchanged**
  Do not alter callback actions, only container style/placement/animation.

- [ ] **Step 4: Commit**
  `git commit -m "ui: unify popup menus and dialog layouts"`

### Task 4: Migrate AlertDialogs and BottomSheet

**Files:**
- Create: `app/src/main/java/com/haligali/messenger/ui/modal/AppDialogs.java`
- Modify: `app/src/main/java/com/haligali/messenger/ui/ChatKitChatActivity.java`
- Modify: `app/src/main/java/com/haligali/messenger/ui/ChatsActivity.java`
- Modify: `app/src/main/java/com/haligali/messenger/ui/ChannelSettingsActivity.java`
- Modify: `app/src/main/java/com/haligali/messenger/ui/SettingsActivity.java`
- Modify: `app/src/main/java/com/haligali/messenger/ui/ShareActivity.java`
- Modify: `app/src/main/java/com/haligali/messenger/ui/PetSettingsActivity.java`
- Modify: `app/src/main/java/com/haligali/messenger/ui/PetCardDialog.java`
- Create/Modify: `app/src/main/res/layout/dialog_confirm_app.xml` (shared confirm layout) as needed

- [ ] **Step 1: Add AppDialogs helper**
  Shared builder for confirm/info dialogs using common card layout (`bg_app_modal`), title/body typography, right-aligned buttons, primary button brand color, danger button when requested.

- [ ] **Step 2: Migrate AlertDialog call sites**
  Replace local `AlertDialog.Builder` styling only; preserve titles/messages/actions.

- [ ] **Step 3: Align PetCardDialog bottom sheet**
  Apply top-rounded bg, handle, same stroke/bg/padding tokens.

- [ ] **Step 4: Commit**
  `git commit -m "ui: unify alert dialogs and bottom sheet"`

### Task 5: Verify and ship

**Files:**
- Modify: `docs/plans/2026-12-08-unified-modals-design.md` (status/checklist notes if needed)

- [ ] **Step 1: Static checks**
  Run: `git diff --check` and targeted `rg` for old duplicated popup styling where replaced.

- [ ] **Step 2: Push branch and run CI**
  Push feature branch, watch GitHub Actions `build-apk` run.

- [ ] **Step 3: Confirm APK links**
  Collect release/debug APK URLs from workflow/release and report full links.

- [ ] **Step 4: Final report**
  List changed modals/menus, what changed, CI run, APK links, and manual checklist (dark/light, small/large, top/bottom message).
