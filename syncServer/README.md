# NewPipe sync server

Keeps the online profile (subscriptions, bookmarked and own playlists) of NewPipe Sync and the Windows app.
Plain Node.js 22.13 or newer, no packages to install: HTTP, SQLite and the password hashing come with Node.
It uses about 70 MB of memory.

```sh
node src/main.mjs                    # start, listens on 127.0.0.1:8787
node src/main.mjs add-user NAME      # also set-password NAME, delete-user NAME
npm test                             # or: node --test "test/*.test.mjs"
docker compose -f docker/compose.yaml up -d --build
```

Settings are environment variables, see `node src/main.mjs --help`. Never make the port reachable from the
internet; use `tailscale serve --bg 8787` for your other devices, the Android app needs HTTPS.

For devices in the home network without Tailscale, set `NEWPIPE_SYNC_LAN_PORT=8788`. This port is encrypted with
a certificate the server makes for itself (`lan-certificate.json` in the data folder). In the Android app, enter the
address of the computer, such as `192.168.178.20`. The app shows a check code at the first sign-in, which has to be
the one the server prints when it starts, and accepts only this server afterwards. Do not forward the port in the
router.

The interface, the database (`sync.db`) and the password format are the same as those of the earlier Kotlin
server, so its data can be used as it is. The apps merge, the server only keeps revisions: an upload is
refused with 409 unless it builds on the newest revision, and the last 50 revisions are kept.

| Request | Body | Answer |
|---|---|---|
| `GET /api/v1/status` | | `{name, version, registrationOpen}` |
| `POST /api/v1/register`, `/login` | `{username, password, device}` | `{username, token}` |
| `POST /api/v1/logout` | | 204 |
| `GET /api/v1/profile` | | `{revision, profile}` |
| `PUT /api/v1/profile` | `{baseRevision, device, profile}` | `{revision, createdAt, device, subscriptions, playlists}`, 409 |
| `GET /api/v1/history` | | the same for each kept revision, newest first |
| `POST /api/v1/restore` | `{revision, device}` | the new revision |

All but status and register/login need `Authorization: Bearer TOKEN`. The profile model is
`syncCore/src/main/kotlin/net/newpipe/sync/SyncModel.kt`; `src/profile.mjs` reads it the same way.
