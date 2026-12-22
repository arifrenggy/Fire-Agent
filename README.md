# Sandalwood Agent

**Ubuntu, 9Router, and AI agents on your Android phone.**

Sandalwood Agent puts a working Linux machine inside one Android app. Ubuntu runs through PRoot, 9Router is the single gateway to every model, and the agent you pick is installed from inside the app and pointed at 9Router for you. You chat in the app. The agent works in Ubuntu, in the background, and tells you when it is done.

Named after sandalwood, the tree Sumba is known for.

## What it does

- **Ubuntu on the phone.** Downloaded on first use (about 30 MB plus base packages), checksum-verified, with fish, curl, nano, git, and the usual tools ready from the first install.
- **9Router as the gateway.** Every agent talks to 9Router on a local port, never straight to a provider. Providers and API keys are set in the real 9Router dashboard, opened inside the app.
- **Agents installed for you.** Hermes installs from the Agent tab and is configured to use 9Router automatically. Antigravity CLI can be selected and run from the terminal.
- **Chat with saved sessions.** Pick the model in the app, keep many conversations, and let long tasks run while the app is closed. A notification arrives when the agent finishes.
- **A real terminal.** A PTY terminal into the same Ubuntu, for watching the agent work or taking over yourself.
- **Phone storage.** With your permission, the agent can read and write your phone storage at `/root/phone`.
- **Approval for dangerous commands.** Commands that can destroy work are held for your approval instead of running on their own.

## Install

Download the latest APK from [Releases](https://github.com/arifrenggy/Sandalwood-Agent/releases) and install it. Updates install in place, so your Ubuntu and chats stay.

First run:

1. Tap **Pasang Ubuntu** and wait for the download and base packages.
2. Open the **Agent** tab and tap **Pasang & aktifkan Hermes**. This installs 9Router and Hermes and connects them.
3. Open the **9Router** tab, connect a provider in the dashboard, and enter your own API key there.
4. Back in the **Agent** tab, read the model list from 9Router and save the model you want.
5. Open **Chat**, start a new chat, and give the agent a task.

## Honest limits

- Android can still kill background work. Allow the battery exemption the app asks for, and do not swipe it away from recent apps while a task runs. Force Stop stops everything until you open the app again.
- 9Router listens on a local port and its dashboard holds your provider keys. Do not tunnel it to the public internet.
- One agent runs at a time. That is deliberate: Ubuntu, 9Router, and one agent already fill a modest phone.
- Antigravity CLI has not been proven to accept a local 9Router endpoint, so it runs from the terminal with its own login for now. Hermes is the agent wired into chat.
- The model runs at your provider through 9Router. The phone runs the agent and its terminal, not the model.

## Build from source

Requirements: JDK 17, Android SDK 35, NDK 27, Gradle 8.9.

```bash
./scripts/build-proot-android.sh   # builds PRoot + loader into app/src/main/jniLibs
gradle testDebugUnitTest assembleRelease
```

Without the release keystore the APK is debug-signed and will not update over the official release.

## Third-party components

- PRoot (Termux fork, GPL-2.0-or-later) and talloc (LGPL-3.0-or-later), built from pinned, checksum-verified sources by `scripts/build-proot-android.sh`.
- Termux terminal-view and terminal-emulator (Apache-2.0) for the PTY terminal.
- Ubuntu Base 24.04 ARM64 from Canonical, downloaded on first use and checksum-verified.
- 9Router and Hermes Agent are downloaded and installed inside Ubuntu on first use, under their own licenses.

## License

GPL-3.0. See [LICENSE](LICENSE).
