// 예약 실행 — 정한 요일·시각에 루틴(AI 없이) 또는 한 문장 작업(AI)을 돌리고 결과를 알림로 알린다
import { mkdirSync, readFileSync, writeFileSync, renameSync, existsSync } from "node:fs";
import { join } from "node:path";
import { HOME_DIR, canonicalDevice, type Config } from "./config.ts";
import * as hub from "./hub.ts";
import * as tasks from "./tasks.ts";
import * as routines from "./routines.ts";
import { settle, report, mark, push, type Policy, type Final } from "./notify.ts";

const FILE = join(HOME_DIR, "schedules.json");
const NAME_RE = /^[\p{L}\p{N}_-]{1,40}$/u;
const GRACE_MS = 10 * 60_000;    // 폰이 바쁘거나 끊겨 있으면 이만큼 기다렸다 포기
const RETRY_MS = 20_000;
const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

export interface Schedule {
  name: string;
  device: string;
  routine?: string;                 // 루틴 이름(AI 없이 재생)
  vars?: Record<string, string>;
  text?: string;                    // 또는 한 문장 작업(AI 가 조작)
  time: string;                     // "HH:MM" (이 맥의 시각)
  days: number[];                   // 0=일 … 6=토
  notify: Policy;
  once?: boolean;                   // 한 번 돌고 꺼짐
  enabled: boolean;
  since: string;                    // 이 시각 이후의 차례만 본다(만들거나 켠 시각)
  lastKey?: string;                 // 마지막으로 처리한 차례("YYYY-MM-DD HH:MM")
  last?: { at: string; mark: string; result: string; task?: string };
}

let cfg: Pick<Config, "devices" | "aliases"> = { devices: {}, aliases: {} };
let list_: Schedule[] = [];
const running = new Set<string>();

function loadFile(): Schedule[] {
  if (!existsSync(FILE)) return [];
  try {
    const v = JSON.parse(readFileSync(FILE, "utf8"));
    const ok = (x: any) => x && typeof x.name === "string" && typeof x.device === "string" && /^\d\d:\d\d$/.test(x.time) && Array.isArray(x.days) && typeof x.since === "string";
    const good = Array.isArray(v) ? v.filter(ok) : [];
    if (Array.isArray(v) && good.length !== v.length) hub.log({ ev: "schedule_file_skip", bad: v.length - good.length });
    return good;
  }
  catch (e) { hub.log({ ev: "schedule_file_bad", err: (e as Error).message }); return []; }
}
function persist() {
  mkdirSync(HOME_DIR, { recursive: true, mode: 0o700 });
  const tmp = `${FILE}.tmp`;
  writeFileSync(tmp, JSON.stringify(list_, null, 1), { mode: 0o600 });
  renameSync(tmp, FILE);
}
const find = (name: string) => list_.find((s) => s.name === name);
/** 목록을 바꾸고 저장 — 저장에 실패하면 메모리도 되돌린다(실패했다고 답한 변경이 살아남지 않게) */
function commit(change: () => void) {
  const prev = list_;
  change();
  try { persist(); } catch (e) { list_ = prev; throw e; }
}

const DAY = "일월화수목금토";
/** "평일"·"매일"·"주말"·"월,수,금"·[1,3,5] → 요일 숫자 */
export function parseDays(v: unknown): number[] {
  if (Array.isArray(v)) {
    if (!v.length || v.some((n) => typeof n !== "number" || !Number.isInteger(n) || n < 0 || n > 6)) throw new Error("days 는 0(일)~6(토) 숫자");
    return [...new Set(v as number[])].sort();
  }
  const s = String(v ?? "매일").replace(/\s+/g, "");
  if (!s || s === "매일") return [0, 1, 2, 3, 4, 5, 6];
  if (s === "평일") return [1, 2, 3, 4, 5];
  if (s === "주말") return [0, 6];
  const out = new Set<number>();
  for (const part of s.split(/[,·]/)) {
    const c = part.replace(/요일$/, "");
    const i = c.length === 1 ? DAY.indexOf(c) : -1;
    if (i < 0) throw new Error(`요일을 모르겠다: '${part}' (매일·평일·주말·월,수,금)`);
    out.add(i);
  }
  return [...out].sort();
}
export const daysText = (d: number[]) => d.length === 7 ? "매일" : d.join() === "1,2,3,4,5" ? "평일" : d.join() === "0,6" ? "주말" : d.map((n) => DAY[n]).join(",");

