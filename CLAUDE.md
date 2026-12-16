# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

Family chat for 6 people: Android app (Kotlin, Jetpack Compose) + one Yandex Cloud function. Users are non-technical family members; UI text is Russian, addressing the user as «ты».

## Working rules

- Plan first, then code: propose a plan and wait for approval before implementing non-trivial changes.
- Never commit (or push/tag) without being asked.

## Commands

No tests or linters exist. Verify changes by building.

Android (run from `android/`; the JDK, SDK and Gradle live in the gitignored `.tools/`, nothing is installed system-wide):

```powershell
$env:JAVA_HOME = "C:\OSPanel\home\home-chat\.tools\jdk-17.0.20.1+1"
.\gradlew.bat assembleRelease    # -> app/build/outputs/apk/release/app-release.apk
.\gradlew.bat installDebug       # onto a USB-connected phone (adb is in .tools/sdk/platform-tools)
```

Release (users get the update through the in-app updater):

```bash
git tag v1.3 && git push origin v1.3   # .github/workflows/release.yml builds, signs, publishes
```

Backend deploy and admin (from the repo root; `yc` is in `.tools/yc`, Python with firebase-admin and boto3 in `.tools/venv`):

```powershell
powershell -ExecutionPolicy Bypass -File cloud\deploy.ps1    # new version of the "api" function
$env:PYTHONUTF8 = "1"; $env:SA_PATH = (Get-Item *firebase-adminsdk*.json).FullName
.tools\venv\Scripts\python server\api\admin.py list       # or: pin <name> <pin> | setup server\members.json | rules server\firestore.rules
```

The old VPS backend (ssh alias `justhost`, dir `/opt/home-chat`) only serves app versions before 2.0.

## Architecture

**Firestore is the database; Yandex Cloud only does what the free Firebase plan can't** (file storage, sending FCM pushes). The app talks to Firestore directly for all messaging.

- **Auth**: each member is a Firebase email/password account (`memberN@home-chat.family`, password = PIN), created by `server/api/admin.py`, which also sets the custom claim `family: true`. Both `firestore.rules` and the function's `require_member()` check that claim; the function takes the Firebase ID token in `X-Firebase-Token` (Yandex Cloud strips `Authorization`).
- **Firestore layout**: `users/{uid}` (name, color, order, fcmTokens); `chats/{id}` with `members`, `lastMessage`, `readBy{uid: timestamp}`; `chats/{id}/messages/{id}`. The group chat id is `family`; direct chats are `dm_<uidA>_<uidB>` (sorted) and are created lazily by the batch that writes their first message (hence `getAfter` in the rules). Read receipts are just `readBy` timestamps compared with `createdAt`.
- **Sending** (`data/Repo.send`): one batch writes the message and the chat summary, then `push/NotifyWorker` (WorkManager, so it survives the app closing) calls the function's `POST ?do=notify`, which reads the message from Firestore and sends FCM to the other members. `push/PushService` shows the notification unless that chat is open (`App.openChatId`).
- **Attachments** (`data/Outbox`): images are compressed and videos get a thumbnail on the phone, then `POST ?do=upload` checks the size (50 MB per file) and returns a presigned form the phone posts the file with, straight to the bucket (functions can't take bodies over 3.5 MB). The message stores a `FileRef` with the object path; objects are publicly readable by their random path, listing is closed. Before each upload the function deletes the oldest attachments once the bucket would pass 850 MB (down to 750 MB); the bucket itself refuses more than 1 GB, which is the free tier.
- **Backend** (`cloud/`): one Python function `api` (`function/index.py`), actions in `?do=`. `deploy.ps1` bundles it with the Firebase key and `cloud/storage.json` (static key of a service account that can only access the bucket). `server/` is the old VPS backend for app versions before 2.0, plus `admin.py` and `firestore.rules`, which are still in use.
- **Avatars**: the app crops to a 512px square WebP (`ui/ProfileScreen`) and sends it to `POST ?do=avatar`; the function keeps it in `avatars/<uid>/` in the bucket (excluded from the cleanup) and writes `users/{uid}.avatar` itself via the Admin SDK, so the client never writes that field.
- **Custom contact names**: stored in `users/{uid}/private/contacts` (`names: {uid: name}`), readable only by the owner. `MainViewModel.members` applies them, so every screen shows them; `Member.realName` keeps the original. `data/NicknameCache` mirrors them in SharedPreferences for push notifications, which are built from the server payload (`senderId`) without Firestore.
- **Manual "unread" mark**: `users/{uid}/private/state` (`unread: {chatId: true}`), never via `readBy` (that would undo the sender's read ticks). `MainViewModel.entries` merges it into `unread`; opening the chat clears it.
- **Images**: compressed on the phone to WebP 80%, long side ≤ 1920px (`Media.compressImage`); only that copy is uploaded. GIFs and undecodable images are sent as files.
- **Server address** (`data/ServerConfig`): `api` (function URL) and `files` (bucket URL) are read at startup (and when the login screen can't reach the function) from `server.json` on GitHub raw, cached in SharedPreferences; `BuildConfig.API`/`FILES` are only the first-run defaults. Messages store paths only, so old files survive a move. `MainActivity` re-keys the UI when an address changes. The `server` key is the old VPS, read only by app versions before 2.0.
- **Updates** (`data/Updater`, `ui/UpdateDialog`): on start the app fetches `releases/latest/download/version.json` from the public GitHub repo and offers `HomeChat.apk` if its `versionCode` is newer.
- **UI**: single activity with Compose Navigation (`ui/MainActivity`), one shared `MainViewModel`. Every color comes from `ui/Theme.kt`: a fixed brand palette (blue→violet `BrandGradient`, no dynamic color) plus `LocalChatColors` for chat-only colors (bubbles, background). Don't hardcode colors in screens.

## Constraints

- `versionCode` = git commit count (`build.gradle.kts`), so it grows by itself; CI needs `fetch-depth: 0`. Never set it by hand.
- Never change `applicationId` or the signing key (`android/homechat.jks`, gitignored, also stored in GitHub Secrets): installed apps would refuse the update. Debug builds use a different key and can't install over the release build.
- Gitignored secrets: `homechat.jks`, `keystore.properties`, `*firebase-adminsdk*.json` / `service-account.json`, `cloud/storage.json`, `server/members.json`, `PIN-коды.txt`. `android/app/google-services.json` is committed on purpose: it's the public client config.
- Everything in Yandex Cloud must stay within the free tier (1 GB stored, 100 GB egress, 10,000 writes/lists a month).
- The VPS also runs the owner's other services: touch only the chat containers in `/opt/home-chat`.
