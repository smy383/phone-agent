// 폰 동작 묶음 — '글자로 찾아 누르기'와 AI 작업 녹화(루틴 재료)
import * as hub from "./hub.ts";
import { findOne, elementAt, targetFor, describeTarget, type Tree, type Target, type El } from "./find.ts";

export type Step =
  | { op: "launch"; package: string }
  | { op: "open_url"; url: string }
  | { op: "tap"; target?: Target; xr?: number; yr?: number; x?: number; y?: number; name?: string; optional?: boolean }
  | { op: "long_press"; target?: Target; xr?: number; yr?: number; x?: number; y?: number; name?: string; ms?: number }
  | { op: "type"; text: string; submit?: boolean }
  | { op: "button"; button: string }
  | { op: "swipe"; direction: string; xr?: number; yr?: number; x?: number; y?: number; distance?: number }
  | { op: "ask"; question: string }
  | { op: "hw"; args: Record<string, unknown> };

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

export async function readTree(device: string): Promise<Tree> {
  const r = await hub.send(device, "tree", {}, 20_000);
  if (!r.ok) throw new Error(`화면 읽기 실패: ${r.error}`);
  return r.result as Tree;
}

export interface TapOpts {
  waitMs?: number;                 // 처음에 나타나기를 기다리는 시간
  cmd?: "tap" | "long_press";
  extra?: Record<string, unknown>;
  scroll?: boolean;                // 루틴 재생: 안 보이면 목록을 넘겨 가며 찾기
  alive?: () => boolean;           // 작업이 취소됐으면 폰에 더 보내지 않는다
}

/**
 * 요소가 보일 때까지 기다렸다가 가운데를 누른다.
 * - 밀고 난 뒤 목록이 아직 움직이는 중이면 엉뚱한 줄을 누른다 → 두 번 읽어 자리가 같을 때만 누른다
 * - 전체 시간 상한이 있어 무한히 돌지 않는다
 */
export async function tapTarget(device: string, t: Target, o: TapOpts = {}): Promise<{ el: El; tree: Tree }> {
  const waitMs = o.waitMs ?? 4000, start = Date.now(), until = start + waitMs, hardStop = start + waitMs + 60_000;
  const alive = o.alive ?? (() => true);
  let scrolled = 0, dir: "up" | "down" = "up", lastSig = "", moving = 0;
  const check = () => {
    if (!alive()) throw Object.assign(new Error("작업이 취소됨"), { stop: true });
    if (Date.now() > hardStop) throw new Error(`시간 안에 ${describeTarget(t)} 을(를) 누르지 못함`);
  };
  for (;;) {
    check();
    const tree = await readTree(device);
    const el = findOne(tree, t);
    if (el) {
      await sleep(350);
      const tree2 = await readTree(device);
      const again = findOne(tree2, t);
      if (!again || Math.abs(again.y - el.y) > 8 || Math.abs(again.x - el.x) > 8) {
        if (++moving >= 6) throw new Error(`${describeTarget(t)} 이(가) 계속 움직여 누르지 않음`);
        continue;
      }
      check();
      const r = await hub.send(device, o.cmd ?? "tap", { x: again.x, y: again.y, ...(o.extra ?? {}) }, 20_000);
      if (!r.ok) throw Object.assign(new Error(`누르기 실패: ${r.error}`), { unknown: /알 수 없음|불명/.test(r.error ?? "") });
      return { el: again, tree: tree2 };   // 누른 요소와 같은 화면을 돌려줘야 녹화의 '몇 번째'가 맞다
    }
    if (Date.now() < until) { await sleep(700); continue; }
    if (!o.scroll || scrolled >= 12) throw new Error(`화면에서 ${describeTarget(t)} 을(를) 못 찾음`);
    // 목록 끝에 닿으면(화면이 안 바뀌면) 반대 방향으로
    const sig = tree.elements.map((e) => e.text ?? e.label ?? "").join("|");
    if (sig === lastSig) { if (dir === "down") throw new Error(`목록 전체에서 ${describeTarget(t)} 을(를) 못 찾음`); dir = "down"; }
    lastSig = sig;
    check();
    await hub.send(device, "swipe", { direction: dir }, 20_000);
    scrolled++;
    await sleep(900);
  }
}

