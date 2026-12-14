// 맥에서 바로 명령 보내 보기: node src/cli.ts <명령> ['{"x":1}'] [기기]
//   node src/cli.ts devices · node src/cli.ts tree '{}' myphone · node src/cli.ts tap '{"x":540,"y":1200}' myphone
//   node src/cli.ts task "한 문장" myphone [--save 루틴이름] [--engine codex|claude]   ← AI 가 알아서 조작, 성공하면 루틴으로 저장
//   node src/cli.ts routine list | run 이름 myphone [--set 키=값] [--no-heal] [--raw] | save 이름 <작업id> | delete 이름
//   node src/cli.ts schedule list | add 이름 myphone --routine 루틴 | --task "문장" --at 09:00 [--days 매일|평일|주말|월,수,금] [--set 키=값] [--notify always|fail|never] [--once]
//                   | run 이름(지금 한 번) | on 이름 | off 이름 | delete 이름
//   task·routine run 에 --notify 를 붙이면 끝났을 때 알림(config.notify)
//   node src/cli.ts enroll 새이름 --via myphone [--alias 한글별명] [--repair]   ← via 폰에 USB 로 꽂힌 폰을 등록(앱 설치·권한·토큰)
//   node src/cli.ts usbcheck --via myphone   ← 등록 없이 USB adb 연결만 시험
//   node src/cli.ts usbadb '{"op":"list"}' myphone   ← via 폰에 꽂힌 USB 장치 보기(connect·shell{cmd}·close 도 같은 방식)
import { writeFileSync, mkdirSync } from "node:fs";
import { join } from "node:path";
import { loadConfig, HOME_DIR } from "./config.ts";

const cfg = loadConfig();
const argv = process.argv.slice(2);
const flag = (n: string) => { const i = argv.indexOf(n); if (i < 0) return undefined; const v = argv[i + 1]; argv.splice(i, 2); return v; };
const has = (n: string) => { const i = argv.indexOf(n); if (i < 0) return false; argv.splice(i, 1); return true; };
const H = { authorization: `Bearer ${cfg.adminToken}`, "content-type": "application/json" };
const API = `http://127.0.0.1:${cfg.apiPort}`;
const post = async (p: string, body: unknown) => (await fetch(`${API}${p}`, { method: "POST", headers: H, body: JSON.stringify(body) })).json() as any;
const get = async (p: string) => (await fetch(`${API}${p}`, { headers: H })).json() as any;

/** 작업이 끝날 때까지 단계 출력(루틴이 막혀 AI 로 넘어가면 그 작업을 이어서 따라감) */
let current = "";
process.on("SIGINT", async () => {
  if (current) await post(`/task/${current}/cancel`, {}).catch(() => {});
  console.error("취소 요청함"); process.exit(130);
});
async function follow(id: string): Promise<any> {
  current = id;
  let seen = 0;
  for (;;) {
    await new Promise((r) => setTimeout(r, 1500));
    const t = await get(`/task/${id}`);
    for (; seen < t.steps.length; seen++) console.error(`  ${seen + 1}. ${t.steps[seen]}`);
    if (t.state === "running") continue;
    if (t.next) { console.error(`[${t.state}] ${t.result ?? ""}\n→ AI 작업 ${t.next} 로 이어감`); return follow(t.next); }
    console.log(`[${t.state}${t.outcome && t.outcome !== "unknown" ? "/" + t.outcome : ""}${t.engine ? " · " + t.engine : ""}] ${t.result ?? ""}`);
    return t;
  }
}

