import { timingSafeEqual, createHash } from "node:crypto";

/** 길이가 달라도 시간 차이로 새지 않게 해시끼리 비교 */
export function safeEqual(a: string, b: string): boolean {
  const ha = createHash("sha256").update(a).digest();
  const hb = createHash("sha256").update(b).digest();
  return timingSafeEqual(ha, hb);
}

export function bearer(header: string | undefined): string | null {
  if (!header) return null;
  const m = /^Bearer\s+(\S+)$/i.exec(header);
  return m ? m[1] : null;
}

/** 토큰으로 기기 이름 찾기(모든 항목을 다 비교해 시간 차이 없앰) */
export function deviceForToken(devices: Record<string, string>, token: string): string | null {
  let found: string | null = null;
  for (const [name, tok] of Object.entries(devices)) {
    if (safeEqual(tok, token) && found === null) found = name;
  }
  return found;
}
