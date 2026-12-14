# phone-agent

**Let your AI agent (Claude Code, Codex, …) see and tap your own Android phone — over the internet.**
No adb or cable after the first setup. No cloud service in the middle. No prebuilt APK: your agent builds the app on
your computer and signs it with **your own key**.

![demo: Claude Code turns on dark mode on a real phone](docs/demo.gif)

<sub>Real run: one sentence → Claude Code drove a Galaxy Z Flip3 through the phone-agent MCP tools in 21 s.
The pauses while the AI reads the screen are shortened in this clip. The phone was not connected to the computer.</sub>

## Install (one sentence)

Paste this into Claude Code or Codex on a Mac or Linux PC (Windows: WSL2):

```text
Clone https://github.com/smy383/phone-agent-oss and set it up for me by following its AGENTS.md. Ask me before installing anything, and tell me when I need to do something on my phone.
```

Your agent installs what is missing (Node, JDK, Android SDK), builds and signs the app, opens a tunnel, starts the
relay, installs the app on your phone **once over USB**, and connects itself through MCP. You only tap a few things on
the phone (USB debugging, "Allow"). Tested end-to-end on a fresh Debian 13 machine: about 7 minutes, unattended.

<details>
<summary>한국어 설치 문장</summary>

```text
https://github.com/smy383/phone-agent-oss 를 받아서 AGENTS.md 대로 설치해줘. 뭔가 설치하기 전엔 먼저 물어보고, 폰에서 내가 해야 할 일이 있으면 알려줘.
```
</details>

## How it works

```
 Claude Code / Codex ──MCP──▶ relay server (your computer) ◀──wss── phone app (accessibility service)
                                      ▲
                               tunnel (Tailscale Funnel / Cloudflare)
```

- **Phone app** — an Android accessibility service. It reads the screen as an element tree, taps, swipes, types
  (Korean and other IMEs included), takes screenshots, and keeps a WebSocket to your relay. Android 8.0+.
- **Relay server** (Node) — runs on your computer. The phone connects through a tunnel with a per-device token; your
  agent talks to it through MCP on localhost.
- **MCP tools** — the same names as [mobile-mcp](https://github.com/mobile-next/mobile-mcp)
  (`mobile_list_elements_on_screen`, `mobile_tap_text`, `mobile_type_keys`, `mobile_launch_app`, `mobile_take_screenshot`,
  …), plus `mobile_ask_user` (an Approve/Deny card on the phone), `mobile_hardware` and `mobile_report_progress`.

## What you can do

- **Anything you can do with your fingers**, in one sentence — e.g. "open Netflix and continue the show I was watching",
  "find tomorrow's schedule in the community app". Before payments, transfers or sending messages the agent shows an
  **Approve / Deny** card on the phone.
- **Hardware without touching the screen**: flashlight, vibration, volume, brightness, screen on/off, speak through the
  phone speaker, clipboard, sensors, battery, and **play music from YouTube in the background** (no app, no ads).
- **One-sentence tasks on the server**: `node server/src/cli.ts task "turn on dark mode" myphone` (uses `claude -p` or
  `--engine codex`).
- **Routines**: save a successful task and replay it later without AI (`--save name` → `routine run name`). If the screen
  changed, the AI picks up from where the replay got stuck.
- **Schedules**: run a routine or a task at a set time and get a webhook notification with the result.
- **More phones**: enroll another phone by plugging it into an already enrolled phone (`cli.ts enroll new --via myphone`).
- **Updates over the internet**: `node tools/push-update.mjs` — the phone verifies hash, version and signer before installing.

## Compared with adb-based tools

| | phone-agent | adb / screen-mirroring tools |
|---|---|---|
| Phone can be anywhere | ✅ over the internet | ❌ next to the computer (USB / same Wi-Fi) |
| Something installed on the phone | one app you build yourself | nothing |
| iPhone | ❌ | some tools via iPhone Mirroring |
| Hardware, background music, routines, schedules | ✅ | — |

If your phone sits next to your computer, adb-based tools are simpler. phone-agent is for phones that live in your
pocket, on a shelf at home, or in a shop.

## Security

The agent can do anything you can do on the phone. Read **[SECURITY.md](SECURITY.md)** — especially the part about
**prompt injection from the screen** — before you use it with banking, payment or messaging apps. A **Stop** button
is always on screen while the agent works.

Only use it on phones you own, with the knowledge of the person who uses them.

## Requirements

- Computer: macOS or Linux (Windows via WSL2), Node 22.18+, JDK 17+, Android SDK (your agent installs them)
- Phone: Android 8.0+ (tested on Android 8, 11, 14, 15 — Samsung Galaxy S7/S25/Z Flip3/Tab A, Lenovo Tab)
- A tunnel: Tailscale Funnel (free, recommended) or a Cloudflare tunnel
- An agent: Claude Code or Codex (any MCP client works)

## License

MIT
