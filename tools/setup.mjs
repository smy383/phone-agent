#!/usr/bin/env node
// 첫 설정 — ~/.phone-agent/config.json(관리자 토큰·공개 주소·알림)과 앱 서명 키를 만든다. 여러 번 돌려도 안전(있는 건 그대로).
//   node tools/setup.mjs --public-url https://phone.example.com [--notify-url https://...] [--no-key]
//   알림 웹훅 토큰이 필요하면 명령줄(ps 에 보임) 대신 환경변수로: PHONE_AGENT_NOTIFY_TOKEN=... node tools/setup.mjs --notify-url ...
// 토큰·비밀번호는 화면에 찍지 않는다(파일 권한 600).
import { existsSync, mkdirSync, readFileSync, writeFileSync, chmodSync, rmSync } from "node:fs";
import { randomBytes } from "node:crypto";
import { homedir } from "node:os";
import { join } from "node:path";
import { execFileSync } from "node:child_process";

const arg = (k) => { const i = process.argv.indexOf(k); return i > 0 ? process.argv[i + 1] : undefined; };
const HOME_DIR = join(homedir(), ".phone-agent");
const CONFIG = join(HOME_DIR, "config.json");
const KEYS = join(HOME_DIR, "keys");
const rnd = (n = 32) => randomBytes(n).toString("base64url");

mkdirSync(HOME_DIR, { recursive: true, mode: 0o700 });
chmodSync(HOME_DIR, 0o700);

// ── 설정 파일 ──
let cfg = { devices: {}, adminToken: rnd(), wsPort: 8798, apiPort: 8799, aliases: {}, guests: {} };
const existed = existsSync(CONFIG);
if (existed) cfg = { ...cfg, ...JSON.parse(readFileSync(CONFIG, "utf8")) };
const pub = arg("--public-url");
if (pub !== undefined) {
  if (!/^https:\/\/[A-Za-z0-9.-]+(:\d{1,5})?\/?$/.test(pub)) { console.error("--public-url 은 https://호스트 형식이어야 해요"); process.exit(2); }
  cfg.publicUrl = pub.replace(/\/+$/, "");
}
const nurl = arg("--notify-url");
if (nurl !== undefined) {
  if (!/^https:\/\//.test(nurl)) { console.error("--notify-url 은 https:// 로 시작해야 해요"); process.exit(2); }
  if (process.argv.includes("--notify-token")) { console.error("--notify-token 은 없어졌어요 — PHONE_AGENT_NOTIFY_TOKEN 환경변수로 넘기세요(명령줄은 ps 에 보임)"); process.exit(2); }
  // 토큰을 새로 안 주면, 같은 주소의 기존 토큰은 그대로 둔다
  const ntok = process.env.PHONE_AGENT_NOTIFY_TOKEN ?? (cfg.notify?.url === nurl ? cfg.notify?.token : undefined);
  cfg.notify = { url: nurl, ...(ntok ? { token: ntok } : {}) };
}
writeFileSync(CONFIG, JSON.stringify(cfg, null, 1), { mode: 0o600 });
chmodSync(CONFIG, 0o600);
console.log(`${existed ? "✅ 설정 갱신" : "✅ 설정 만듦"}: ${CONFIG}`);
console.log(`   공개 주소: ${cfg.publicUrl ?? "(없음 — 터널 주소가 생기면 --public-url 로 다시 실행)"}`);
console.log(`   등록된 폰: ${Object.keys(cfg.devices).join(", ") || "(아직 없음 — tools/adb-enroll.mjs)"}`);

// ── 앱 서명 키(사용자마다 자기 키) ──
if (!process.argv.includes("--no-key")) {
  const props = join(KEYS, "signing.properties");
  if (existsSync(props)) console.log(`✅ 서명 키 있음: ${props}`);
  else {
    const keytool = [process.env.JAVA_HOME && join(process.env.JAVA_HOME, "bin", "keytool"), "keytool"].find((k) => {
      if (!k) return false;
      try { execFileSync(k, ["-help"], { stdio: "ignore" }); return true; } catch { return false; }
    });
    if (!keytool) { console.error("❌ keytool 없음 — JDK 17 이상을 설치한 뒤 다시 실행하세요(서명 키 없이는 release APK 를 못 만들어요)"); process.exit(1); }
    mkdirSync(KEYS, { recursive: true, mode: 0o700 });
    const store = join(KEYS, "release.jks");
    const pw = rnd(24);
    // 비밀번호는 명령줄(ps 에 보임) 대신 600 임시 파일로 넘긴다
    const pwFile = join(KEYS, `.pw.${process.pid}`);
    const cleanup = () => rmSync(pwFile, { force: true });
    process.once("SIGINT", () => { cleanup(); process.exit(130); });
    process.once("SIGTERM", () => { cleanup(); process.exit(143); });
    try {
      writeFileSync(pwFile, pw, { mode: 0o600 });
      execFileSync(keytool, ["-genkeypair", "-keystore", store, "-storetype", "PKCS12", "-alias", "phoneagent", "-keyalg", "RSA", "-keysize", "3072",
        "-validity", "10000", "-storepass:file", pwFile, "-keypass:file", pwFile, "-dname", "CN=phone-agent"], { stdio: "ignore" });
    } finally { cleanup(); }
    chmodSync(store, 0o600);
    writeFileSync(props, `storeFile=${store}\nstorePassword=${pw}\nkeyAlias=phoneagent\nkeyPassword=${pw}\n`, { mode: 0o600 });
    console.log(`✅ 서명 키 만듦: ${store}`);
    console.log("   ⚠️ 이 키를 잃으면 앱을 지우고 새로 깔아야 해요 — keys 폴더를 따로 백업해 두세요");
  }
}
