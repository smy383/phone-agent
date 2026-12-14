# phone-agent

Let your AI agent (Claude Code, Codex, …) see and tap **your own Android phone over the internet** —
no adb or cable after the first setup, no cloud service in the middle.

> 🚧 Work in progress — full README and demo coming soon.

## Install (one sentence)

Paste this into Claude Code or Codex on your Mac or Linux PC (Windows: WSL2):

```text
Clone https://github.com/smy383/phone-agent-oss and set it up for me by following its AGENTS.md. Ask me before installing anything, and tell me when I need to do something on my phone.
```

Your agent builds the app on your computer, signs it with **your own key**, installs it on your phone
over USB once, starts the relay server, and connects itself through MCP. See [AGENTS.md](AGENTS.md).

## 설치 (한 문장)

클로드 코드나 코덱스에 이 문장을 붙여넣으세요(맥·리눅스, 윈도우는 WSL2):

```text
https://github.com/smy383/phone-agent-oss 를 받아서 AGENTS.md 대로 설치해줘. 뭔가 설치하기 전엔 먼저 물어보고, 폰에서 내가 해야 할 일이 있으면 알려줘.
```

## Security

Read [SECURITY.md](SECURITY.md) — especially the part about prompt injection from the screen.

## License

MIT