export function list() { return list_.map((s) => ({ ...s, daysText: daysText(s.days), running: running.has(s.name) })); }

export function add(b: Record<string, unknown>): Schedule {
  const name = String(b.name ?? "");
  if (!NAME_RE.test(name)) throw new Error("예약 이름은 한글·영문·숫자·_- 로 1~40자");
  const time = String(b.time ?? "");
  const tm = /^(\d{1,2}):(\d{2})$/.exec(time);
  if (!tm || +tm[1] > 23 || +tm[2] > 59) throw new Error("time 은 HH:MM (예: 09:00)");
  const device = canonicalDevice(String(b.device ?? ""), cfg);
  if (!Object.hasOwn(cfg.devices, device)) throw new Error(`등록되지 않은 폰: '${String(b.device ?? "")}' — 예약은 폰 이름을 꼭 적는다`);
  const routine = b.routine ? String(b.routine) : undefined;
  const text = b.text ? String(b.text).replace(/\u0000/g, "").trim() : undefined;
  if (!routine === !text) throw new Error("routine(루틴 이름) 과 text(한 문장) 중 하나만");
  if (routine) routines.load(routine);   // 없는 루틴이면 여기서 거부
  if (text && text.length > 2000) throw new Error("text 는 2000자까지");
  const notify = (b.notify ?? "always") as Policy;
  if (!["always", "fail", "never"].includes(notify)) throw new Error("notify 는 always·fail·never");
  const vars = b.vars && typeof b.vars === "object" ? Object.fromEntries(Object.entries(b.vars as object).map(([k, v]) => [k, String(v)])) : undefined;
  const s: Schedule = {
    name, device, routine, text, vars: vars && Object.keys(vars).length ? vars : undefined,
    time: `${tm[1].padStart(2, "0")}:${tm[2]}`, days: parseDays(b.days), notify, once: b.once === true || undefined,
    enabled: true, since: new Date().toISOString(),
  };
  commit(() => { list_ = [...list_.filter((x) => x.name !== name), s]; });   // 같은 이름은 바꿔 넣기
  hub.log({ ev: "schedule_add", name, device, time: s.time, days: s.days, kind: routine ? "routine" : "task" });
  return s;
}
export function remove(name: string): boolean {
  if (!find(name)) return false;
  commit(() => { list_ = list_.filter((s) => s.name !== name); });
  return true;
}
export function toggle(name: string, on: boolean): Schedule {
  const s = find(name);
  if (!s) throw new Error(`예약 '${name}' 없음`);
  const before = { enabled: s.enabled, since: s.since };
  s.enabled = on;
  if (on) s.since = new Date().toISOString();   // 꺼 둔 사이 지나간 차례를 '놓침'으로 알리지 않게
  try { persist(); } catch (e) { Object.assign(s, before); throw e; }
  return s;
}

/** 지금 한 번 돌리기(시험·수동). 끝나길 기다리지 않는다 */
export function runNow(name: string): { started: true } {
  const s = find(name);
  if (!s) throw new Error(`예약 '${name}' 없음`);
  if (running.has(name)) throw new Error("이미 도는 중");
  void fire(s, Date.now() + 60_000, "수동");
  return { started: true };
}

function startOne(s: Schedule): tasks.Task {
  const device = hub.resolveDevice(s.device);   // 연결 안 됨 → 던짐
  return s.routine ? routines.run(s.routine, device, { vars: s.vars, heal: true }) : tasks.start(device, s.text!, "schedule");
}

async function fire(s: Schedule, deadline: number, why: string) {
  running.add(s.name);
  let fin: Final;
  try {
    let t: tasks.Task | null = null, last = "";
    for (;;) {
      // 기다리는 사이 지워지거나 꺼졌으면 그만둔다
      if (find(s.name) !== s || (why === "예약" && !s.enabled && !s.once)) return;
      // 맥이 잠들었다 깨면 타이머가 늦게 온다 — 기한을 넘겼으면 폰을 건드리지 않는다
      if (Date.now() > deadline) { last = last || "예약 시각에서 너무 늦음"; break; }
      try { t = startOne(s); break; }
      catch (e) {
        last = (e as Error).message;
        // 폰이 끊겼거나 다른 작업 중일 때만 기다린다(루틴 없음 같은 건 바로 실패)
        if (!/연결|작업 중/.test(last) || Date.now() + RETRY_MS > deadline) break;
        await sleep(RETRY_MS);
      }
    }
    hub.log({ ev: "schedule_fire", name: s.name, why, task: t?.id, err: t ? undefined : last.slice(0, 120) });
    fin = t ? await settle(t.id) : { state: "error", outcome: "fail", result: `시작하지 못했어요: ${last}`, id: "" };
  } catch (e) {
    fin = { state: "error", outcome: "fail", result: `예약 실행 오류: ${(e as Error).message}`, id: "" };
  } finally { running.delete(s.name); }
  if (find(s.name) === s) {   // 그사이 같은 이름으로 바꿔 넣은 예약엔 옛 결과를 적지 않는다
    s.last = { at: new Date().toISOString(), mark: mark(fin), result: fin.result.slice(0, 500), task: fin.id || undefined };
    try { persist(); } catch (e) { hub.log({ ev: "schedule_persist_fail", err: (e as Error).message }); }
  }
  await report(`예약 '${s.name}'`, fin, s.notify);
}

