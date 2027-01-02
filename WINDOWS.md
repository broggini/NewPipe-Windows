# NewPipe for Windows with an online profile

A personal fork of [NewPipe](https://github.com/TeamNewPipe/NewPipe) (GPL-3.0) with three parts. After
`build.ps1` they are in the folder `dist`:

| Part | File | Needs |
|---|---|---|
| Windows app | `dist\NewPipe\NewPipe.exe` | [VLC](https://www.videolan.org) (64 bit) for playback; FFmpeg and Node.js for downloads |
| Android app "NewPipe Sync" | `dist\NewPipe-Sync.apk` | Android 6 or newer, can be installed next to the original |
| Sync server | `dist\sync-server` | Node.js 22.13 or newer, or Docker; Tailscale for other devices |

All three can also be downloaded ready to use from the
[releases](https://github.com/broggini/NewPipe-Windows/releases) (`windows-v...` and `android-v...`).

The commands below are meant for PowerShell in the folder of this project.

## Setting up the online profile

1. Start Docker Desktop, then the server:

   ```powershell
   docker compose -f dist\sync-server\docker\compose.yaml up -d --build
   ```

   It starts again by itself together with Docker Desktop. Without Docker, Node.js runs it directly:
   `node dist\sync-server\src\main.mjs` (the data goes into the folder `data` next to where you start it).

2. In the Windows app, open **Settings › Online profile**, enter `http://localhost:8787`, a username and a
   password of at least 8 characters, and choose **Create account**. After that, nobody else can create one.

3. Make the server available to your other devices. Only devices in your Tailscale network can reach it:

   ```powershell
   tailscale serve --bg 8787
   ```

   The command prints an address such as `https://computer.tailnet.ts.net`. If it asks for it, allow HTTPS
   certificates for your network in the Tailscale console.

4. Install `NewPipe-Sync.apk` on Android. To take over what you have in NewPipe there: export it with
   **Settings › Backup and restore › Export database** in the old app, and import the file in the new one.
   Then sign in under **Settings › Online profile** with the `https://` address. Android refuses
   unencrypted addresses.

A device in the home network, such as a TV, does not need Tailscale if the server listens there as well: see
`NEWPIPE_SYNC_LAN_PORT` in [syncServer/README.md](syncServer/README.md).

For the Windows Subsystem for Android, switch on developer mode in its settings, then:

```powershell
adb connect 127.0.0.1:58526
```

```powershell
adb -s 127.0.0.1:58526 install dist\NewPipe-Sync.apk
```

## What is synced

Subscriptions, your own playlists and bookmarked playlists, a few seconds after every change and every five
minutes while an app is open. Changes made on two devices at the same time are combined. Watch history,
channel groups, the order of the playlist overview and the settings stay on each device.

The server keeps the last 50 versions of the profile. Passwords are stored as salted hashes, but the lists
themselves are not encrypted on the server.

| Task | Command in `dist\sync-server\docker` |
|---|---|
| Change a password, signs out all devices | `docker compose run --rm sync set-password NAME` |
| Add another account | `docker compose run --rm sync add-user NAME` |
| Back up the data | `docker compose cp sync:/data backup` |

## Downloading music in the Windows app

- One song: **Download** below the video, or **Download as music** in the menu of any video.
- A playlist or an album: **Download all**. The songs go into a folder with the name of the playlist.
- Progress, errors and the finished files are in **Downloads** in the side bar. A click on a finished song
  plays it in your usual music player.

The app does this with [yt-dlp](https://github.com/yt-dlp/yt-dlp), the program that the Android app
[Seal](https://github.com/JunkFood02/Seal) is built around, and with the options that Seal uses: the original
sound as M4A (or MP3), with title, artist, album, year and a square cover. NewPipe offers to fetch yt-dlp
(24 MB) before the first download. Files are called `Title [id].m4a`. For YouTube, a song that is already in
the music folder is recognized by this id and not downloaded again.

The folder (normally your music folder) and the format are in **Settings › Downloads**. If downloads stop
working, choose **Update** next to yt-dlp there first.

**If yt-dlp cannot load a song**, NewPipe tries it again by itself: its own extractor finds the sound and
FFmpeg loads and converts it. **The other way round**, if a video does not play, NewPipe asks yt-dlp where to
find it and continues at the same position; this takes some seconds longer. It only works if yt-dlp has been
fetched in *Settings › Downloads*. The two projects are independent of each other, so a change of YouTube
rarely breaks both at once, but it can happen.

FFmpeg and Node.js are already installed on this computer. On another one:

```powershell
winget install Gyan.FFmpeg
```

```powershell
winget install OpenJS.NodeJS.LTS
```

Only download what you are allowed to, such as music for your own private use where the law permits it.

## Keys in the player

Space or K: pause, arrows left/right or J/L: jump, arrows up/down: volume, M: mute, F: fullscreen,
N/P: next/previous, Ctrl+F or /: search, Alt+Left: back

## Building and updating

```powershell
powershell -ExecutionPolicy Bypass -File build.ps1
```

YouTube changes often. If videos stop loading, take over the newest NewPipe: `git fetch upstream`, then
`git merge upstream/dev`, then build again. Keep `tools\android-user\debug.keystore`: without this key, a new
Android app cannot be installed over the old one.

Both apps use NewPipe Extractor from the folder `extractorPatch`: the official version with fixes that are not
in it yet. Right now this is one fix: playlists with deleted or private videos no longer show the error
"Unable to get metadata.lockupMetadataViewModel.title.content", the unavailable videos are left out. After
`git merge upstream/dev` with a new extractor version, the build stops with a note; how to go on is in
`extractorPatch\build.gradle.kts`.

### Updates of the Android app

NewPipe Sync looks for a new release of this repository when it is started (every 6 hours at most, and only with
Wi-Fi), downloads it and asks to install it. *Settings > Updates* turns this off or checks at once. Every
successful build of the branch `windows-sync` on GitHub is published as a release, so whatever is pushed there reaches
the phones and TVs. The version number is the number of commits.

## Limits

- The Windows app downloads music, but no videos. The list of downloads is empty again after a restart, and
  unfinished songs have to be started again.
- On YouTube, the player can only jump to the beginning of a segment (every 5 to 8 seconds).
- YouTube often refuses to deliver the rest of a video (HTTP 403, NewPipe issue 13824). The Android app then loads
  it again at the same position as HLS stream, which the Windows app always uses. Such a video has no menu for the
  audio track, and in the background it needs as much data as with the picture.
- Age-restricted videos and videos for members do not play.
- NewPipe does not accept contributions made with AI. Do not open issues or pull requests there for this code.
