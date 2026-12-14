// AI 실행 파일 찾기 — 환경변수 > 흔한 설치 위치 > PATH. 맥·리눅스(윈도우는 WSL) 공용
import { existsSync, statSync } from "node:fs";
import { homedir } from "node:os";
import { delimiter, join } from "node:path";

function isFile(p: string): boolean { try { return statSync(p).isFile(); } catch { return false; } }

export function findBin(name: "claude" | "codex"): string {
  const env = process.env[`${name.toUpperCase()}_BIN`];
  if (env) return env;
  const home = homedir();
  const common = [join(home, ".local/bin", name), join(home, ".npm-global/bin", name), `/opt/homebrew/bin/${name}`, `/usr/local/bin/${name}`, `/usr/bin/${name}`];
  for (const p of common) if (isFile(p)) return p;
  for (const d of (process.env.PATH ?? "").split(delimiter)) if (d && isFile(join(d, name))) return join(d, name);
  return name;   // 못 찾으면 이름 그대로(spawn 이 PATH 에서 다시 찾음, 없으면 '실행 실패' 로 보고)
}

/** AI 를 띄울 때 쓸 PATH — node 경로를 앞에 붙인다(코덱스 실행 파일이 '#!/usr/bin/env node' 라 서비스 PATH 에 node 가 없으면 실패) */
export function childPath(): string {
  const extra = ["/opt/homebrew/bin", "/usr/local/bin"].filter((d) => existsSync(d));
  return [join(process.execPath, ".."), ...extra, process.env.PATH ?? "/usr/bin:/bin"].join(delimiter);
}
