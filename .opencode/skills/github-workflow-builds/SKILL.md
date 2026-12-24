---
name: github-workflow-builds
description: Hydra Android builds are produced ONLY by the GitHub Actions workflow build-apk.yml on push to main. Use whenever building APKs, shipping a test build, or verifying that clients receive updates.
---

# Builds: GitHub workflow only (mandatory)

- NEVER build APKs locally: no `./gradlew assemble*` deploys, no manual
  `-Pvc` numbers, no hand-uploads to landing/backup. Local builds were
  retired 2026-12-15 because they raced the CI version counter and the
  backup mirror.
- Ship by committing to `main` and pushing. Only `main` publishes the
  update channel (`apk-latest` and `build-<run>`); pushes to other branches
  build and upload Actions artifacts only. The `build-apk` workflow
  runs `:app:assembleDebug -Pvc=<run_number>` and publishes:
  - release `build-<run>` with `app-alice-<run>.apk`,
    `app-bob-<run>.apk`, `app-hydra-beta-<run>.apk`, `latest.json`;
  - the `apk-latest` prerelease (manifest + debug APKs).
- `versionCode` for alice/bob/hydra-beta is the workflow run number.
  Beta `versionName` stays on the release line (currently `1.0.7`).
- After push: wait for the Actions run, verify `build-<run>` assets,
  then confirm the backup mirror picked it up
  (`https://backup.h2onetwork.pro/updates/latest.json`, flavors
  alice/bob/hydra-beta). The mirror cron (`sync-updates.py` on
  hydra-backup, every 15 min) is downgrade-guarded; run it by hand over
  ssh if immediacy matters.
- Landing `/apk/` copies are deprecated. Do not hand-update them;
  clients update via the backup/GitHub manifests.
- The public `hydra` flavor is separate: cut a `vX.Y.Z` GitHub release
  with `hydra-<version>.apk` asset; the release bot announces it and
  the app follows GitHub releases by semver.
- Server code deploys (admin API, BotFather) are not builds: keep the
  ssh backup + compile + restart + health-check procedure.

## Verifying notifications after a push

- Install the new CI build, grant POST_NOTIFICATIONS when prompted.
- From a second account send a message: expect a heads-up
  notification with the sender's photo and text.
- Tap it: the exact chat must open (also when another chat was
  already open). See `docs/NOTIFICATIONS.md` for troubleshooting.
