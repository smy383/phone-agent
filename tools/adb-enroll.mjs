#!/usr/bin/env node
// 첫 폰 등록(컴퓨터 USB) — 이 컴퓨터에 USB 로 꽂힌 폰에 앱 설치·권한·서버 주소·토큰까지 한 번에.
//   node tools/adb-enroll.mjs <폰이름> [--alias 별명] [--apk 경로] [--serial 시리얼] [--repair]
// 먼저: tools/setup.mjs(설정·키) → 앱 빌드(android/gradlew assembleRelease) → 폰에서 'USB 디버깅' 켜기
// adb 로 깐 앱은 '제한된 설정'에 안 걸려 접근성을 바로 켤 수 있다.
// 등록한 뒤 USB 를 빼도 된다(폰은 인터넷으로 서버에 붙음). 다음 폰부터는 등록된 폰에 꽂아 'cli.ts enroll' 도 가능.
import { existsSync, readFileSync, writeFileSync, renameSync, statSync, openSync, closeSync, unlinkSync } from "node:fs";
import { randomBytes } from "node:crypto";
import { homedir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { execFileSync } from "node:child_process";

const PKG = "org.mogee.phoneagent";
const SVC = `${PKG}/${PKG}.AgentService`;
const CONFIG = join(homedir(), ".phone-agent", "config.json");
const ROOT = join(dirname(fileURLToPath(import.meta.url)), "..");
const DEVICE_RE = /^[a-z][a-z0-9_-]{1,19}$/;

const argv = process.argv.slice(2);
const flag = (k) => { const i = argv.indexOf(k); return i >= 0 ? argv[i + 1] : undefined; };
const name = argv[0];
const alias = flag("--alias");
const repair = argv.includes("--repair");
const apkPath = flag("--apk") ?? join(ROOT, "android/app/build/outputs/apk/release/app-release.apk");
const die = (m) => { console.error(`❌ ${m}`); process.exit(1); };
const step = (m) => console.log(`▶ ${m}`);

if (!name || !DEVICE_RE.test(name)) die("폰 이름: 영문 소문자로 시작, 영문 소문자·숫자·_- 2~20자 (예: myphone)");
if (!existsSync(CONFIG)) die("설정 없음 — 먼저 node tools/setup.mjs --public-url https://...");
if ((statSync(CONFIG).mode & 0o077) !== 0) die(`${CONFIG} 권한이 넓어요(chmod 600)`);
const cfg = JSON.parse(readFileSync(CONFIG, "utf8"));
const pub = (process.env.PHONE_AGENT_PUBLIC_URL || cfg.publicUrl || "").replace(/\/+$/, "");
if (!/^https:\/\/[A-Za-z0-9.-]+(:\d{1,5})?$/.test(pub)) die("공개 주소 없음 — node tools/setup.mjs --public-url https://...(터널 주소)");
const wsUrl = pub.replace(/^https:/, "wss:") + "/ws";
const exists = Object.hasOwn(cfg.devices ?? {}, name);
if (repair && !exists) die(`'${name}' 은 등록된 적 없어요(--repair 빼고 다시)`);
if (!repair && exists) die(`'${name}' 은 이미 있어요 — 같은 폰을 다시 설정하려면 --repair`);
if (alias && Object.hasOwn(cfg.aliases ?? {}, alias) && cfg.aliases[alias] !== name) die(`별명 '${alias}' 은 다른 폰이 쓰는 중`);

// ── adb 찾기·폰 고르기 ──
const sdkRoot = process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT;
const ADB = [sdkRoot && join(sdkRoot, "platform-tools", "adb"), "adb"].find((a) => {
  if (!a) return false;
  try { execFileSync(a, ["version"], { stdio: "ignore" }); return true; } catch { return false; }
});
if (!ADB) die("adb 없음 — Android SDK platform-tools 를 설치하세요");
const listed = execFileSync(ADB, ["devices"], { encoding: "utf8" }).split("\n").slice(1).map((l) => l.trim().split(/\s+/)).filter((p) => p[0]);
let serial = flag("--serial");
if (!serial) {
  const ok = listed.filter((p) => p[1] === "device");
  if (listed.some((p) => p[1] === "unauthorized")) die("폰에서 'USB 디버깅 허용' 창을 허용해 주세요(항상 허용 체크)");
  if (ok.length === 0) die("USB 로 연결된 폰이 없어요(개발자 옵션 > USB 디버깅 켜기)");
  if (ok.length > 1) die(`폰이 ${ok.length}대 — --serial 로 고르세요: ${ok.map((p) => p[0]).join(", ")}`);
  serial = ok[0][0];
} else if (!listed.some((p) => p[0] === serial && p[1] === "device")) die(`'${serial}' 폰이 연결돼 있지 않아요(adb devices 로 확인)`);
const adb = (args, ms = 60_000) => execFileSync(ADB, ["-s", serial, ...args], { encoding: "utf8", timeout: ms, stdio: ["ignore", "pipe", "pipe"] }).trim();
const sh = (cmd, ms) => adb(["shell", cmd], ms);
/** 비밀(토큰)이 든 명령 — 명령줄(ps 에 보임) 대신 adb shell 의 표준 입력으로 보낸다 */
const shSecret = (cmd, ms = 60_000) => execFileSync(ADB, ["-s", serial, "shell"], { input: `${cmd}\nexit\n`, encoding: "utf8", timeout: ms, stdio: ["pipe", "pipe", "pipe"] }).trim();
process.on("uncaughtException", (e) => die(String(e.stderr || e.message).split("\n")[0].replace(/SLMP_[A-Za-z0-9_-]+/g, "***")));

// ── 폰 정보 ──
const [maker, model, release, sdkS] = sh('echo "$(getprop ro.product.manufacturer)|$(getprop ro.product.model)|$(getprop ro.build.version.release)|$(getprop ro.build.version.sdk)"').split("|");
const sdk = parseInt(sdkS, 10) || 0;
if (sdk < 26) die(`안드로이드 ${release} — 8.0 이상만 지원`);
console.log(`📱 ${maker} ${model} · 안드로이드 ${release} (${serial})`);

// ── 이미 다른 서버 설정이 든 폰이면 멈춤 ──
const installed = /versionCode=\d+/.test(sh(`dumpsys package ${PKG} | grep -m1 versionCode= || true`));
if (installed && !repair) {
  const chk = sh(`am broadcast -n ${PKG}/.EnrollReceiver -f 32 --ez check true`);
  if (/result=4\b/.test(chk)) die("이 폰엔 이미 서버 설정이 있어요 — 그 이름으로 --repair 하거나, 앱 데이터를 지운 뒤 다시");
}

// ── 앱 설치 ──
if (!existsSync(apkPath)) die(`APK 없음: ${apkPath}\n   먼저 빌드: cd android && ./gradlew assembleRelease`);
step("앱 설치 중 — 폰에 '앱 검사' 창이 뜨면 '검사 없이 설치'");
const inst = adb(["install", "-r", apkPath], 300_000);
if (!/Success/.test(inst)) die(`설치 실패: ${inst.slice(0, 300)}`);

// ── 토큰 만들기 → 설정 저장 → 폰에 넣기 ──
step("서버 주소·토큰 넣기");
const token = repair ? cfg.devices[name] : `SLMP_${randomBytes(32).toString("base64url")}`;
/** 설정 고치기 — 저장 직전에 파일을 다시 읽어(설치하는 동안 바뀌었을 수 있음) 이 폰 항목만 바꾼다 */
// 여러 등록이 동시에 돌아도 서로 덮어쓰지 않게 잠금 파일(O_EXCL)로 한 번에 하나만 쓴다
const LOCK = `${CONFIG}.lock`;
let locked = false;
process.on("exit", () => { if (locked) { try { unlinkSync(LOCK); } catch { /* 무시 */ } } });
const update = (change) => {
  for (let i = 0; !locked; i++) {
    try { closeSync(openSync(LOCK, "wx", 0o600)); locked = true; }
    catch (e) { if (e.code !== "EEXIST" || i > 100) die(`설정 잠금을 못 얻음(${LOCK} — 다른 등록이 끝난 뒤 다시, 남아 있으면 지우기)`); Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 100); }
  }
  try {
    const cur = JSON.parse(readFileSync(CONFIG, "utf8"));
    change(cur);
    const tmp = `${CONFIG}.${process.pid}.tmp`;
    writeFileSync(tmp, JSON.stringify(cur, null, 1), { mode: 0o600 });
    renameSync(tmp, CONFIG);
  } finally { try { unlinkSync(LOCK); } catch { /* 무시 */ } locked = false; }
};
let addedAlias = false;
update((c) => {
  if (!repair && Object.hasOwn(c.devices ?? {}, name)) die(`'${name}' 이 그사이 다른 등록으로 생겼어요`);
  if (repair && c.devices?.[name] !== token) die(`'${name}' 토큰이 그사이 바뀌었어요 — 다시 실행하세요`);
  c.devices = { ...(c.devices ?? {}), [name]: token };
  if (alias) {
    const owner = c.aliases?.[alias];
    if (owner !== undefined && owner !== name) die(`별명 '${alias}' 은 그사이 다른 폰(${owner})이 가져갔어요`);
    addedAlias = owner === undefined;
    c.aliases = { ...(c.aliases ?? {}), [alias]: name };
  }
});
let br = "";
try {
  if (!/^[A-Za-z0-9_-]{32,}$/.test(token)) throw new Error("토큰 형식 오류");
  br = shSecret(`am broadcast -n ${PKG}/.EnrollReceiver -f 32 --es url ${wsUrl} --es token ${token}${repair ? " --ez replace true" : ""}`);
  if (/result=4\b/.test(br)) throw new Error("이 폰엔 이미 서버 설정이 있어요(--repair 또는 앱 데이터 지우기)");
  if (!/result=1\b/.test(br)) throw new Error(`토큰 넣기 실패: ${br.split(token).join("***").slice(0, 200)}`);
} catch (e) {
  // 폰에 못 넣었으면 이 등록이 넣은 항목만 되돌린다(그사이 다른 변경은 그대로)
  if (!repair) update((c) => {
    if (c.devices?.[name] === token) delete c.devices[name];
    if (addedAlias && c.aliases?.[alias] === name) delete c.aliases[alias];
  });
  die(String(e.message).split(token).join("***"));
}