const pad = (n: number) => String(n).padStart(2, "0");

/** 30초마다: 차례가 됐는데 아직 처리 안 한 예약을 돌린다(자정을 막 넘긴 어제 차례도 본다) */
export function tick(now = new Date()) {
  for (const s of list_) {
    if (!s.enabled || running.has(s.name)) continue;
    const [h, m] = s.time.split(":").map(Number);
    for (const back of [1, 0]) {
      const slot = new Date(now.getFullYear(), now.getMonth(), now.getDate() - back, h, m, 0, 0);
      const late = now.getTime() - slot.getTime();
      if (late < 0 || (back && late > GRACE_MS) || !s.days.includes(slot.getDay())) continue;
      const key = `${slot.getFullYear()}-${pad(slot.getMonth() + 1)}-${pad(slot.getDate())} ${s.time}`;
      // 이미 처리한 차례이거나 그보다 옛 차례(시계가 되돌아간 경우)는 다시 돌리지 않는다
      if ((s.lastKey && key <= s.lastKey) || slot.getTime() < Date.parse(s.since)) continue;
      const before = { lastKey: s.lastKey, enabled: s.enabled };
      s.lastKey = key;              // 먼저 적어 두 번 돌지 않게(적은 뒤 서버가 죽으면 그 차례는 건너뜀 — 두 번보다 낫다)
      if (s.once) s.enabled = false;   // 한 번만 예약은 시작과 함께 끈다(끝나기 전에 서버가 죽어도 다시 안 돌게)
      try { persist(); } catch (e) {
        Object.assign(s, before);   // 저장이 안 되면 돌리지 않고 다음 틱에 다시 본다
        hub.log({ ev: "schedule_persist_fail", err: (e as Error).message });
        break;
      }
      if (late > GRACE_MS) {
        // 서버가 꺼져 있었거나 맥이 자고 있었다 — 늦게 돌리지 않고 놓쳤다고 알린다
        hub.log({ ev: "schedule_missed", name: s.name, key });
        s.last = { at: now.toISOString(), mark: "⏰ 놓침", result: "예약 시각에 서버가 꺼져 있었어요" };
        try { persist(); } catch { /* 다음 저장 때 같이 */ }
        if (s.notify !== "never") void push(`📲 예약 '${s.name}' ⏰ 놓침`, `${key} 차례를 못 돌렸어요(중계 서버가 꺼져 있었거나 맥이 잠들어 있었음).`);
      } else void fire(s, slot.getTime() + GRACE_MS, "예약");
      break;
    }
  }
}

export function init(c: Pick<Config, "devices" | "aliases">) {
  cfg = c;
  list_ = loadFile();
  setInterval(() => { try { tick(); } catch (e) { hub.log({ ev: "schedule_tick_fail", err: (e as Error).message }); } }, 30_000).unref();
  setTimeout(() => { try { tick(); } catch { /* 다음 차례에 */ } }, 5000).unref();
}

/** 명령 API: GET /schedules · POST /schedule/add|delete|on|off|run */
export function api(method: string, url: string, body: Record<string, unknown>): unknown {
  if (method === "GET" && url === "/schedules") return { schedules: list() };
  if (method !== "POST") return undefined;
  const name = String(body.name ?? "");
  switch (url) {
    case "/schedule/add": return add(body);
    case "/schedule/delete": return { ok: remove(name) };
    case "/schedule/on": return toggle(name, true);
    case "/schedule/off": return toggle(name, false);
    case "/schedule/run": return runNow(name);
  }
  return undefined;
}
