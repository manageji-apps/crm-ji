# CRM Ji mobile app (Flutter)

Tasks (with offline editing), leads (cached, read only) and support tickets (online) for people who work away from a desk.
It talks to the same backend as the web app (`crm-backend`, default `http://localhost:8095`).

## What it does

| Area | Works offline? | Notes |
|---|---|---|
| Sign in | no | Server address, e-mail, password. The session survives an app restart (tokens in secure storage). |
| Tasks | **yes** | Your own tasks: create, edit, complete. Changes are applied on the phone at once and queued. |
| Leads | read only | Up to 200 of your open leads are cached for lookup and search. Edit them in the web app. |
| Tickets | no | Listed and answered online only; the screen says so when there is no connection. Replies are never queued. |
| Account | - | Last sync, unsent changes, retention period, and "Sign out and erase data". |

The permission list from the server decides which tabs exist (a user without `lead.read` has no Leads tab).

## How offline works (SRS 5.18)

* **One queued change per task.** A second edit is merged into the first, so the server sees a single operation per task.
* **Safe to retry.** Every change has an id generated on the phone; the server remembers it, so if an answer is lost and the phone sends the change again, nothing is applied twice.
* **No silent overwrites.** A change made on an old version comes back as a *conflict*. The task shows a warning, a banner says how many changes need a decision, and the review screen shows "your change" and "on the server now". The user picks **Keep mine** (sent again against the version they have now seen) or **Use the server's**. Nothing is chosen automatically.
* **Refusals are visible.** A change the server rejects (validation, permission, task gone) is listed until dismissed.
* **Honest banner.** Offline, waiting, conflicts, refused changes, expired session and expired cache are each shown as such.
* **Encrypted at rest.** Cached tasks, leads and the queue are stored as one AES-256-GCM file. The key lives in the platform secure store (Android Keystore / iOS Keychain), not next to the data. A damaged or tampered file fails authentication and is reported; it is not trusted.
* **Expiry and logout.** Cached data that has not been refreshed within the server's retention period (7 days) is removed on the next start; unsent changes are kept so work is not lost. Signing out erases the cache, the queue and the key. Data belonging to a different user is destroyed, never shown.

Server side: `GET /api/v1/sync/pull`, `POST /api/v1/sync/push` (see `crm-documentation/api/openapi.json`).

## Run it

```powershell
# backend + web as usual (crm-deployment\scripts), then, from this folder:
C:\Users\ManageJi\develop\flutter\bin\flutter pub get
flutter run -d chrome          # or: flutter run -d <android device / emulator>
```
Default server address: `http://localhost:8095` (Android emulator: `http://10.0.2.2:8095`). It can be changed on the sign-in screen.
Use `https://` for anything beyond local development; Android blocks plain `http://` in release builds.

## Android build notes
* `flutter doctor --android-licenses` fails with "Java version 17 or higher is required" on JDK 21 builds whose version string is just `21`. Set `SKIP_JDK_VERSION_CHECK=1` for that command (and for `flutter build apk`); also `flutter config --jdk-dir <your JDK 17+>`.
* Debug builds allow plain `http://` (for `http://10.0.2.2:8095`); release builds are https only. The internet permission is in the main manifest.

## Tests

```powershell
flutter analyze
flutter test                      # 27 tests: vault, sync engine, screens (network replaced)
flutter test --tags live          # 1 test against the RUNNING backend (own tenant): offline -> lost answer -> retry -> conflict -> erase
flutter build web                 # then, for the browser journey: serve build\web on :3000 and run crm-tests\e2e\mobile.spec.ts
```

## Known limits (honest list)

* **Verified on:** unit and widget tests, one live test against the real backend, and the web build driven by Playwright. The Android debug APK builds (`flutter build apk --debug`), but the app has **not been run on a phone or emulator** (none is installed here), and there is no Mac for iOS.
* **Windows desktop build fails on this machine** (`atlstr.h` not found): the Visual Studio "C++ ATL" component is missing and the secure-storage plugin needs it. Install that component to build for Windows.
* **Web build:** the secure store is the browser's local storage (encrypted with WebCrypto by the plugin), which is weaker than a phone Keystore. Use the web build for testing only.
* Offline scope is deliberately small (own tasks only). Lead edits, notes, call logging, ticket replies, attachments, push notifications, biometric unlock and background sync are not built; sync runs while the app is open (every minute, on resume, and on "Sync now").
* Conflict handling is per task (whole change kept or dropped), there is no field-by-field merge screen.
* Pull sends a full snapshot (at most 500 tasks and 200 leads), not deltas. A task you have no change for is replaced by the server version; there is no tombstone list, a task removed on the server simply disappears.
* Time zones: due dates are stored in UTC and shown in the phone's local time.
