// 작업 두뇌 고르기 — 코덱스(기본) 또는 클로드. 둘 다 '폰 MCP 도구만' 쓰게 띄우고, 출력 줄을 같은 모양의 사건으로 바꾼다
import { join } from "node:path";

export type Engine = "codex" | "claude";

const CLAUDE = process.env.CLAUDE_BIN || join(process.env.HOME ?? "", ".local/bin/claude");
const CODEX = process.env.CODEX_BIN || "/opt/homebrew/bin/codex";
const CLAUDE_MODEL = process.env.PHONE_AGENT_MODEL || "sonnet";
const CODEX_MODEL = process.env.PHONE_AGENT_CODEX_MODEL || "gpt-6.2-sol";

export function defaultEngine(): Engine {
  return process.env.PHONE_AGENT_ENGINE === "codex" ? "codex" : "claude";
}

/**
 * 코덱스에 기본으로 딸린 셸·파일·브라우저·하위 에이전트 등을 끈다.
 * (12/9 실측: 이렇게 끄면 '셸·파일 읽기 도구 없음, JS 실행은 파일 접근 불가' — 화면 속 글이 맥 파일을 읽게 유도할 수 없다)
 * code_mode_host 는 끄면 MCP 도구까지 못 불러서 남겨 둔다.
 */
const CODEX_OFF = ["shell_tool", "unified_exec", "unified_exec_tty", "view_image", "browser_use", "browser_use_external",
  "browser_use_full_cdp_access", "apps", "image_generation", "shell_snapshot", "multi_agent", "goals", "computer_use",
  "plugins", "skill_search", "tool_suggest", "in_app_browser", "hooks", "sleep_tool", "collaboration_modes",
  "write_stdin_approval", "worktrees"];

const toml = (s: string) => JSON.stringify(s);   // TOML 기본 문자열은 JSON 문자열과 호환

export interface Launch { cmd: string; args: string[]; stdin?: string }

export function launch(engine: Engine, o: { text: string; system: string; mcpFile: string; mcpTs: string; node: string; device: string; task: string }): Launch {
  if (engine === "claude") {
    return {
      cmd: CLAUDE,
      // 요청이 '-' 로 시작하면 CLI 옵션으로 읽히지 않게 앞에 글자를 붙인다
      args: ["-p", o.text.startsWith("-") ? `요청: ${o.text}` : o.text, "--model", CLAUDE_MODEL, "--output-format", "stream-json", "--verbose",
        "--mcp-config", o.mcpFile, "--strict-mcp-config", "--tools", "", "--allowedTools", "mcp__phone__*",
        "--setting-sources", "", "--system-prompt", o.system],
    };
  }
  const args = ["exec", "-m", CODEX_MODEL, "--ignore-user-config", "--ephemeral", "--skip-git-repo-check",
    "-s", "read-only", "--json", "-c", 'web_search="disabled"', "-c", 'approval_policy="never"',
    "-c", `model_reasoning_effort="${process.env.PHONE_AGENT_CODEX_EFFORT || "low"}"`];
  for (const f of CODEX_OFF) args.push("-c", `features.${f}=false`);
  args.push(
    "-c", `mcp_servers.phone.command=${toml(o.node)}`,
    "-c", `mcp_servers.phone.args=[${toml(o.mcpTs)}]`,
    "-c", `mcp_servers.phone.env={PHONE_AGENT_DEVICE=${toml(o.device)},PHONE_AGENT_TASK=${toml(o.task)}}`,
    "-c", 'mcp_servers.phone.default_tools_approval_mode="approve"',
    "-c", "mcp_servers.phone.tool_timeout_sec=200",
    "-",   // 요청은 stdin 으로(명령줄에 개인 문장이 안 보이게·길이 제한 없음)
  );
  // 코덱스엔 시스템 프롬프트 칸이 없어 앞에 붙인다
  return { cmd: CODEX, args, stdin: `${o.system}\n\n---\n사용자 요청:\n${o.text}\n` };
}

export type Event =
  | { kind: "step"; name: string; input: any }
  | { kind: "result"; text: string; error: boolean }
  | { kind: "fatal"; text: string }
  | null;

/** 한 줄 → 사건. 코덱스는 마지막 agent_message 를 결과로 쓰므로 상태(state)를 들고 간다 */
export function parser(engine: Engine) {
  let lastMsg = "";
  return (line: string): Event => {
    let m: any;
    try { m = JSON.parse(line); } catch { return null; }
    if (engine === "claude") {
      if (m.type === "assistant") {
        const c = (m.message?.content ?? []).find((x: any) => x.type === "tool_use");
        return c ? { kind: "step", name: c.name, input: c.input } : null;
      }
      if (m.type === "result") return { kind: "result", text: String(m.result ?? "").trim() || (m.is_error ? "실패" : "완료"), error: !!m.is_error };
      return null;
    }
    const it = m.item ?? {};
    if (m.type === "item.started" && it.type === "mcp_tool_call" && it.server === "phone") return { kind: "step", name: String(it.tool), input: it.arguments };
    if (m.type === "item.completed" && it.type === "agent_message") { lastMsg = String(it.text ?? ""); return null; }
    if (m.type === "turn.completed") return { kind: "result", text: lastMsg.trim() || "완료", error: false };
    if (m.type === "turn.failed") return { kind: "fatal", text: String(m.error?.message ?? "코덱스 작업 실패") };
    if (m.type === "error") return { kind: "fatal", text: String(m.message ?? "코덱스 오류") };
    return null;
  };
}

/** 한도·인증·연결 같은 '엔진 쪽' 실패인가(다른 엔진으로 넘겨도 되는 실패) */
export function engineTrouble(text: string): boolean {
  return /usage|limit|rate|quota|401|403|unauthori|login|not supported|ECONN|network|stream|overloaded|429|한도/i.test(text);
}
