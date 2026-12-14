// 붙어 있는 폰 목록 + 명령 보내고 답 기다리기
import type { WebSocket } from "ws";
import { randomUUID, createHash } from "node:crypto";
import { appendFileSync, mkdirSync } from "node:fs";
import { join } from "node:path";
import { LOG_DIR, canonicalDevice, type Config } from "./config.ts";

/** 부르는 이름(별명) — relay 가 시작할 때 넣는다 */
let names: Pick<Config, "devices" | "aliases"> = { devices: {}, aliases: {} };
export function setNames(c: Pick<Config, "devices" | "aliases">) { names = c; }
const aliasOf = (d: string) => Object.entries(names.aliases).filter(([, v]) => v === d).map(([a]) => a);

export interface DeviceInfo {
  model?: string;
  sdk?: number;
  app?: string;
  screen?: { width: number; height: number; density?: number };
}

interface Conn {
  name: string;
  ws: WebSocket;
  info: DeviceInfo;
  since: number;
  lastSeen: number;
  /** 접속에 쓴 토큰의 sha256 — 설정에서 토큰이 바뀌거나 지워지면 이 연결을 끊는다 */
  tokHash: string;
  /** 토큰 회수로 끊는 중 — 닫히기 전에 들어온 메시지도 버린다 */
  revoked?: boolean;
}

interface Pending {
  device: string;
  ws: WebSocket;
  resolve: (v: CmdResult) => void;
  timer: NodeJS.Timeout;
}

export interface CmdResult {
  ok: boolean;
  result?: unknown;
  error?: string;
  ms: number;
}

const conns = new Map<string, Conn>();
const pending = new Map<string, Pending>();

mkdirSync(LOG_DIR, { recursive: true, mode: 0o700 });
const LOG_FILE = join(LOG_DIR, "actions.jsonl");

export function log(entry: Record<string, unknown>): void {
  try {
    appendFileSync(LOG_FILE, JSON.stringify({ ts: new Date().toISOString(), ...entry }) + "\n", { mode: 0o600 });
  } catch {
    /* 기록 실패로 동작을 멈추지 않는다 */
  }
}

/** 기록용 인자 요약 — 입력 글자는 길이만 남긴다(개인정보) */
function summarize(cmd: string, args: Record<string, unknown>): Record<string, unknown> {
  if (cmd === "type") return { len: String(args.text ?? "").length, submit: args.submit };
  if (cmd === "web") { let host = "?"; try { host = new URL(String(args.url)).host; } catch { /* 형식 오류 */ } return { host, scriptLen: String(args.script ?? "").length }; }
  // 하드웨어 명령: 말할 글·클립보드·소리 파일은 기록에 남기지 않는다
  if (cmd === "hw") {
    const num = (v: unknown) => (typeof v === "number" ? v : undefined), ops = /^[a-z_]{1,24}$/;
    return { op: ops.test(String(args.op)) ? args.op : "?", on: typeof args.on === "boolean" ? args.on : undefined, level: num(args.level), ms: num(args.ms),
      stream: ops.test(String(args.stream ?? "")) ? args.stream : undefined, len: args.text ? String(args.text).length : undefined, bytes: args.data ? String(args.data).length : undefined };
  }
  // USB adb: 셸 명령엔 등록 토큰이 들어갈 수 있어 길이만
  if (cmd === "usbadb") return { op: /^[a-z_]{1,16}$/.test(String(args.op)) ? args.op : "?", len: args.cmd ? String(args.cmd).length : undefined };
  return args;
}

/** 설정에서 지워졌거나 토큰이 바뀐 폰의 연결을 끊는다(토큰 회수가 바로 효력을 갖게) */
export function revokeStale(devices: Record<string, string>): void {
  for (const [name, c] of [...conns]) {
    const tok = Object.hasOwn(devices, name) ? devices[name] : undefined;
    if (typeof tok === "string" && createHash("sha256").update(tok).digest("hex") === c.tokHash) continue;
    c.revoked = true;
    conns.delete(name);
    for (const [id, p] of pending) {
      if (p.ws === c.ws) { pending.delete(id); clearTimeout(p.timer); p.resolve({ ok: false, error: "폰 토큰이 회수됨", ms: 0 }); }
    }
    log({ ev: "revoked", device: name });
    try { c.ws.close(4001, "revoked"); } catch { /* 무시 */ }
    c.ws.terminate();
  }
}

