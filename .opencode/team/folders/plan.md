# Plan: Chat folders — finish to the end (Telegram-style)

Status: in_progress
Base commit: 256cb529 (feat(folders)), build-2245 tested on emulator.

Goal / DoD:
- T1 Drag-and-drop reorder of folders in FoldersActivity (arrows kept as accessible fallback). [done]
- T2 Tab switch animation (slide/fade) + pill entry animation in ChatsActivity. [done]
- T3 Cross-review of folders feature (client + server) by reviewer. [done — 5 P1 + 9 P2, fixed]
- T4 Integrate, unit tests + server tests, CI build (GitHub Actions only), push main. [done — build 2254]
- T5 Emulator verification: archive tab, drag-and-drop, second-device sync, regression. [done on Codespace emulator, fresh device pull + push sync]
- T6 Final report. [done]

Assumptions: category filter already fully replaced; arrows are the accessible fallback for reorder.
Blocks:
- W1 frontend-coder -> T1 (FoldersActivity.java only)
- W2 frontend-coder -> T2 (ChatsActivity.java only)
- W3 reviewer -> T3 (read-only, writes report)
