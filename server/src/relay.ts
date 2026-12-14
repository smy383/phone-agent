// 중계 서버 — 폰(웹소켓, 터널로 공개) ↔ 명령 API(127.0.0.1 전용)
import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import { createReadStream, statSync } from "node:fs";
import { homedir } from "node:os";
import { WebSocketServer } from "ws";
import { loadConfig, reloadDevices } from "./config.ts";
import { bearer, deviceForToken, safeEqual } from "./auth.ts";
import * as hub from "./hub.ts";
import * as tasks from "./tasks.ts";
import * as routines from "./routines.ts";
import * as schedules from "./schedules.ts";
import * as enroll from "./enroll.ts";
import * as guest from "./guest.ts";
import { watch, type Policy } from "./notify.ts";
import { tapTarget, note } from "./actions.ts";
import { targetFor, type Target } from "./find.ts";

const cfg = loadConfig();
hub.setNames(cfg);
schedules.init(cfg);
/** 요청의 notify(true·"always"·"fail") → 끝나면 알림 */
const policy = (v: unknown): Policy => (v === true || v === "always" ? "always" : v === "fail" ? "fail" : "never");
const MAX_TIMEOUT = 200_000;   // 사람 승인(mobile_ask_user) 최대 3분 + 여유

// ── 폰 쪽: wss://<publicUrl>/ws ──────────────────────────
const failures = new Map<string, { n: number; until: number; first: number }>();
function clientIp(req: IncomingMessage): string {
  return String(req.headers["cf-connecting-ip"] ?? req.socket.remoteAddress ?? "?");
}
function blocked(ip: string): boolean {
  const f = failures.get(ip);
  return !!f && f.until > Date.now();
}
function fail(ip: string): void {
  if (blocked(ip)) return; // 차단 중 요청은 기한을 늘리지 않는다
  const f = failures.get(ip) ?? { n: 0, until: 0, first: Date.now() };
  f.n += 1;
  if (f.n >= 5) { f.until = Date.now() + 15 * 60_000; f.n = 0; }
  failures.set(ip, f);
}

const wss = new WebSocketServer({ noServer: true, maxPayload: 16 * 1024 * 1024 });
// 앱 자체 업데이트 파일 — 등록된 폰 토큰이 있어야 받는다. 이름은 내용 해시(sha256)라 바꿔치기 불가(폰도 받은 뒤 해시·서명 확인)
const APK_DIR = `${homedir()}/.phone-agent/apk`;
const phoneHttp = createServer((req, res) => {
  if (req.url === "/healthz") { res.end("ok"); return; }
  // 손님(외부 AI) 통로: /api/... (guest.ts)
  let gp = "";
  try { gp = new URL(req.url ?? "/", "http://x").pathname; } catch { /* 아래 404 */ }
  if (gp === "/api" || gp.startsWith("/api/")) {
    const ip = clientIp(req);
    if (blocked(ip)) { res.statusCode = 429; res.end(); return; }
    guest.handle(cfg, req, res, gp).then((ok) => { if (!ok) { fail(ip); hub.log({ ev: "guest_auth_fail", ip }); } })
      .catch(() => { if (!res.headersSent) { res.statusCode = 500; res.end(); } });
    return;
  }
  const m = /^\/apk\/([0-9a-f]{64})\.apk$/.exec(req.url ?? "");
  if (m && req.method === "GET") {
    const ip = clientIp(req);
    const tok = bearer(req.headers.authorization);
    const name = tok && !blocked(ip) ? deviceForToken(cfg.devices, tok) : null;
    if (!name) { fail(ip); hub.log({ ev: "apk_auth_fail", ip }); res.statusCode = 401; res.end(); return; }
    const file = `${APK_DIR}/${m[1]}.apk`;
    let size = 0;
    try { size = statSync(file).size; } catch { res.statusCode = 404; res.end(); return; }
    hub.log({ ev: "apk_download", device: name, sha: m[1].slice(0, 12) });
    res.setHeader("content-type", "application/vnd.android.package-archive");
    res.setHeader("content-length", String(size));
    const rs = createReadStream(file);
    rs.on("error", () => { res.destroy(); });   // 읽기 오류가 서버 전체를 죽이지 않게
    rs.pipe(res);
    return;
  }
  res.statusCode = 404; res.end();
});
phoneHttp.on("upgrade", (req, socket, head) => {
  const ip = clientIp(req);
  let path = "";
  try { path = new URL(req.url ?? "/", "http://x").pathname; } catch { /* 잘못된 주소 → 거부 */ }
  const tok = bearer(req.headers.authorization);
  const name = path === "/ws" && tok && !blocked(ip) ? (deviceForToken(cfg.devices, tok) ?? (reloadDevices(cfg) ? deviceForToken(cfg.devices, tok) : null)) : null;
  if (!name) {
    fail(ip);
    hub.log({ ev: "auth_fail", ip });
    socket.write("HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n");
    socket.destroy();
    return;
  }
  failures.delete(ip);
  wss.handleUpgrade(req, socket, head, (ws) => hub.attach(name, ws));
});
phoneHttp.listen(cfg.wsPort, "127.0.0.1", () => console.log(`폰 웹소켓 127.0.0.1:${cfg.wsPort}/ws`));

