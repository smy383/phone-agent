// 폰 앱 원격 업데이트(USB 없이): node tools/push-update.mjs [기기 ...|all]
// 빌드된 release APK 를 ~/.phone-agent/apk/<sha256>.apk 로 올려 두고, 각 폰에 update 명령을 보낸다.
// 폰은 받아서 해시·서명 확인 → 설치 창의 '설치'를 스스로 눌러 업데이트 → 다시 연결된다.
import fs from "node:fs";
import { stage } from "./stage-apk.mjs";

const HOME = process.env.HOME;
const cfg = JSON.parse(fs.readFileSync(`${HOME}/.phone-agent/config.json`, "utf8"));
const H = { authorization: "Bearer " + cfg.adminToken, "content-type": "application/json" };
const API = `http://127.0.0.1:${cfg.apiPort ?? 8799}`;
const PUBLIC = (process.env.PHONE_AGENT_PUBLIC_URL || cfg.publicUrl || "").replace(/\/+$/, "");
if (!PUBLIC.startsWith("https://")) { console.error("config.json 에 publicUrl(https://호스트) 이 필요해요"); process.exit(2); }
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const { sha, meta, bytes } = stage();   // ~/.phone-agent/apk/<sha>.apk + latest.json
console.log(`APK ${meta.versionName}(${meta.versionCode}) ${(bytes / 1e6).toFixed(1)}MB sha ${sha.slice(0, 12)}`);

async function devices() { return (await (await fetch(API + "/devices", { headers: H })).json()).devices; }
let targets = process.argv.slice(2);
let failed = 0;
const all = await devices();
if (!targets.length || targets.includes("all")) targets = all.map((d) => d.name);

for (const name of targets) {
  const d = all.find((x) => x.name === name || (x.aliases || []).includes(name));
  if (!d) { console.log(`${name}: 모르는 폰`); continue; }
  if (!d.connected) { console.log(`${d.name}: 연결 안 됨 — 건너뜀`); continue; }
  if (d.info?.app === meta.versionName) { console.log(`${d.name}: 이미 ${meta.versionName}`); continue; }
  const t = Date.now();
  const r = await (await fetch(API + "/cmd", { method: "POST", headers: H,
    body: JSON.stringify({ device: d.name, cmd: "update", timeoutMs: 120000,
      args: { url: `${PUBLIC}/apk/${sha}.apk`, sha256: sha, versionCode: meta.versionCode } }) })).json();
  if (!r.ok) { failed++; console.log(`${d.name}: 실패 — ${r.error}`); continue; }
  // 설치되면 앱이 다시 시작돼 새 버전으로 붙는다(최대 3분 대기)
  let now = null;
  for (let i = 0; i < 90; i++) {
    await sleep(2000);
    now = (await devices()).find((x) => x.name === d.name);
    if (now?.connected && now.info?.app === meta.versionName) break;
  }
  const ok = now?.connected && now.info?.app === meta.versionName;
  if (!ok) failed++;
  console.log(`${d.name}: ${d.info?.app} → ${now?.info?.app ?? "?"} ${ok ? "✅" : "❌(3분 안에 새 버전으로 안 붙음)"} ${((Date.now() - t) / 1000).toFixed(0)}초`);
}
process.exit(failed ? 1 : 0);
