# AGENTS.md — build & install guide for coding agents

You (Claude Code, Codex, or another coding agent) are setting up **phone-agent** for the user:
an Android app (accessibility service) + a small relay server + an MCP server, so that the user's
agent can see and tap their **own** Android phone over the internet — no adb or cable after setup.

There is **no prebuilt APK**. You build the app on the user's computer and sign it with the user's
own key. Follow the steps in order. Keep the user informed in short messages.

## Ground rules (read first)

- Read [SECURITY.md](SECURITY.md) and tell the user the known limitations in 2–3 lines before enrolling a phone.

- **Ask before** installing system packages (JDK, Android SDK, Node, cloudflared, tailscale) or
  changing system settings. Explain what and why in one line.
- **Never print or paste secrets**: `~/.phone-agent/config.json` (tokens), `~/.phone-agent/keys/`
  (signing key + passwords). Don't commit them. Don't send them to any external service.
- Steps marked 👤 need the user's hands (on the phone or in a browser). Tell them exactly what to tap,
  then wait for them to confirm.
- Supported hosts: **macOS and Linux**. On Windows, use **WSL2 (Ubuntu)** and run everything inside it
  (USB: forward the phone with `usbipd-win`, or run `adb` on Windows and connect WSL to it).
- Phone: **Android 8.0+**. iPhone is not supported.
- This tool is for the user's **own** devices. Do not set it up on a phone the user does not own or
  without the phone owner's knowledge.

## 0. Check what's there

Run and report briefly: OS, `node -v` (need **22.18+**), `java -version` (need **JDK 17+**),
`adb version`, `ANDROID_HOME`/`ANDROID_SDK_ROOT`, `cloudflared --version`, `tailscale version`.
Then install only what's missing (ask first):

| Need | macOS (Homebrew) | Ubuntu/Debian |
|---|---|---|
| Node 22.18+ | `brew install node` | distro packages are often too old (Debian 13 = Node 20) → official tarball from nodejs.org/dist/latest-v22.x (check SHASUMS256) unpacked to `~/.local/node`, or `nvm install 22` |
| JDK 17+ (21 is fine) | `brew install openjdk@17` (+ set `JAVA_HOME`) | `sudo apt install openjdk-17-jdk-headless` (or `openjdk-21-jdk-headless`) |
| Android SDK | `brew install --cask android-commandlinetools` | "Command line tools only" zip from developer.android.com/studio → unzip so the files end up in `$ANDROID_HOME/cmdline-tools/latest/` (`bin/sdkmanager` must exist there) |
| SDK packages | `sdkmanager "platform-tools" "platforms;android-36" "build-tools;36.0.0"` + `yes \| sdkmanager --licenses` | same |

Set `ANDROID_HOME` to the SDK folder and put `$ANDROID_HOME/platform-tools` on `PATH`.
Write `android/local.properties` with `sdk.dir=<ANDROID_HOME>`.

⚠️ Agent shells usually do **not** keep environment variables between commands: export
`PATH`, `JAVA_HOME` and `ANDROID_HOME` at the start of **every** command (and, with the user's OK,
add them to `~/.profile` for later sessions). Also note where `node` and `claude` live
(e.g. `~/.local/node/bin/node`, `~/.local/bin/claude`) — you will need absolute paths in step 7.

## 1. Server dependencies

```bash
cd server && npm install && npm run check && cd ..
```

## 2. Public address (tunnel)

The phone connects to the relay over the internet through a tunnel to `127.0.0.1:8798`
(the relay only listens on localhost). Start the tunnel **now** — it can run before the relay
exists, and you need its URL in step 3. Ask the user which option they want:

1. **Tailscale Funnel** (recommended, free, stable URL, no domain needed)
   👤 user installs Tailscale and logs in → `tailscale funnel --bg 8798`
   → URL looks like `https://<machine>.<tailnet>.ts.net`. (Funnel must be enabled for the tailnet — the CLI prints a link if not.)
2. **Cloudflare named tunnel** (user has a domain on Cloudflare) → e.g. `https://phone.<their-domain>`
   👤 `cloudflared tunnel login`, then create a tunnel routed to `http://localhost:8798`.
3. **Cloudflare quick tunnel** (try-out only): `cloudflared tunnel --url http://localhost:8798`.
   The URL changes on every restart → the phone must be re-enrolled with `--repair` each time.

The tunnel must forward WebSocket upgrades on `/ws` (all three do).

## 3. Config + the user's own signing key

```bash
node tools/setup.mjs --public-url https://<tunnel-host>
```

Creates `~/.phone-agent/config.json` (admin token, public URL) and `~/.phone-agent/keys/`
(release keystore + passwords, chmod 600). Safe to re-run. Tell the user to **back up
`~/.phone-agent/keys/`** — losing it means uninstalling the app to update it.