// ── 명령 쪽: MCP·로컬 도구 ──────────────────────────────────
function json(res: ServerResponse, code: number, body: unknown): void {
  res.statusCode = code;
  res.setHeader("content-type", "application/json; charset=utf-8");
  res.end(JSON.stringify(body));
}

function readBody(req: IncomingMessage, limit = 1024 * 1024): Promise<string> {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks: Buffer[] = [];
    req.on("data", (c: Buffer) => {
      size += c.length;
      if (size > limit) { reject(new Error("본문이 너무 큼")); req.destroy(); return; }
      chunks.push(c);
    });
    req.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
    req.on("error", reject);
  });
}

const api = createServer(async (req, res) => {
  // 브라우저 DNS 리바인딩 막기 — Host 가 로컬일 때만
  const host = String(req.headers.host ?? "");
  if (!/^(127\.0\.0\.1|localhost)(:\d+)?$/.test(host)) return json(res, 403, { error: "host" });
  const tok = bearer(req.headers.authorization);
  if (!tok || !safeEqual(tok, cfg.adminToken)) return json(res, 401, { error: "unauthorized" });

  try {
    if (req.method === "GET" && req.url === "/devices") return json(res, 200, { devices: hub.list() });
    // 한 문장 작업: POST /task {device?, text} → {id} · GET /task/<id> · POST /task/<id>/cancel · GET /tasks
    if (req.method === "POST" && req.url === "/task") {
      const body = JSON.parse(await readBody(req));
      const text = String(body.text ?? "").replace(/\u0000/g, "").trim();
      if (!text || text.length > 2000) return json(res, 400, { error: "text(1~2000자) 필요" });
      let device: string;
      try { device = hub.resolveDevice(body.device || undefined); }
      catch (e) { return json(res, 409, { error: (e as Error).message }); }
      const engine = body.engine === "claude" || body.engine === "codex" ? body.engine : undefined;
      try {
        const t = tasks.start(device, text, "api", engine);
        watch(t.id, "폰 작업", policy(body.notify));
        return json(res, 200, t);
      } catch (e) { return json(res, 409, { error: (e as Error).message }); }
    }
    if (req.method === "GET" && req.url === "/tasks") return json(res, 200, { tasks: tasks.recent() });
    const tm = /^\/task\/([a-z0-9]{8})(\/cancel)?$/.exec(req.url ?? "");
    if (tm) {
      if (req.method === "POST" && tm[2]) return json(res, 200, { ok: tasks.cancel(tm[1], "API 에서 취소") });
      const t = tasks.get(tm[1]);
      return t ? json(res, 200, t) : json(res, 404, { error: "없는 작업" });
    }
    // 루틴: GET /routines · POST /routine/save {task,name,summarize?} · POST /routine/run {name,device?,vars?,heal?} · POST /routine/delete {name}
    if (req.method === "GET" && req.url === "/routines") return json(res, 200, { routines: routines.list() });
    if (req.method === "POST" && req.url?.startsWith("/routine/")) {
      const body = JSON.parse(await readBody(req));
      const name = String(body.name ?? "");
      try {
        if (req.url === "/routine/save") return json(res, 200, routines.save(name, String(body.task ?? ""), body.summarize !== false));
        if (req.url === "/routine/delete") { routines.remove(name); return json(res, 200, { ok: true }); }
        if (req.url === "/routine/run") {
          const device = hub.resolveDevice(body.device || undefined);
          const vars = body.vars && typeof body.vars === "object" ? Object.fromEntries(Object.entries(body.vars).map(([k, v]) => [k, String(v)])) : {};
          const job = routines.run(name, device, { vars, heal: body.heal !== false, summarize: body.summarize });
          watch(job.id, `루틴 '${name}'`, policy(body.notify));
          return json(res, 200, job);
        }
      } catch (e) { return json(res, 409, { error: (e as Error).message }); }
      return json(res, 404, { error: "not found" });
    }
    // 새 폰 USB 등록: POST /enroll {via, name, alias?, repair?} → 작업(GET /task/<id> 로 진행)
    if (req.method === "POST" && req.url === "/enroll") {
      const body = JSON.parse(await readBody(req));
      try { return json(res, 200, enroll.start(cfg, { via: String(body.via ?? ""), name: String(body.name ?? ""), alias: body.alias, repair: body.repair === true })); }
      catch (e) { return json(res, 409, { error: (e as Error).message }); }
    }
    // 예약: GET /schedules · POST /schedule/add {name,device,routine|text,time,days?,vars?,notify?,once?} · /schedule/delete|on|off|run {name}
    if (req.url === "/schedules" || req.url?.startsWith("/schedule/")) {
      try {
        const out = schedules.api(req.method ?? "", req.url, req.method === "POST" ? JSON.parse(await readBody(req)) : {});
        return out === undefined ? json(res, 404, { error: "not found" }) : json(res, 200, out);
      } catch (e) { return json(res, 409, { error: (e as Error).message }); }
    }
    if (req.method === "POST" && req.url === "/cmd") {
      const body = JSON.parse(await readBody(req, 12 * 1024 * 1024));   // 소리 파일(hw play)만 크다
      if (typeof body.cmd !== "string" || !/^[a-z_]{1,32}$/.test(body.cmd)) return json(res, 400, { error: "cmd" });
      // 작업(claude -p)이 보낸 명령인데 그 작업이 이미 취소·종료됐으면 폰에 보내지 않는다
      if (body.task && !tasks.isActive(String(body.task))) return json(res, 409, { ok: false, error: "작업이 취소·종료됨 — 더 조작하지 말고 끝낼 것" });
      const args = body.args && typeof body.args === "object" ? body.args : {};
      const timeout = Math.min(Math.max(Number(body.timeoutMs) || 20_000, 1000), MAX_TIMEOUT);
      let device: string;
      try { device = hub.resolveDevice(body.device || undefined); }
      catch (e) { return json(res, 409, { ok: false, error: (e as Error).message }); }
      const task = body.task ? String(body.task) : "";
      // 작업 명령은 그 작업의 폰에만 · 작업이 도는 폰에 바깥에서 조작 명령을 끼워 넣지 않는다(읽기는 허용)
      if (task && tasks.get(task)?.device !== device) return json(res, 409, { ok: false, error: "이 작업의 폰이 아니다" });
      if (task) tasks.markTouched(task);
      const READ_ONLY = new Set(["tree", "screenshot", "foreground", "size", "apps", "progress"]);
      const HW_READ = new Set(["status", "sensors", "clipboard_get", "music_status", "stop_sound"]);   // 하드웨어 명령 중 읽기만 하는 것 + 소리 멈춤(작업 중에도 끌 수 있게)
      const owner = tasks.runningOn(device);
      if (!task && owner && !READ_ONLY.has(body.cmd) && !(body.cmd === "hw" && HW_READ.has(String(args.op)))) return json(res, 409, { ok: false, error: `이 폰에서 작업 ${owner} 이 도는 중 — 끝나거나 취소한 뒤에` });
      if (body.cmd === "tap_text") {
        // 글자·id 로 찾아 누르기(중계 서버에서 화면 읽기 → 찾기 → 탭)
        const t: Target = { text: args.text ? String(args.text) : undefined, exact: !!args.exact, id: args.id ? String(args.id) : undefined,
          index: Number.isInteger(args.index) ? Number(args.index) : undefined };
        if (!t.text && !t.id) return json(res, 400, { ok: false, error: "text 나 id 가 필요" });
        const t0 = Date.now();
        try {
          const { el, tree } = await tapTarget(device, t, { waitMs: Math.min(Number(args.waitMs) || 3000, 10_000), alive: () => (task ? tasks.isActive(task) : !tasks.runningOn(device)) });
          if (task) note(task, "tap_text", args, null, { el, tree, target: targetFor(tree, el) ?? t });
          hub.log({ ev: "cmd", device, cmd: "tap_text", ok: true, ms: Date.now() - t0 });
          return json(res, 200, { device, ok: true, result: { tapped: el.text ?? el.label ?? el.hint ?? el.id, x: el.x, y: el.y }, ms: Date.now() - t0 });
        } catch (e) {
          return json(res, 200, { device, ok: false, error: (e as Error).message, ms: Date.now() - t0 });
        }
      }
      const r = await hub.send(device, body.cmd, args, timeout);
      if (task && r.ok) note(task, body.cmd, args, r.result);   // 루틴 녹화
      return json(res, 200, { device, ...r });
    }
    json(res, 404, { error: "not found" });
  } catch (e) {
    json(res, 400, { error: (e as Error).message });
  }
});
api.listen(cfg.apiPort, "127.0.0.1", () => console.log(`명령 API 127.0.0.1:${cfg.apiPort}`));

// 폰 앱에서 직접 시키기 / 멈춤
hub.onPhoneMessage((device, msg) => {
  if (msg.type === "task_start") {
    const text = String(msg.text ?? "").replace(/\u0000/g, "").trim().slice(0, 2000);
    if (!text) return;
    try { tasks.start(device, text, "phone"); }
    catch (e) { hub.event(device, { type: "task_status", state: "error", text: (e as Error).message }); }
  } else if (msg.type === "task_cancel") {
    tasks.cancelDevice(device, "폰에서 멈춤");
  }
});

hub.startHeartbeat();
setInterval(() => {
  const now = Date.now();
  for (const [ip, f] of failures) if (f.until < now && now - f.first > 15 * 60_000) failures.delete(ip);
}, 60_000).unref();
