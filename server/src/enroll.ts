// 새 폰 USB 등록 — 이 앱이 깔린 폰(via)에 다른 폰을 USB 로 꽂으면, via 가 adb 로 앱 설치·권한·토큰까지 넣는다.
// 서버가 순서를 지휘하고 via 앱은 usbadb 기본 명령(connect·shell·install·close)만 한다 → 순서를 바꿔도 앱 업데이트 불필요
import { randomBytes } from "node:crypto";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { HOME_DIR, DEVICE_RE, addDevice, removeDevice, canonicalDevice, type Config } from "./config.ts";
import * as hub from "./hub.ts";
import * as tasks from "./tasks.ts";

const PKG = "org.mogee.phoneagent";
const SVC = `${PKG}/${PKG}.AgentService`;
const MIN_VIA = [0, 5, 0];   // usbadb 가 들어간 앱 버전
const MIN_APK_CODE = 16;     // 0.5.0 — EnrollReceiver 가 있는 첫 버전(그보다 옛 APK 를 새 폰에 깔면 토큰을 못 넣는다)
/** 폰이 붙을 공개 주소 — 환경변수가 우선, 없으면 config.json 의 publicUrl(예: "https://phone.example.com") */
function endpoints(cfg: Config): { ws: string; apk: string } {
  const pub = (process.env.PHONE_AGENT_PUBLIC_URL || cfg.publicUrl || "").replace(/\/+$/, "");
  const ws = process.env.PHONE_AGENT_WS_URL || (pub ? pub.replace(/^https:/, "wss:") + "/ws" : "");
  const apk = process.env.PHONE_AGENT_APK_BASE || (pub ? pub + "/apk" : "");
  if (!/^wss:\/\/[A-Za-z0-9.-]+(:\d{1,5})?\/ws$/.test(ws)) throw new Error("공개 주소 없음 — config.json 에 publicUrl(https://호스트) 을 넣거나 PHONE_AGENT_PUBLIC_URL 지정");
  if (!/^https:\/\/[A-Za-z0-9.-]+(:\d{1,5})?\/apk$/.test(apk)) throw new Error("APK 주소 형식(https://호스트/apk)");
  return { ws, apk };
}
/** 진행 중인 등록이 잡아 둔 이름·별명(서로 다른 폰에서 같은 이름을 동시에 등록하지 않게) */
const reserved = new Set<string>();
const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

export interface EnrollReq { via: string; name: string; alias?: string; repair?: boolean }

class Stop extends Error {}

function newer(v: string | undefined, min: number[]) {
  const p = String(v ?? "0").split(".").map((x) => parseInt(x, 10) || 0);
  for (let i = 0; i < 3; i++) if ((p[i] ?? 0) !== min[i]) return (p[i] ?? 0) > min[i];
  return true;
}

/** 서버에 올려 둔 최신 APK(tools/stage-apk.mjs 가 적음) */
function latestApk(): { sha: string; versionCode: number; versionName: string } {
  try {
    const j = JSON.parse(readFileSync(join(HOME_DIR, "apk", "latest.json"), "utf8"));
    if (/^[0-9a-f]{64}$/.test(j.sha) && Number.isInteger(j.versionCode)) return j;
  } catch { /* 아래 */ }
  throw new Error("올려 둔 APK 정보가 없다 — 먼저 `node tools/stage-apk.mjs`");
}