const notify = argv[0] !== "schedule" && has("--notify");   // 예약의 --notify 는 값(always|fail|never)을 받는다
const [cmd = "devices", a1 = "{}", a2, a3] = argv;
if (cmd === "task") {
  const save = flag("--save");
  const engine = flag("--engine");   // claude(기본) | codex
  const [, text, device] = argv;
  const r = await post("/task", { text, device, engine, notify });
  if (!r.id) { console.error(r.error ?? r); process.exit(1); }
  console.error(`작업 ${r.id} 시작 (Ctrl+C = 취소)`);
  const t = await follow(r.id);
  if (save && t.state === "done" && t.outcome === "partial") console.error("일부만 해낸 작업이라 루틴으로 저장하지 않음");
  else if (save && t.state === "done") {
    const s = await post("/routine/save", { name: save, task: t.id });
    console.error(s.error ? `루틴 저장 실패: ${s.error}` : `루틴 '${save}' 저장(${s.steps.length}단계)`);
  }
  process.exit(t.state !== "done" ? 2 : t.outcome === "partial" ? 3 : 0);
} else if (cmd === "routine") {
  const sets = [] as string[];
  for (let v; (v = flag("--set")); ) sets.push(v);
  const heal = !has("--no-heal"), raw = has("--raw");
  const [, sub, name, dev] = argv;
  if (sub === "list") console.log(JSON.stringify(await get("/routines"), null, 1));
  else if (sub === "save") console.log(JSON.stringify(await post("/routine/save", { name, task: dev }), null, 1));
  else if (sub === "delete") console.log(JSON.stringify(await post("/routine/delete", { name })));
  else if (sub === "show") console.log(JSON.stringify((await get("/routines")).routines.find((r: any) => r.name === name) ?? "없음", null, 1));
  else if (sub === "run") {
    const vars = Object.fromEntries(sets.map((s) => [s.split("=")[0], s.split("=").slice(1).join("=")]));
    const r = await post("/routine/run", { name, device: dev, vars, heal, notify, ...(raw ? { summarize: false } : {}) });
    if (!r.id) { console.error(r.error ?? r); process.exit(1); }
    console.error(`루틴 '${name}' 재생 ${r.id}`);
    const t = await follow(r.id);
    process.exit(t.state === "done" ? 0 : 2);
  } else { console.error("routine list | run 이름 [기기] | save 이름 <작업id> | delete 이름"); process.exit(1); }
} else if (cmd === "schedule") {
  const sets = [] as string[];
  for (let v; (v = flag("--set")); ) sets.push(v);
  const routine = flag("--routine"), text = flag("--task"), time = flag("--at"), days = flag("--days"), pol = flag("--notify"), once = has("--once");
  const [, sub = "list", name, device] = argv;
  let r: any;
  if (sub === "list") {
    r = await get("/schedules");
    if (!r.schedules) { console.error(r.error ?? r); process.exit(1); }
    for (const s of r.schedules ?? []) console.log(`${s.enabled ? "●" : "○"} ${s.name}  ${s.daysText} ${s.time}  ${s.device}  ${s.routine ? "루틴 " + s.routine : "AI: " + String(s.text).slice(0, 30)}  알림 ${s.notify}${s.once ? " · 한 번만" : ""}${s.last ? `\n    마지막 ${new Date(s.last.at).toLocaleString("ko-KR", { month: "numeric", day: "numeric", hour: "2-digit", minute: "2-digit", hour12: false })} ${s.last.mark} ${String(s.last.result).split("\n")[0].slice(0, 60)}` : ""}`);
    if (!r.schedules?.length) console.log("(예약 없음)");
    process.exit(0);
  }
  if (sub === "add") {
    const vars = Object.fromEntries(sets.map((s) => [s.split("=")[0], s.split("=").slice(1).join("=")]));
    r = await post("/schedule/add", { name, device, routine, text, time, days, vars, notify: pol, once });
  } else if (["delete", "on", "off", "run"].includes(sub)) r = await post(`/schedule/${sub}`, { name });
  else { console.error("schedule list | add 이름 기기 --routine 루틴|--task 문장 --at HH:MM [--days ..] | run|on|off|delete 이름"); process.exit(1); }
  console.log(JSON.stringify(r, null, 1));
  process.exit(r?.error ? 1 : 0);
} else if (cmd === "enroll") {
  const via = flag("--via"), alias = flag("--alias"), repair = has("--repair");
  const [, name] = argv;
  if (!name || !via) { console.error("enroll 새이름 --via 꽂아준폰 [--alias 별명] [--repair]"); process.exit(1); }
  // @ts-ignore — 빌드된 APK 를 서버 배포 폴더에 올린다(없으면 실패)
  const { stage } = await import("../../tools/stage-apk.mjs");
  const s = stage();
  console.error(`APK ${s.versionName}(${s.versionCode}) 준비`);
  const r = await post("/enroll", { via, name, alias, repair });
  if (!r.id) { console.error(r.error ?? r); process.exit(1); }
  console.error(`등록 작업 ${r.id} — ${via} 폰 띠에 진행이 보여요 (Ctrl+C = 취소)`);
  const t = await follow(r.id);
  process.exit(t.state === "done" ? 0 : 2);
} else if (cmd === "usbcheck") {
  // 등록 없이 USB adb 만 시험: 연결 → 기기 정보 → 작은 파일 보내기·지우기 → 닫기
  const via = flag("--via");
  if (!via) { console.error("usbcheck --via 꽂아준폰"); process.exit(1); }
  const u = async (args: Record<string, unknown>, ms: number) => {
    const r = await post("/cmd", { device: via, cmd: "usbadb", args, timeoutMs: ms });
    if (!r.ok) { console.error("실패:", r.error); process.exit(2); }
    return r.result;
  };
  console.error("연결 중 — 상대 폰에 'USB 디버깅 허용' 창이 뜨면 '항상 허용' 체크 후 허용 (최대 100초)");
  const c = await u({ op: "connect", timeoutMs: 100_000 }, 130_000);
  console.log("연결:", c.label, "|", String(c.banner).slice(0, 80));
  const sh = async (cmd: string) => String((await u({ op: "shell", cmd, conn: c.conn }, 40_000)).out).trim();
  console.log("기기:", await sh("echo $(getprop ro.product.model) 안드로이드 $(getprop ro.build.version.release)"));
  console.log("앱:", (await sh("dumpsys package org.mogee.phoneagent | grep -m1 versionName")) || "(없음)");
  console.log("셸 id:", await sh("id -u"));
  await u({ op: "close", conn: c.conn }, 10_000);
  console.log("✅ USB adb 정상");
  process.exit(0);
} else if (cmd === "devices") {
  console.log(JSON.stringify(await get("/devices"), null, 1));
} else {
  const args = JSON.parse(a1);
  const r = await post("/cmd", { device: a2, cmd, args, timeoutMs: cmd === "hw" && (args.op === "music" || args.op === "music_next") ? 45_000 : 30_000 });
  if (cmd === "screenshot" && r.ok) {
    const dir = join(HOME_DIR, "shots");
    mkdirSync(dir, { recursive: true, mode: 0o700 });
    const out = join(dir, `shot-${Date.now()}.jpg`);
    writeFileSync(out, Buffer.from(r.result.jpeg, "base64"), { mode: 0o600, flag: "wx" });
    r.result.jpeg = `(저장: ${out})`;
  }
  console.log(JSON.stringify(r, null, 1));
  void a3;
}
