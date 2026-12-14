// 빌드된 release APK 를 서버 배포 폴더(~/.phone-agent/apk/<sha256>.apk)에 올리고 latest.json 을 적는다.
// 폰 업데이트(push-update.mjs)·새 폰 USB 등록(enroll)이 이 파일을 쓴다. 직접 실행: node tools/stage-apk.mjs
import fs from "node:fs";
import crypto from "node:crypto";
import path from "node:path";

const HOME = process.env.HOME;
const ROOT = path.resolve(path.dirname(new URL(import.meta.url).pathname), "..");
const OUT = `${ROOT}/android/app/build/outputs/apk/release`;

export function stage() {
  const meta = JSON.parse(fs.readFileSync(`${OUT}/output-metadata.json`, "utf8")).elements[0];
  const apk = fs.readFileSync(`${OUT}/${meta.outputFile}`);
  const sha = crypto.createHash("sha256").update(apk).digest("hex");
  const dir = `${HOME}/.phone-agent/apk`;
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  fs.writeFileSync(`${dir}/${sha}.apk`, apk, { mode: 0o600 });
  const info = { sha, versionCode: meta.versionCode, versionName: meta.versionName, bytes: apk.length, at: new Date().toISOString() };
  fs.writeFileSync(`${dir}/latest.json.tmp`, JSON.stringify(info), { mode: 0o600 });
  fs.renameSync(`${dir}/latest.json.tmp`, `${dir}/latest.json`);
  return { ...info, meta };
}

if (process.argv[1] && path.resolve(process.argv[1]) === path.resolve(new URL(import.meta.url).pathname)) {
  const s = stage();
  console.log(`APK ${s.versionName}(${s.versionCode}) ${(s.bytes / 1e6).toFixed(1)}MB sha ${s.sha.slice(0, 12)} → latest.json`);
}