export function attach(name: string, ws: WebSocket, token: string): void {
  const old = conns.get(name);
  if (old && old.ws !== ws) {
    // 옛 연결로 보낸 명령은 지금 바로 실패 — 닫히기 전 도착한 옛 답이 성공으로 잡히지 않게
    for (const [id, p] of pending) {
      if (p.ws === old.ws) {
        pending.delete(id); clearTimeout(p.timer);
        p.resolve({ ok: false, error: "폰이 다시 연결됨(이전 명령 결과 불명)", ms: 0 });
      }
    }
    try { old.ws.close(4000, "replaced"); } catch { /* 무시 */ }
  }
  const c: Conn = { name, ws, info: {}, since: Date.now(), lastSeen: Date.now(), tokHash: createHash("sha256").update(token).digest("hex") };
  conns.set(name, c);
  log({ ev: "connect", device: name });
  // 오류 리스너가 없으면 소켓 하나의 수신 오류가 프로세스 전체를 죽인다
  ws.on("error", (e) => { log({ ev: "ws_error", device: name, err: e.message }); ws.terminate(); });

  ws.on("message", (data, isBinary) => {
    if (c.revoked) return;
    c.lastSeen = Date.now();
    if (isBinary) return;
    let msg: any;
    try { msg = JSON.parse(data.toString()); } catch { return; }
    if (msg?.type === "hello") {
      c.info = { model: msg.model, sdk: msg.sdk, app: msg.app, screen: msg.screen };
      return;
    }
    // 폰이 먼저 보내는 요청(작업 시작·취소) — 이 폰 이름으로만 처리
    if (typeof msg?.type === "string" && msg.type.startsWith("task")) {
      if (conns.get(name)?.ws !== ws) return;   // 교체된 옛 연결
      try { phoneHandler?.(name, msg); } catch (e) { log({ ev: "phone_msg_error", device: name, err: (e as Error).message }); }
      return;
    }
    if (typeof msg?.id !== "string") return;
    const p = pending.get(msg.id);
    if (!p || p.device !== name || p.ws !== ws) return; // 다른 폰·교체된 옛 연결의 답은 버린다
    pending.delete(msg.id);
    clearTimeout(p.timer);
    p.resolve({ ok: msg.ok === true, result: msg.result, error: typeof msg.error === "string" ? msg.error : undefined, ms: 0 });
  });
  ws.on("pong", () => { c.lastSeen = Date.now(); });
  ws.on("close", () => {
    if (conns.get(name)?.ws === ws) {
      conns.delete(name);
      log({ ev: "disconnect", device: name });
    }
    // 이 연결로 보낸 명령은 바로 실패 처리(교체된 옛 연결 포함)
    for (const [id, p] of pending) {
      if (p.ws === ws) {
        pending.delete(id);
        clearTimeout(p.timer);
        p.resolve({ ok: false, error: "폰 연결이 끊김(명령이 실행됐는지 알 수 없음)", ms: 0 });
      }
    }
  });
}

type PhoneHandler = (device: string, msg: any) => void;
let phoneHandler: PhoneHandler | null = null;
export function onPhoneMessage(fn: PhoneHandler) { phoneHandler = fn; }

/** 답을 기다리지 않는 알림(작업 진행 상황 등) */
export function event(device: string, obj: Record<string, unknown>): void {
  const c = conns.get(device);
  if (!c) return;
  try { c.ws.send(JSON.stringify(obj)); } catch { /* 폰이 없으면 버린다 */ }
}

export function list() {
  return [...conns.values()].map((c) => ({
    name: c.name, aliases: aliasOf(c.name), connected: true, info: c.info,
    since: new Date(c.since).toISOString(), lastSeen: new Date(c.lastSeen).toISOString(),
  }));
}

/** 기기 이름이 없으면 붙어 있는 폰이 하나일 때만 그걸 쓴다 */
export function resolveDevice(name?: string): string {
  if (name) {
    name = canonicalDevice(name, names);
    if (!conns.has(name)) throw new Error(`폰 '${name}' 이 연결돼 있지 않다`);
    return name;
  }
  if (conns.size === 1) return [...conns.keys()][0];
  if (conns.size === 0) throw new Error("연결된 폰이 없다");
  throw new Error(`폰이 여러 대다 — device 를 지정할 것: ${[...conns.keys()].map((d) => [d, ...aliasOf(d)].join("=")).join(", ")}`);
}

export function send(device: string, cmd: string, args: Record<string, unknown>, timeoutMs: number): Promise<CmdResult> {
  const c = conns.get(device);
  if (!c) return Promise.resolve({ ok: false, error: `폰 '${device}' 연결 안 됨`, ms: 0 });
  let inflight = 0;
  for (const p of pending.values()) if (p.device === device) inflight++;
  if (inflight >= 8) return Promise.resolve({ ok: false, error: "이 폰에 대기 중인 명령이 너무 많다(8)", ms: 0 });
  const id = randomUUID();
  const t0 = Date.now();
  return new Promise<CmdResult>((resolve) => {
    const done = (r: CmdResult) => {
      r.ms = Date.now() - t0;
      let sum: unknown;
      try { sum = summarize(cmd, args); } catch { sum = "?"; }   // 이상한 인자(toString 덮어쓰기 등)로 서버가 죽지 않게
      log({ ev: "cmd", device, cmd, args: sum, ok: r.ok, ms: r.ms, err: r.error });
      resolve(r);
    };
    const timer = setTimeout(() => {
      pending.delete(id);
      done({ ok: false, error: `시간 초과(${timeoutMs}ms) — 실행됐는지 알 수 없음`, ms: 0 });
    }, timeoutMs);
    pending.set(id, { device, ws: c.ws, resolve: done, timer });
    c.ws.send(JSON.stringify({ id, cmd, args, timeoutMs }), (err) => {
      if (err && pending.delete(id)) {
        clearTimeout(timer);
        done({ ok: false, error: `보내기 실패: ${err.message}`, ms: 0 });
      }
    });
  });
}

/** 25초마다 핑 — 답 없는 연결은 끊는다(클라우드플레어는 100초 무응답이면 끊음) */
export function startHeartbeat(): void {
  setInterval(() => {
    const now = Date.now();
    for (const c of conns.values()) {
      if (now - c.lastSeen > 70_000) {
        c.ws.terminate();
        continue;
      }
      try { c.ws.ping(); } catch { /* 무시 */ }
    }
  }, 25_000).unref();
}
