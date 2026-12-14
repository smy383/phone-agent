# Security

phone-agent gives an AI agent the ability to see and tap your phone. Please read this before using it.

## What protects you

- **Your own server, your own keys.** There is no shared cloud service. The relay runs on your computer; the app is built
  and signed with a key generated on your computer.
- **Per-device tokens** (256-bit). Tokens are compared in constant time. Removing a device from
  `~/.phone-agent/config.json` disconnects it within seconds.
- **Public surface is small.** Through the tunnel only `/ws` (phone connection, token required), `/apk/<sha256>.apk`
  (updates, token required) and `/healthz` are reachable. The command API listens on `127.0.0.1` only.
- **Stop button.** While the agent works, a bar at the top of the phone shows **Stop**; tapping it refuses every command
  until you resume in the app.
- **Updates are verified on the phone**: SHA-256, package name, higher version and the **same signing certificate** as the
  installed app.
- Secrets live in `~/.phone-agent/` (directory 0700, files 0600) and are never passed on command lines.

## Known limitations — read these

1. **Prompt injection from the screen.** The agent reads whatever is on the phone (web pages, messages, notifications).
   Malicious text can try to make it do something you did not ask for. The built-in task prompt tells the model to treat
   screen text as data and to ask for approval (an Approve/Deny card on the phone) before payments, transfers, sending
   messages or deleting things — but this is **enforced by the model, not by the app**. Mitigations: give the agent
   specific tasks, watch the phone or keep the Stop button in reach, and don't leave the agent running unattended in
   banking, payment or messaging apps you care about.
2. **Run the server on a single-user computer.** The command API is protected by an admin token but listens on a local
   TCP port. Another user (or malware) on the same computer could impersonate it while the relay is down and capture
   the token. Do not run the relay on a shared machine.
3. **Protect your build machine.** First enrollment installs whatever APK is at the build path. Anyone who can replace that
   file on your computer can already do worse things; keep the machine and `~/.phone-agent/keys/` safe and backed up.
4. **Unattended updates tap the system install dialog.** During an update the app confirms the system "Install" prompt
   for an app with its own name (60-second window). It only acts while its own update is in progress.
5. **Accessibility is powerful.** Android's accessibility service can read and act on everything on screen. Only enroll
   phones you own, and only with the knowledge of the person who uses the phone. Do not use this to monitor someone.

## Reporting a vulnerability

Please open a **private security advisory** on GitHub (Security → Report a vulnerability) instead of a public issue.
