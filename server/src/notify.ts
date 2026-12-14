// 결과 알림 — 작업이 끝나면 웹훅으로 알려 준다(예약 실행·'--notify' 로 시킨 작업)
// 설정: config.json 의 notify = { url, token? } → POST {title, body, category} (token 이 있으면 Bearer)
// ttapp·Slack 프록시·ntfy 등 JSON 을 받는 아무 웹훅이나 쓸 수 있다. 없으면 알림 생략.
import { loadConfig } from "./config.ts";
import * as hub from "./hub.ts";
import * as tasks from "./tasks.ts";

export type Policy = "always" | "fail" | "never";

/** 알림 한 건. 실패해도 던지지 않는다(알림 때문에 서버가 죽지 않게) */
export async function push(title: string, body: string): Promise<boolean> {
  let n: { url: string; token?: string } | undefined;
  try { n = loadConfig().notify; } catch { n = undefined; }
  if (!n?.url) { hub.log({ ev: "notify_skip", why: "notify 설정 없음" }); return false; }
  try {
    const headers: Record<string, string> = { "content-type": "application/json" };
    if (n.token) headers.authorization = `Bearer ${n.token}`;
    const r = await fetch(n.url, {
      method: "POST", headers,
      body: JSON.stringify({ title: title.slice(0, 80), body: body.slice(0, 900), category: "phone-agent" }),
      signal: AbortSignal.timeout(20_000),
    });
    hub.log({ ev: "notify", ok: r.ok, status: r.status });
    return r.ok;
  } catch (e) {
    hub.log({ ev: "notify_fail", err: (e as Error).message.slice(0, 120) });
    return false;
  }
}

export interface Final { state: tasks.Task["state"] | "missing"; outcome: tasks.Outcome; result: string; id: string }

/** 작업이 끝날 때까지 기다린다 — 루틴이 막혀 AI 가 이어받았으면 그 작업까지 따라간다 */
export async function settle(id: string, maxMs = 40 * 60_000): Promise<Final> {
  // 작업 15분 + AI 복구 15분보다 넉넉한 기한 — 안에서 무언가 멈춰도 예약이 영영 잠기지 않게
  let timer: NodeJS.Timeout | undefined;
  const late = new Promise<null>((res) => { timer = setTimeout(() => res(null), maxMs); timer.unref(); });
  const t = await Promise.race([follow(id), late]);
  clearTimeout(timer);
  if (t === null) return { state: "error", outcome: "fail", result: "작업이 제때 끝나지 않았어요(결과 확인 못 함)", id };
  return final(t, id);
}
async function follow(id: string) {
  let t = await tasks.waitDone(id);
  for (let hop = 0; t?.next && hop < 3; hop++) t = await tasks.waitDone(t.next);
  return t;
}
function final(t: tasks.Task | undefined, id: string): Final {
  if (!t) return { state: "missing", outcome: "fail", result: "작업 기록이 사라짐", id };
  return { state: t.state, outcome: t.outcome ?? (t.state === "done" ? "unknown" : "fail"), result: t.result ?? "", id: t.id };
}

export function mark(f: Final): string {
  if (f.state === "cancelled") return "⏹ 멈춤";
  if (f.state !== "done" || f.outcome === "fail") return "❌ 실패";
  if (f.outcome === "partial") return "⚠️ 일부만";
  return f.outcome === "ok" ? "✅ 완료" : "❔ 끝남(성공 여부 미확인)";
}

/** 끝난 뒤 정책대로 알림(always = 항상, fail = 완료가 아닐 때만) */
export async function report(label: string, f: Final, policy: Policy): Promise<void> {
  const good = f.state === "done" && f.outcome === "ok";   // 판정이 없는 끝남은 '실패 때만' 알림에서도 알린다
  if (policy === "never" || (policy === "fail" && good)) return;
  await push(`📲 ${label} ${mark(f)}`, f.result || "(결과 글 없음)");
}

/** 지금 도는 작업에 알림 걸기 — 기다리지 않고 바로 돌아온다 */
export function watch(id: string, label: string, policy: Policy): void {
  if (policy === "never") return;
  void settle(id).then((f) => report(label, f, policy)).catch((e) => hub.log({ ev: "notify_watch_fail", err: (e as Error).message }));
}