Optional result notifications (any HTTPS webhook that accepts JSON `{title, body}`):
`[PHONE_AGENT_NOTIFY_TOKEN=...] node tools/setup.mjs --notify-url https://...` (token via env var, never on the command line)

## 4. Build the app

```bash
cd android && ./gradlew assembleRelease && cd ..
```

Output: `android/app/build/outputs/apk/release/app-release.apk` (signed with the user's key).
First build downloads Gradle and dependencies (several minutes). If the build says the APK is
unsigned, step 3 did not create the key — re-run it.

## 5. Start the relay server (and keep it running)

```bash
cd server && npm start      # foreground; check: curl http://127.0.0.1:8798/healthz → ok
```

To keep it running, offer the user a service:
- **macOS launchd**: a `~/Library/LaunchAgents/<label>.plist` running `node <abs>/server/src/relay.ts`
  with `KeepAlive` true, logs to `~/Library/Logs/phone-agent-relay.log`. Note: launchd jobs can't read
  `~/Documents`/`~/Desktop` (privacy protection) — if the repo lives there, copy `server/` elsewhere
  (e.g. `~/.phone-agent/app`) and run it from there.
- **Linux systemd (user)**: `~/.config/systemd/user/phone-agent.service` with
  `ExecStart=<node> <abs>/server/src/relay.ts`, `Restart=always`; then
  `systemctl --user enable --now phone-agent` and `loginctl enable-linger $USER`.
Also run the tunnel as a service the same way (Tailscale `--bg` already persists).

## 6. Enroll the phone (USB, once)

👤 On the phone: Settings → About phone → tap **Build number** 7 times → Developer options →
turn on **USB debugging** → connect the USB cable → tap **Allow** (check "Always allow").

```bash
adb devices                                   # must show "device", not "unauthorized"
node tools/adb-enroll.mjs myphone [--alias "my phone"]
```

This installs the app, writes the server URL + a fresh device token into it, and turns on the
accessibility service, battery-optimization exemption and update permission. If it prints
"do it by hand" items, walk the user through them. 👤 If a Play Protect dialog appears during
install, the user taps **More details → Install without scanning**.

After this the cable can be unplugged. Check: `node server/src/cli.ts devices` → `myphone` connected.

Re-run with `--repair` to update URL/token on an already enrolled phone (e.g. after the tunnel URL changed).

## 7. Connect the agent (MCP)

Claude Code (use **absolute** paths — the agent may not have `node` on its PATH):
```bash
claude mcp add --scope user phone -- <abs path to node> <abs>/server/src/mcp.ts
```
Codex (`~/.codex/config.toml`):
```toml
[mcp_servers.phone]
command = "<abs path to node>"
args = ["<abs>/server/src/mcp.ts"]
```
The MCP server talks to the local relay (`127.0.0.1:8799`) with the admin token from the config file.
Restart the agent session so the tools appear (`mobile_list_available_devices`, `mobile_take_screenshot`,
`mobile_list_elements_on_screen`, `mobile_tap_text`, `mobile_type_keys`, ...).

## 8. Smoke test

1. `mobile_list_available_devices` → the phone is listed.
2. Ask the user what to try, e.g. "open Settings and tell me the battery level".
   Use `mobile_launch_app` / `mobile_list_elements_on_screen` / `mobile_tap_text`.
3. Tell the user about the **stop button**: a bar appears at the top of the phone while the agent
   works; tapping **멈춤 (Stop)** cancels immediately.

Optional, no agent needed: `node server/src/cli.ts task "open settings and read the battery level" myphone`
runs a one-sentence task with `claude -p` (or `--engine codex`) on the server side.

## Updating later

`git pull` → rebuild (step 4) → `node tools/push-update.mjs myphone` updates the app **over the
internet** (no cable): the phone downloads the APK from your relay, checks the hash and signature,
and installs it. Restart the relay after server changes.

## Troubleshooting

| Symptom | Fix |
|---|---|
| `adb-enroll`: unauthorized | 👤 unlock the phone, accept the USB debugging dialog |
| Phone never shows as connected | `curl https://<tunnel>/healthz` must print `ok`; check the tunnel; `--repair` if URL changed |
| Accessibility can't be enabled ("restricted setting") | 👤 Settings → Apps → phone-agent → ⋮ → Allow restricted settings, then enable it |
| Screenshots fail on Android 8–10 | 👤 open the app → tap the screen-capture button once after each reboot |
| Phone disconnects when idle | 👤 battery: set the app to "Unrestricted"; some vendors also need "auto-start" |
| `config.json` permission error | `chmod 600 ~/.phone-agent/config.json` |