// ── 권한 ──
step("권한 켜기(접근성·배터리 예외·업데이트 허용·알림)");
const warn = [];
const tryShell = (cmd) => { try { return sh(cmd); } catch { return ""; } };
tryShell(`appops set ${PKG} REQUEST_INSTALL_PACKAGES allow`);
if (!/allow/.test(tryShell(`appops get ${PKG} REQUEST_INSTALL_PACKAGES`))) warn.push("원격 업데이트 허용(설정 > 이 앱 > 알 수 없는 앱 설치)");
tryShell(`dumpsys deviceidle whitelist +${PKG}`);
if (!tryShell("dumpsys deviceidle whitelist").includes(PKG)) warn.push("배터리 최적화 예외(앱 화면의 버튼)");
if (sdk >= 33) { tryShell(`appops set ${PKG} ACCESS_RESTRICTED_SETTINGS allow`); tryShell(`pm grant ${PKG} android.permission.POST_NOTIFICATIONS`); }
const cur = tryShell("settings get secure enabled_accessibility_services");
if (!cur.includes(`${PKG}/`)) {
  const next = cur === "null" || cur === "" ? SVC : `${cur}:${SVC}`;
  if (/^[A-Za-z0-9._/:$]+$/.test(next)) tryShell(`settings put secure enabled_accessibility_services '${next}'`);
}
tryShell("settings put secure accessibility_enabled 1");
if (!tryShell("settings get secure enabled_accessibility_services").includes(`${PKG}/`)) warn.push("접근성 — 폰 설정 > 접근성 > 설치된 앱 > '폰 조작 AI' 켜기");
tryShell(`am start -n ${PKG}/.MainActivity`);

console.log(`\n✅ '${name}' 등록 완료${alias ? ` (별명 ${alias})` : ""} — 서버(npm start)가 켜져 있으면 몇 초 안에 붙어요`);
if (warn.length) console.log(`⚠️ 손으로 해 주세요: ${warn.join(" · ")}`);
console.log("   USB 는 빼도 돼요. 확인: node server/src/cli.ts devices");