/** 화면 크기 — 폰은 {width,height} 또는 [w,h] 로 준다 */
export function screenSize(tree: Tree | undefined): { width: number; height: number } | null {
  const sc = tree?.screen as any;
  if (Array.isArray(sc) && sc.length >= 2) return { width: Number(sc[0]), height: Number(sc[1]) };
  if (sc && sc.width && sc.height) return { width: Number(sc.width), height: Number(sc.height) };
  return null;
}

// ── 녹화: AI 작업(task id)마다 성공한 동작을 '글자 기준' 단계로 모은다 ──
interface Rec { steps: Step[]; last?: Tree; at: number }
const recs = new Map<string, Rec>();

function rec(task: string): Rec {
  let r = recs.get(task);
  if (!r) {
    r = { steps: [], at: Date.now() };
    recs.set(task, r);
    if (recs.size > 30) {   // 오래된 녹화 정리
      const oldest = [...recs.entries()].sort((a, b) => a[1].at - b[1].at)[0];
      if (oldest) recs.delete(oldest[0]);
    }
  }
  return r;
}

/** 좌표 → 같은 화면 비율(화면 크기가 다른 폰에서도 비슷한 자리) */
function ratio(tree: Tree | undefined, x: unknown, y: unknown) {
  const sc = screenSize(tree), w = sc?.width, h = sc?.height;
  if (typeof x !== "number" || typeof y !== "number" || !w || !h) return {};
  return { xr: +(x / w).toFixed(4), yr: +(y / h).toFixed(4) };
}

/** 중계 서버가 명령 성공 뒤 부른다 */
export function note(task: string, cmd: string, args: any, result: any, tapped?: { el: El; tree: Tree; target: Target }) {
  const r = rec(task);
  if (cmd === "tree") { r.last = result as Tree; return; }
  let s: Step | null = null;
  switch (cmd) {
    case "launch": s = { op: "launch", package: String(args.package) }; break;
    case "open_url": s = { op: "open_url", url: String(args.url) }; break;
    case "type": s = { op: "type", text: String(args.text ?? ""), submit: !!args.submit }; break;
    case "button": s = { op: "button", button: String(args.button) }; break;
    case "swipe": {
      // 시작점이 있으면 꼭 남긴다(가로 목록처럼 화면 일부만 미는 경우) — 화면 크기를 모르면 픽셀 그대로
      const hasXY = typeof args.x === "number" && typeof args.y === "number";
      const from = !hasXY ? {} : screenSize(r.last) ? ratio(r.last, args.x, args.y) : { x: args.x, y: args.y };
      s = { op: "swipe", direction: String(args.direction), ...from, ...(args.distance ? { distance: args.distance } : {}) };
      break;
    }
    case "ask": s = { op: "ask", question: String(args.question ?? "") }; break;
    case "hw": {
      // 읽기(status·sensors·clipboard_get)와 소리 파일은 루틴에 넣지 않는다 · 말할 글·클립보드 글은 입력 글(type)처럼 루틴에 그대로 남는다
      const { data: _d, ...rest } = args ?? {};
      if (!["status", "sensors", "clipboard_get", "music_status", "play"].includes(String(rest.op))) r.steps.push({ op: "hw", args: rest });
      // 화면이 바뀌는 것(설정 화면 열기·화면 켜기/끄기) 뒤에는 옛 화면으로 좌표를 해석하지 않게
      if (["open_write_settings", "screen"].includes(String(rest.op))) r.last = undefined;
      return;
    }
    case "tap_text": if (tapped) s = { op: "tap", target: tapped.target }; break;
    case "tap": case "long_press": {
      const el = r.last ? elementAt(r.last, Number(args.x), Number(args.y)) : null;
      const target = el && r.last ? targetFor(r.last, el) ?? undefined : undefined;
      // 화면을 안 읽고 누른 경우(스크린샷 보고 누름)는 비율을 못 구하니 픽셀 좌표 그대로
      const where = target ? { target } : (screenSize(r.last) ? ratio(r.last, args.x, args.y) : { x: Number(args.x), y: Number(args.y) });
      const name = !target && typeof args.name === "string" && args.name.trim() ? { name: args.name.trim().slice(0, 80) } : {};
      s = { op: cmd, ...where, ...name, ...(cmd === "long_press" ? { ms: args.duration } : {}) } as Step;
      break;
    }
  }
  if (s) r.steps.push(s);
  // 동작 뒤 화면은 바뀌었으니 옛 화면으로 다음 좌표를 해석하지 않게
  if (cmd !== "ask") r.last = undefined;
}

export function recorded(task: string): Step[] | null { return recs.get(task)?.steps ?? null; }
