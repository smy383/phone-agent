// 손님(외부 AI 서비스) 통로 — <publicUrl>/api/... 를 손님 토큰으로 받아 로컬 명령 API 로 넘긴다.
// - 손님 토큰은 config.guests {이름: 토큰}. 관리자 토큰은 밖에 절대 안 나간다(여기서 서버가 대신 붙임)
// - 즉시 끄기: ~/.phone-agent/guest_OFF 파일(모든 손님) · guest_OFF_<이름>(그 손님만)
// - 막는 것: 새 폰 등록(/enroll), 루틴·예약 지우기, 내부용 task 필드, /task(클로드 대리 조작) · 손님이 시킨 작업은 끝나면 항상 알림
import { existsSync } from "node:fs";
import { request, type IncomingMessage, type ServerResponse } from "node:http";
import { HOME_DIR, type Config } from "./config.ts";
import { bearer, safeEqual } from "./auth.ts";
import * as hub from "./hub.ts";

const ALLOW: Array<[string, RegExp]> = [
  ["GET", /^\/devices$/],
  ["GET", /^\/tasks$/],
  ["GET", /^\/task\/[a-z0-9]{8}$/],
  ["POST", /^\/task\/[a-z0-9]{8}\/cancel$/],
  ["GET", /^\/routines$/],
  ["POST", /^\/routine\/run$/],
  ["POST", /^\/cmd$/],
];
const NOTIFY_ALWAYS = /^\/routine\/run$/;
// 12/13 사용자 결정: 손님은 '직접 조작(/cmd)·루틴 재생'만 — 우리 클로드가 대신 조작하는 길(/task·루틴 AI 복구·요약·예약 — 예약은 루틴을 AI 복구로 돌림)은 막는다(우리 사용량 0)
const RATE = 120;                 // 손님 한 명당 1분 최대 요청 수
const LIMIT = 12 * 1024 * 1024;   // hw play 소리 파일 때문에 크게
const hits = new Map<string, number[]>();
const busy = new Map<string, number>();   // 손님별 동시 요청 수
const MAX_BUSY = 4;
const DENY_CMD = new Set(["usbadb", "update"]);   // 새 폰 등록용 USB adb·앱 업데이트는 관리자만

export function guestFor(cfg: Config, tok: string): string | null {
  let found: string | null = null;
  for (const [name, t] of Object.entries(cfg.guests)) if (safeEqual(t, tok) && found === null) found = name;
  return found;
}

function send(res: ServerResponse, code: number, body: unknown): void {
  res.statusCode = code;
  res.setHeader("content-type", "application/json; charset=utf-8");
  res.end(JSON.stringify(body));
}

function rateOk(name: string): boolean {
  const now = Date.now();
  const arr = (hits.get(name) ?? []).filter((t) => now - t < 60_000);
  if (arr.length >= RATE) { hits.set(name, arr); return false; }
  arr.push(now); hits.set(name, arr);
  return true;
}

function readBody(req: IncomingMessage): Promise<Buffer> {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks: Buffer[] = [];
    req.on("data", (c: Buffer) => {
      size += c.length;
      if (size > LIMIT) { reject(new Error("본문이 너무 큼")); req.destroy(); return; }
      chunks.push(c);
    });
    req.on("end", () => resolve(Buffer.concat(chunks)));
    req.on("error", reject);
  });
}

/** /api/... 요청 처리. 인증 실패면 false(호출한 쪽이 실패 횟수를 센다) */
export async function handle(cfg: Config, req: IncomingMessage, res: ServerResponse, path: string): Promise<boolean> {
  const tok = bearer(req.headers.authorization);
  const name = tok ? guestFor(cfg, tok) : null;
  if (!name) { send(res, 401, { error: "unauthorized" }); return false; }
  if (existsSync(`${HOME_DIR}/guest_OFF`) || existsSync(`${HOME_DIR}/guest_OFF_${name}`)) { send(res, 403, { error: "꺼져 있음" }); return true; }
  if (!rateOk(name)) { send(res, 429, { error: "1분 요청 한도 초과" }); return true; }
  if ((busy.get(name) ?? 0) >= MAX_BUSY) { send(res, 429, { error: `동시 요청은 ${MAX_BUSY}개까지` }); return true; }
  busy.set(name, (busy.get(name) ?? 0) + 1);
  try { await forward(cfg, req, res, name); } finally { busy.set(name, Math.max(0, (busy.get(name) ?? 1) - 1)); }
  return true;
}

async function forward(cfg: Config, req: IncomingMessage, res: ServerResponse, name: string): Promise<void> {
  const path = new URL(req.url ?? "/", "http://x").pathname;
  const sub = path.slice("/api".length) || "/";
  const method = req.method ?? "GET";
  if (!ALLOW.some(([m, re]) => m === method && re.test(sub))) { send(res, 403, { error: "허용 안 된 요청" }); return; }

  let body: Buffer = Buffer.alloc(0);
  let summary = "";
  try {
    if (method === "POST") {
      const raw = await readBody(req);
      const obj = raw.length ? JSON.parse(raw.toString("utf8")) : {};
      if (!obj || typeof obj !== "object" || Array.isArray(obj)) throw new Error("본문은 JSON 객체");
      if (sub === "/cmd") {
        delete obj.task;                                // 내부 작업 표시는 손님이 못 붙인다
        if (typeof obj.cmd !== "string" || DENY_CMD.has(obj.cmd)) throw new Error("허용 안 된 명령");
      }
      if (NOTIFY_ALWAYS.test(sub)) obj.notify = "always"; // 손님이 시킨 일은 끝나면 항상 알림
      if (sub === "/routine/run") { obj.heal = false; obj.summarize = false; }   // AI 복구·요약 없이 재생만
      body = Buffer.from(JSON.stringify(obj));
      summary = String(obj.text ?? obj.name ?? obj.cmd ?? "").slice(0, 80);
      if (obj.cmd === "hw" && obj.args?.op) summary = `hw ${String(obj.args.op)}`;
      hub.log({ ev: "guest", guest: name, path: sub, device: obj.device ?? null, what: summary });
    } else {
      hub.log({ ev: "guest", guest: name, path: sub });
    }
  } catch (e) { send(res, 400, { error: (e as Error).message }); return; }

  await new Promise<void>((resolve) => {
    const up = request({
      host: "127.0.0.1", port: cfg.apiPort, method, path: sub,
      headers: { host: `127.0.0.1:${cfg.apiPort}`, authorization: `Bearer ${cfg.adminToken}`, "content-type": "application/json", "content-length": String(body.length) },
      timeout: 210_000,
    }, (r) => {
      res.statusCode = r.statusCode ?? 502;
      res.setHeader("content-type", String(r.headers["content-type"] ?? "application/json"));
      r.pipe(res);
      r.on("end", resolve); r.on("error", () => { res.destroy(); resolve(); });
    });
    up.on("timeout", () => up.destroy(new Error("시간 초과")));
    up.on("error", (e) => { if (!res.headersSent) send(res, 502, { error: e.message }); else res.destroy(); resolve(); });
    res.on("close", () => { if (!res.writableFinished) up.destroy(); });   // 손님이 끊으면 로컬 요청도 정리
    up.end(body);
  });
}