export function start(cfg: Config, req: EnrollReq): tasks.Task {
  endpoints(cfg);   // 공개 주소가 없으면 시작 전에 거절
  const via = hub.resolveDevice(req.via);
  const name = String(req.name ?? "");
  if (!DEVICE_RE.test(name)) throw new Error("폰 이름은 영문 소문자로 시작, 영문 소문자·숫자·_- 2~20자 (예: escape1)");
  const exists = Object.hasOwn(cfg.devices, name);
  if (exists && !req.repair) throw new Error(`'${name}' 은 이미 있는 폰 — 다시 설치·설정하려면 repair`);
  if (!exists && req.repair) throw new Error(`'${name}' 은 없는 폰 — repair 빼고 새로 등록`);
  // 지금 붙어 있는 폰을 repair 하면 꽂힌 '다른' 폰에 같은 토큰이 들어갈 수 있다 → 끊긴 폰만
  if (req.repair && hub.list().some((d) => d.name === name)) throw new Error(`'${name}' 은 지금 서버에 붙어 있음 — repair 는 연결이 끊긴 폰만(꽂힌 폰이 '${name}' 이 맞는지 확인)`);
  if (name === via) throw new Error("꽂아 준 폰 자신을 등록할 수는 없다");
  const alias = req.alias ? String(req.alias).trim() : undefined;
  if (alias && (alias.length > 20 || /[\u0000-\u001f'"\\]/.test(alias))) throw new Error("별명은 20자까지");
  if (alias && canonicalDevice(alias, cfg) !== alias && canonicalDevice(alias, cfg) !== name) throw new Error(`별명 '${alias}' 은 다른 폰이 쓰는 중`);
  const info = hub.list().find((d) => d.name === via)?.info as { app?: string } | undefined;
  if (!newer(info?.app, MIN_VIA)) throw new Error(`'${via}' 앱이 ${info?.app ?? "?"} — USB 등록은 0.5.0 이상 필요(먼저 업데이트)`);
  const apk = latestApk();
  if (apk.versionCode < MIN_APK_CODE) throw new Error(`올려 둔 APK 가 ${apk.versionName} — 0.5.0 이상을 빌드해 올릴 것`);
  // 이름·별명을 같은 칸에서 잡는다(한 등록의 별명이 다른 등록의 이름과 겹치지 않게)
  const norm = (x: string) => x.replace(/\s+/g, "").replace(/폰$/, "");
  const keys = [norm(name), ...(alias ? [norm(alias)] : [])];
  if (keys.some((k) => reserved.has(k))) throw new Error("같은 이름·별명으로 다른 등록이 진행 중");
  const job = tasks.createJob(via, `[등록] ${name}`, "enroll");
  keys.forEach((k) => reserved.add(k));
  hub.log({ ev: "enroll_start", via, name, repair: !!req.repair, task: job.id });
  const ctx = { conn: "" };
  void run(cfg, job, via, name, alias, !!req.repair, apk, ctx).catch((e) => {
    const stop = e instanceof Stop;
    tasks.endJob(job, stop ? "cancelled" : "error", stop ? "멈춤" : `등록 실패: ${(e as Error).message}`, "fail");
    hub.log({ ev: "enroll_fail", name, err: (e as Error).message.slice(0, 200) });
    if (ctx.conn) void hub.send(via, "usbadb", { op: "close", conn: ctx.conn }, 10_000);
  }).finally(() => keys.forEach((k) => reserved.delete(k)));
  return job;
}

async function run(cfg: Config, job: tasks.Task, via: string, name: string, alias: string | undefined, repair: boolean,
  apk: { sha: string; versionCode: number; versionName: string }, ctx: { conn: string }) {
  const t0 = Date.now();
  const step = (s: string) => { if (!tasks.isActive(job.id)) throw new Stop("멈춤"); tasks.jobStep(job, s); };
  const usb = async (args: Record<string, unknown>, ms: number) => {
    if (!tasks.isActive(job.id)) throw new Stop("멈춤");
    const r = await hub.send(via, "usbadb", { ...args, conn: ctx.conn }, ms);
    if (!r.ok) throw new Error(String(r.error));
    return r.result as any;
  };
  const sh = async (cmd: string, ms = 30_000) => String((await usb({ op: "shell", cmd, timeoutMs: ms }, ms + 15_000))?.out ?? "").trim();

  step("상대 폰 연결 중 — 상대 폰에 'USB 디버깅 허용' 창이 뜨면 '항상 허용' 체크 후 허용");
  ctx.conn = String((await usb({ op: "connect", timeoutMs: 100_000 }, 130_000))?.conn ?? "");
  if (!ctx.conn) { void hub.send(via, "usbadb", { op: "close" }, 10_000); throw new Error("연결 번호를 못 받음(via 앱을 최신 0.5.0 으로)"); }

  step("상대 폰 정보 읽기");
  const [maker, model, release, sdkS] = (await sh("echo \"$(getprop ro.product.manufacturer)|$(getprop ro.product.model)|$(getprop ro.build.version.release)|$(getprop ro.build.version.sdk)\"")).split("|");
  const sdk = parseInt(sdkS, 10) || 0;
  if (sdk < 26) throw new Error(`안드로이드 ${release} — 이 앱은 8.0 이상만`);
  const label = `${maker} ${model} · 안드로이드 ${release}`;
  const verOf = async () => parseInt(/versionCode=(\d+)/.exec(await sh(`dumpsys package ${PKG} | grep -m1 versionCode=`))?.[1] ?? "0", 10);

  // 이미 서버 설정이 들어 있는 폰(다른 이름으로 등록된 폰)을 새 이름으로 덮어쓰지 않는다
  let have = await verOf();
  if (have >= MIN_APK_CODE && !repair) {
    const chk = await sh(`am broadcast -n ${PKG}/.EnrollReceiver -f 32 --ez check true`);
    if (/result=4\b/.test(chk)) throw new Error("이 폰은 이미 서버 설정이 들어 있음(다른 이름으로 등록된 폰) — 그 이름으로 repair 하거나, 앱 데이터를 지운 뒤 다시");
  }

  if (have < apk.versionCode) {
    step(`앱 ${apk.versionName} 설치 중 (${label}) — 상대 폰에 '앱 검사' 창이 뜨면 '검사 없이 설치'`);
    try { await usb({ op: "install", url: `${endpoints(cfg).apk}/${apk.sha}.apk`, sha256: apk.sha }, 240_000); }
    catch (e) {
      // 설치 결과를 받다가 끊겨도 실제로는 깔렸을 수 있다(12/11 레노버 태블릿 실측: 설치는 됐는데 결과 읽기 시간 초과) → 버전으로 판정
      if (e instanceof Stop) throw e;
      if ((await verOf().catch(() => 0)) < apk.versionCode) throw e;
      hub.log({ ev: "enroll_install_late", name, err: (e as Error).message.slice(0, 120) });
    }
    have = await verOf();
    if (have < apk.versionCode) throw new Error(`설치 뒤에도 버전이 ${have}`);
  } else step(`앱은 이미 설치됨(버전 ${have}) — 설정만`);

  step("서버 주소·토큰 넣기");
  let token = cfg.devices[name];
  let added = false;
  if (!repair) {
    token = `SLMP_${randomBytes(32).toString("base64url")}`;
    addDevice(cfg, name, token, alias);   // 설정 파일 저장 + 돌고 있는 서버에 바로 반영
    added = true;
    hub.log({ ev: "enroll_device_added", name, alias });
  } else if (alias) addDevice(cfg, name, token, alias);
  // repair 는 넣기 직전에 한 번 더 — 그사이 원래 폰이 다시 붙었으면 꽂힌 폰은 다른 폰일 수 있다
  if (repair && hub.list().some((d) => d.name === name)) throw new Error(`'${name}' 이 그사이 서버에 다시 붙음 — 꽂힌 폰이 '${name}' 이 맞는지 확인`);
  const sentAt = Date.now();
  let br = "";
  try {
    if (!/^[A-Za-z0-9_-]{32,}$/.test(token)) throw new Error("토큰 형식이 셸에 안전하지 않음");
    br = await sh(`am broadcast -n ${PKG}/.EnrollReceiver -f 32 --es url ${endpoints(cfg).ws} --es token ${token}${repair ? " --ez replace true" : ""}`);
    if (/result=4\b/.test(br)) throw new Error("이 폰은 이미 서버 설정이 들어 있음(다른 이름으로 등록된 폰) — 그 이름으로 repair 하거나, 앱 데이터를 지운 뒤 다시");
    if (/result=5\b/.test(br)) throw new Error("상대 폰 USB 디버깅이 꺼짐");
    if (!/result=1\b/.test(br)) throw new Error(`토큰 넣기 실패: ${br.split(token).join("***").slice(0, 200)}`);
  } catch (e) {
    // 폰에 못 넣었으면 서버에 넣은 새 이름도 되돌린다(다음에 같은 이름으로 다시 할 수 있게)
    // 단, 답을 못 받은 경우(연결 끊김 등)는 폰에 이미 들어갔을 수 있어 남겨 둔다 → repair 로 다시
    if (added && /result=\d/.test(br)) { try { removeDevice(cfg, name, token); } catch (x) { hub.log({ ev: "enroll_rollback_fail", name, err: (x as Error).message }); } }
    else if (added) throw new Error(`${(e as Error).message} — 폰에 들어갔는지 알 수 없어 '${name}' 은 남겨 둠(다시 하려면 repair)`);
    throw e;
  }

  step("권한 켜기(접근성·배터리 예외·업데이트 허용)");
  const warn: string[] = [];
  const bad = (o: string) => /error|exception|denied|unknown|not found/i.test(o);
  if (bad(await sh(`appops set ${PKG} REQUEST_INSTALL_PACKAGES allow`))) warn.push("원격 업데이트 허용");
  if (!/allow/.test(await sh(`appops get ${PKG} REQUEST_INSTALL_PACKAGES`))) warn.push("원격 업데이트 허용(확인)");
  await sh(`dumpsys deviceidle whitelist +${PKG}`);
  if (!(await sh("dumpsys deviceidle whitelist")).includes(PKG)) warn.push("배터리 예외");
  if (sdk >= 33) await sh(`appops set ${PKG} ACCESS_RESTRICTED_SETTINGS allow`).catch(() => "");
  // 작업 결과 알림(앱 0.5.1+) — 13+ 는 런타임 권한
  if (sdk >= 33) await sh(`pm grant ${PKG} android.permission.POST_NOTIFICATIONS`).catch(() => "");
  const cur = await sh("settings get secure enabled_accessibility_services");
  if (!cur.includes(`${PKG}/`)) {
    const next = cur === "null" || cur === "" ? SVC : `${cur}:${SVC}`;
    if (!/^[A-Za-z0-9._/:$]+$/.test(next)) throw new Error("접근성 목록에 이상한 글자 — 사람이 켜 주세요");
    await sh(`settings put secure enabled_accessibility_services '${next}'`);
  }
  await sh("settings put secure accessibility_enabled 1");
  if (!(await sh("settings get secure enabled_accessibility_services")).includes(`${PKG}/`) || (await sh("settings get secure accessibility_enabled")) !== "1") throw new Error("접근성을 켜지 못함 — 상대 폰 설정 > 접근성에서 '폰 조작 AI' 를 직접 켠 뒤 repair");

  step("새 폰이 서버에 붙기를 기다리는 중");
  // 토큰을 넣은 뒤 새로 붙었고, 모델이 꽂힌 폰과 같아야 '그 폰'이 붙은 것(repair 중 원래 폰이 다시 붙은 것과 구별)
  const want = `${maker} ${model}`.trim().toLowerCase();
  const online = () => hub.list().some((d) => d.name === name && Date.parse(d.since) >= sentAt - 2000 &&
    String((d.info as { model?: string })?.model ?? "").trim().toLowerCase() === want);
  for (let i = 0; i < 60 && !online(); i++) {
    if (i === 20) await sh(`am start -n ${PKG}/.MainActivity`).catch(() => "");   // 서비스가 안 뜨면 앱을 한 번 연다
    if (!tasks.isActive(job.id)) throw new Stop("멈춤");
    await sleep(1500);
  }
  await usb({ op: "close" }, 10_000).catch(() => null);
  ctx.conn = "";
  if (!online()) throw new Error(`설치·설정은 끝났지만 '${name}' 이 서버에 안 붙음 — 상대 폰 인터넷·접근성 확인 뒤 repair 로 다시`);
  const sec = Math.round((Date.now() - t0) / 1000);
  hub.log({ ev: "enroll_done", name, via, sec });
  tasks.endJob(job, "done", `새 폰 '${name}'${alias ? `(${alias})` : ""} 등록 완료\n- ${label}\n- 앱 버전 코드 ${have}\n- ${sec}초 걸림${warn.length ? `\n- 확인 필요: ${warn.join(", ")}` : ""}`, warn.length ? "partial" : "ok");
}
