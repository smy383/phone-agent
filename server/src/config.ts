// 설정 읽기 — ~/.phone-agent/config.json (600). 토큰은 여기에만 둔다(git 밖).
import { readFileSync, statSync, writeFileSync, renameSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";

export const HOME_DIR = join(homedir(), ".phone-agent");
export const CONFIG_PATH = join(HOME_DIR, "config.json");
export const LOG_DIR = join(HOME_DIR, "log");

export interface Config {
  /** 폰 이름 → 폰 접속 토큰 (폰마다 다른 토큰) */
  devices: Record<string, string>;
  /** MCP·로컬 도구가 중계 API 를 부를 때 쓰는 토큰 */
  adminToken: string;
  /** 폰이 붙는 웹소켓 포트(터널로 공개) */
  wsPort: number;
  /** 명령 API 포트(127.0.0.1 전용, 터널에 안 올림) */
  apiPort: number;
  /** 부르는 이름 → 폰 이름 (예: "거실 태블릿" → "tab"). 한글 별명으로 부를 때 */
  aliases: Record<string, string>;
  /** 폰이 인터넷에서 붙는 공개 주소(터널 주소, 예: "https://phone.example.com") — 새 폰 등록·무선 업데이트에 씀 */
  publicUrl?: string;
  /** 작업 결과 알림 웹훅(선택). POST {title, body} — token 이 있으면 Authorization: Bearer */
  notify?: { url: string; token?: string };
}

/** 부르는 이름을 폰 이름으로 — 공백·끝의 '폰' 은 무시("거실 폰" = "거실") */
export function canonicalDevice(name: string, c: Pick<Config, "devices" | "aliases">): string {
  if (Object.hasOwn(c.devices, name)) return name;
  const key = name.replace(/\s+/g, "").replace(/폰$/, "");
  for (const [a, d] of Object.entries(c.aliases)) if (a.replace(/\s+/g, "").replace(/폰$/, "") === key) return d;
  return name;
}

let loadedMtime = 0;

export function loadConfig(): Config {
  const st = statSync(CONFIG_PATH);
  loadedMtime = st.mtimeMs;
  if ((st.mode & 0o077) !== 0) {
    throw new Error(`${CONFIG_PATH} 권한이 너무 넓다(chmod 600 필요)`);
  }
  return validate(JSON.parse(readFileSync(CONFIG_PATH, "utf8")) as Partial<Config>);
}

function validate(c: Partial<Config>): Config {
  if (!c.devices || typeof c.devices !== "object") throw new Error("config.devices 없음");
  if (typeof c.adminToken !== "string" || c.adminToken.length < 32) throw new Error("config.adminToken 이 없거나 짧다");
  for (const [name, tok] of Object.entries(c.devices)) {
    if (typeof tok !== "string" || tok.length < 32) throw new Error(`기기 ${name} 토큰이 짧다`);
  }
  const all = [c.adminToken, ...Object.values(c.devices)];
  if (new Set(all).size !== all.length) throw new Error("토큰이 겹친다 — 폰마다·관리자 토큰을 모두 다르게");
  const aliases: Record<string, string> = {};
  for (const [a, d] of Object.entries((c as { aliases?: unknown }).aliases ?? {})) {
    if (typeof d !== "string" || !Object.hasOwn(c.devices, d)) throw new Error(`별명 ${a} 이 없는 폰(${String(d)})을 가리킨다`);
    aliases[a] = d;
  }
  // 공백·'폰' 을 뺀 이름이 겹치면(다른 폰을 가리키거나 폰 이름과 같으면) 엉뚱한 폰에 명령이 갈 수 있다 → 시작 거부
  const norm = (n: string) => n.replace(/\s+/g, "").replace(/폰$/, "");
  const seen = new Map<string, string>(Object.keys(c.devices).map((d) => [norm(d), d]));
  for (const [a, d] of Object.entries(aliases)) {
    const k = norm(a), prev = seen.get(k);
    if (prev !== undefined && prev !== d) throw new Error(`별명 ${a} 이 다른 이름과 겹친다`);
    seen.set(k, d);
  }
  if (c.publicUrl !== undefined && !/^https:\/\/[A-Za-z0-9.-]+(:\d{1,5})?\/?$/.test(c.publicUrl)) throw new Error("config.publicUrl 형식(https://호스트)");
  if (c.notify !== undefined && (typeof c.notify?.url !== "string" || !/^https:\/\//.test(c.notify.url))) throw new Error("config.notify.url 형식(https://...)");
  return { devices: c.devices, adminToken: c.adminToken, wsPort: c.wsPort ?? 8798, apiPort: c.apiPort ?? 8799, aliases,
    publicUrl: c.publicUrl, notify: c.notify };
}

export const DEVICE_RE = /^[a-z][a-z0-9_-]{1,19}$/;

/**
 * 새 폰 등록(USB 등록용) — 설정 파일을 다시 읽어 폰·토큰·별명을 넣고 검증한 뒤 저장(600, 원자적 교체).
 * 돌고 있는 서버의 설정 객체(live)도 같은 객체를 고쳐 바로 반영한다(토큰 확인·별명 찾기가 이 객체를 본다).
 */
export function addDevice(live: Config, name: string, token: string, alias?: string): void {
  if (!DEVICE_RE.test(name)) throw new Error("폰 이름은 영문 소문자로 시작, 영문 소문자·숫자·_- 2~20자");
  editConfig(live, (raw) => {
    raw.devices = { ...raw.devices, [name]: token };
    if (alias) raw.aliases = { ...(raw.aliases ?? {}), [alias]: name };
  });
}

/** 등록이 중간에 실패했을 때 새로 넣은 폰을 되돌린다(그 토큰이 그대로일 때만) */
export function removeDevice(live: Config, name: string, token: string): void {
  editConfig(live, (raw) => {
    if (raw.devices?.[name] !== token) return;
    delete raw.devices[name];
    for (const [a, d] of Object.entries(raw.aliases ?? {})) if (d === name) delete raw.aliases[a];
  });
}

function editConfig(live: Config, change: (raw: Record<string, any>) => void): void {
  const raw = JSON.parse(readFileSync(CONFIG_PATH, "utf8")) as Record<string, any>;
  change(raw);
  const next = validate(raw);   // 겹침·형식 오류면 여기서 던지고 아무것도 안 바꾼다
  const tmp = `${CONFIG_PATH}.${process.pid}.${Date.now()}.tmp`;
  writeFileSync(tmp, JSON.stringify(raw, null, 1), { mode: 0o600 });
  renameSync(tmp, CONFIG_PATH);
  loadedMtime = statSync(CONFIG_PATH).mtimeMs;
  for (const k of Object.keys(live.devices)) if (!Object.hasOwn(next.devices, k)) delete live.devices[k];
  Object.assign(live.devices, next.devices);
  for (const k of Object.keys(live.aliases)) if (!Object.hasOwn(next.aliases, k)) delete live.aliases[k];
  Object.assign(live.aliases, next.aliases);
}

/**
 * 설정 파일이 마지막으로 읽은 뒤 바뀌었으면 폰·별명만 다시 읽어 돌고 있는 설정(live)에 반영한다.
 * (tools/adb-enroll.mjs 로 USB 등록한 새 폰이 서버 재시작 없이 붙게) — 바뀐 게 없으면 false
 */
export function reloadDevices(live: Config): boolean {
  let st;
  try { st = statSync(CONFIG_PATH); } catch { return false; }
  if (st.mtimeMs === loadedMtime || (st.mode & 0o077) !== 0) return false;
  let raw: any, next: Config;
  try { raw = JSON.parse(readFileSync(CONFIG_PATH, "utf8")); } catch { return false; }
  try { next = validate(raw as Partial<Config>); }
  catch (e) {
    // 잘못된 설정이어도 '지운·바꾼 토큰'은 바로 막는다(새 폰 추가는 고칠 때까지 보류)
    console.error(`설정 오류 — 새 내용은 적용 안 함: ${(e as Error).message}`);
    const rd = raw && typeof raw.devices === "object" ? raw.devices : {};
    let cut = false;
    for (const k of Object.keys(live.devices)) if (!Object.hasOwn(rd, k) || rd[k] !== live.devices[k]) { delete live.devices[k]; cut = true; }
    return cut;
  }
  loadedMtime = st.mtimeMs;
  for (const k of Object.keys(live.devices)) if (!Object.hasOwn(next.devices, k)) delete live.devices[k];
  Object.assign(live.devices, next.devices);
  for (const k of Object.keys(live.aliases)) if (!Object.hasOwn(next.aliases, k)) delete live.aliases[k];
  Object.assign(live.aliases, next.aliases);
  return true;
}
