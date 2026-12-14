// 루틴 — AI 가 한 번 성공한 작업을 저장해 두고, 다음부터 AI 없이 재생(막히면 그 지점부터 AI 가 이어서 하고 루틴을 고친다)
import { mkdirSync, readFileSync, writeFileSync, readdirSync, rmSync, renameSync, existsSync } from "node:fs";
import { join } from "node:path";
import { HOME_DIR } from "./config.ts";
import * as hub from "./hub.ts";
import * as tasks from "./tasks.ts";
import { readTree, tapTarget, recorded, screenSize, type Step } from "./actions.ts";
import { screenText, describeTarget } from "./find.ts";
import { shoot, dropShots, locate, summarize, type Shot } from "./vision.ts";

const DIR = join(HOME_DIR, "routines");
const NAME_RE = /^[\p{L}\p{N}_-]{1,40}$/u;
const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

export interface Routine {
  name: string;
  goal: string;          // 처음 시킨 문장(복구·정리 때 AI 에게 다시 준다)
  steps: Step[];
  summarize?: boolean;   // 끝나고 화면 글자를 작은 AI(haiku)로 정리할지
  version: number;
  createdAt: string;
  updatedAt: string;
  fromTask?: string;
}

function path(name: string) {
  if (!NAME_RE.test(name)) throw new Error("루틴 이름은 한글·영문·숫자·_- 로 1~40자");
  return join(DIR, `${name}.json`);
}
function write(r: Routine) {
  mkdirSync(DIR, { recursive: true, mode: 0o700 });
  const p = path(r.name), tmp = `${p}.tmp`;
  writeFileSync(tmp, JSON.stringify(r, null, 1), { mode: 0o600 });
  renameSync(tmp, p);
}
export function load(name: string): Routine {
  const p = path(name);
  if (!existsSync(p)) throw new Error(`루틴 '${name}' 없음`);
  return JSON.parse(readFileSync(p, "utf8"));
}
export function list() {
  if (!existsSync(DIR)) return [];
  return readdirSync(DIR).filter((f) => f.endsWith(".json")).map((f) => {
    try { const r = load(f.slice(0, -5)); return { name: r.name, goal: r.goal, steps: r.steps.length, version: r.version, updatedAt: r.updatedAt }; }
    catch { return null; }
  }).filter(Boolean);
}
export function remove(name: string) { rmSync(path(name), { force: true }); }

/** 끝난 AI 작업을 루틴으로 저장 */
export function save(name: string, taskId: string, summarize = true): Routine {
  const t = tasks.get(taskId);
  if (!t) throw new Error("없는 작업(서버가 재시작됐으면 녹화가 사라짐)");
  if (t.state !== "done") throw new Error("성공한(done) 작업만 저장할 수 있다");
  if (t.outcome === "partial") throw new Error("일부만 해낸 작업은 루틴으로 저장하지 않는다(끝까지 성공한 작업만)");
  const steps = recorded(taskId);
  if (!steps?.length) throw new Error("녹화된 동작이 없다");
  const now = new Date().toISOString();
  const r: Routine = { name, goal: t.text, steps: tidy(steps), summarize, version: 1, createdAt: now, updatedAt: now, fromTask: taskId };
  path(name);
  write(r);
  hub.log({ ev: "routine_save", name, task: taskId, steps: steps.length });
  return r;
}

/**
 * 녹화 정리 — AI 가 헤매다 되돌아온 길을 뺀다
 *  - 앱 열기 바로 뒤의 '뒤로'(지난번 하위 화면에서 빠져나온 것 — 재생은 앱을 첫 화면부터 연다)
 *  - 'A 누르기 → 뒤로 → 같은 A 누르기' 는 마지막 누르기만
 *  - 팝업 '닫기·허용 안함·나중에'(확인 같은 긍정 버튼은 제외)는 있을 때만 누르기
 */
export function tidy(input: Step[]): Step[] {
  const out: Step[] = [];
  for (const s of input) {
    const prev = out[out.length - 1];
    if (s.op === "button" && s.button === "BACK" && prev?.op === "launch") continue;
    if (s.op === "tap" && out.length >= 2) {
      const a = out[out.length - 2], b = prev;
      if (a.op === "tap" && b?.op === "button" && b.button === "BACK" && JSON.stringify(a) === JSON.stringify(s)) { out.splice(-2, 2); }
    }
    // 팝업 닫기 버튼(확인·닫기·허용 안함 등)은 '있으면 누르고 없으면 건너뛰기'
    if (s.op === "tap" && s.target && isPopup(s.target)) { out.push({ ...s, optional: true }); continue; }
    out.push(s);
  }
  return out;
}

const POPUP_WORDS = ["닫기", "허용 안함", "허용 안 함", "나중에", "건너뛰기", "취소", "괜찮아요", "다음에", "오늘 하루 보지 않기", "X"];
function isPopup(t: { text?: string; id?: string }) {
  const text = (t.text ?? "").trim();
  if (/^(확인|예|네|동의|허용|계속|다음)$/.test(text)) return false;   // 긍정 버튼은 꼭 눌러야 하는 단계일 수 있다
  return POPUP_WORDS.includes(text) || /dismiss|close|button2|negative/i.test(t.id ?? "");
}

/** {{변수}} 바꿔 넣기 */
function fill(s: string, vars: Record<string, string>) {
  return s.replace(/\{\{([^{}\s]+)\}\}/g, (m, k) => (k in vars ? vars[k] : m));
}

function stepText(s: Step): string {
  switch (s.op) {
    case "launch": return `앱 열기 ${s.package}`;
    case "open_url": return `주소 열기`;
    case "tap": case "long_press": return `${s.op === "tap" ? "누르기" : "길게 누르기"} ${s.target ? describeTarget(s.target) : (s.name ? `'${s.name}'(스크린샷)` : `(${s.xr ?? s.x},${s.yr ?? s.y})`)}${s.op === "tap" && s.optional ? " (있으면)" : ""}`;
    case "type": return `입력 "${s.text.slice(0, 20)}"`;
    case "button": return `버튼 ${s.button}`;
    case "swipe": return `밀기 ${s.direction}`;
    case "ask": return `확인 받기`;
    case "hw": return `하드웨어 ${String(s.args.op)}`;
  }
}

const RISKY = /송금|이체|옮기기|결제|구매|주문|보내기|전송|발송|삭제|탈퇴|해지|확정|등록하기|제출|신청하기|충전/;

/** 단계 하나 실행. 수집할 화면 글자가 있으면 모은다 */
async function exec(device: string, s: Step, prev: Step | undefined, vars: Record<string, string>, collect: string[], alive: () => boolean, shots: Shot[]) {
  const at = async (xr?: number, yr?: number, x?: number, y?: number) => {
    if (xr == null && x != null && y != null) return { x, y };
    const sc = screenSize(await readTree(device));
    if (xr == null || yr == null || !sc) throw new Error("좌표 단계인데 화면 크기를 모름");
    return { x: Math.round(xr * sc.width), y: Math.round(yr * sc.height) };
  };
  const send = async (cmd: string, args: Record<string, unknown>, ms = 20_000) => {
    if (!alive()) throw Object.assign(new Error("작업이 취소됨"), { stop: true });
    const r = await hub.send(device, cmd, args, ms);
    // '실행됐는지 알 수 없음' 이면 다시 시도하거나 AI 에게 넘기지 않는다(두 번 실행될 수 있음)
    if (!r.ok) throw Object.assign(new Error(`${cmd} 실패: ${r.error}`), { stop: /알 수 없음|불명/.test(r.error ?? "") });
    return r.result as any;
  };
  // 결과 모으기 — 글자를 거의 안 내주는 화면(웹뷰)이면 스크린샷을 남겨 끝에 작은 AI 가 읽는다
  const look = async () => {
    const before = collect.length;
    try { gather(collect, await readTree(device)); } catch { /* 화면 읽기 실패 — 스크린샷으로라도 남긴다 */ }
    if (collect.length - before >= 3) return;
    try { shots.push(await shoot(device, "see")); if (shots.length > 6) dropShots(shots.splice(0, 1)); } catch { /* 결과 모으기 실패는 단계 실패가 아님 */ }
  };
  const fg = async () => { try { return String((await send("foreground", {}))?.package ?? ""); } catch { return ""; } };
  // 글자 없는 버튼 — 녹화 때 이름이 있으면 스크린샷에서 다시 찾고, 없으면 녹화 좌표 그대로
  const where = async (st: { xr?: number; yr?: number; x?: number; y?: number; name?: string }) => {
    if (st.name) {
      // 화면이 아직 그려지는 중일 수 있어 잠깐씩 기다리며 세 번까지
      for (let k = 0; k < 3; k++) {
        if (!alive()) throw Object.assign(new Error("작업이 취소됨"), { stop: true });
        const app = await fg();
        const p = await locate(device, fill(st.name, vars));
        // AI 가 답하는 사이 다른 앱·창으로 바뀌었으면 그 좌표는 믿지 않는다
        if (p && app && (await fg()) !== app) { await sleep(800); continue; }
        if (p) return p;
        await sleep(1500);
      }
      throw new Error(`화면에서 '${st.name}' 을(를) 못 찾음(스크린샷)`);
    }
    return at(st.xr, st.yr, st.x, st.y);
  };
  const tapOpts = { alive, scroll: true, waitMs: 2500 };
  const tapErr = (e: any) => { throw Object.assign(e, { stop: e.stop || e.unknown }); };
  switch (s.op) {
    case "launch": await send("launch", { package: s.package, fresh: true }); await sleep(1800); break;
    case "open_url": await send("open_url", { url: fill(s.url, vars) }); await sleep(2000); break;
    case "tap": {
      const target = s.target && { ...s.target, text: s.target.text && fill(s.target.text, vars) };
      // 되돌릴 수 없어 보이는 버튼인데 바로 앞에 사람 승인이 없으면 여기서 묻는다
      const label = target?.text ?? s.name;   // 글자 없는 버튼은 녹화 이름으로 판단
      if (label && RISKY.test(label) && prev?.op !== "ask") {
        const ans = String((await send("ask", { question: `루틴이 '${label}' 을(를) 누르려 해요. 진행할까요?` }, 190_000))?.answer ?? "");
        if (!ans.startsWith("승인")) throw Object.assign(new Error(`사람이 승인하지 않음(${ans || "응답 없음"})`), { stop: true });
      }
      if (target && s.optional) {
        // 팝업 닫기처럼 그때그때 뜨는 것 — 안 보이면 건너뛴다
        try { await tapTarget(device, target, { alive, waitMs: 1500 }); } catch (e: any) { if (e.stop || e.unknown) tapErr(e); break; }
      } else if (target) await tapTarget(device, target, tapOpts).catch(tapErr);
      else await send("tap", await where(s));
      await sleep(900);
      await look();   // 눌러서 연 화면 글자도 결과에 담는다
      break;
    }
    case "long_press":
      if (s.target) await tapTarget(device, s.target, { ...tapOpts, cmd: "long_press", extra: { duration: s.ms ?? 800 } }).catch(tapErr);
      else await send("long_press", { ...(await where(s)), duration: s.ms ?? 800 });
      await sleep(900); break;
    case "type": {
      const args = { text: fill(s.text, vars), submit: !!s.submit };
      // 입력칸이 늦게 열리면 잠깐 기다렸다 다시, 그래도 없으면 화면의 입력칸을 눌러 포커스
      for (let k = 0; ; k++) {
        try { await send("type", args); break; }
        catch (e: any) {
          if (e.stop || !/입력칸/.test(e.message) || k >= 2) throw e;
          await sleep(1200);
          if (k === 1) {
            const ed = (await readTree(device)).elements.find((x) => x.editable);
            if (ed) await send("tap", { x: ed.x, y: ed.y });
            await sleep(600);
          }
        }
      }
      await sleep(1200); break;
    }
    case "button": await send("button", { button: s.button }); await sleep(900); break;
    case "swipe": {
      const p = s.xr != null || s.x != null ? await at(s.xr, s.yr, s.x, s.y) : {};
      await send("swipe", { direction: s.direction, ...p, distance: s.distance });
      await sleep(1000);
      await look();   // 넘겨 본 목록도 결과에 담는다
      break;
    }
    case "ask": {
      const ans = String((await send("ask", { question: fill(s.question, vars) }, 190_000))?.answer ?? "");
      if (!ans.startsWith("승인")) throw Object.assign(new Error(`사람이 승인하지 않음(${ans || "응답 없음"})`), { stop: true });
      break;
    }
    case "hw": {
      const a = { ...s.args };
      if (typeof a.text === "string") a.text = fill(a.text, vars);
      if (typeof a.query === "string") a.query = fill(a.query, vars);   // 음악 루틴: --set 곡=○○
      if (a.op === "say") a.wait = true;   // 다음 단계(또 다른 말하기)가 앞말을 끊지 않게 끝까지 기다린다
      const res = await send("hw", a, a.op === "say" ? 80_000 : a.op === "music" || a.op === "music_next" ? 40_000 : 30_000);
      // 40초 넘는 긴 말은 다음 말하기가 끊지 않게 조금 더 기다린다(끝났는지는 알 수 없음)
      if (a.op === "say" && res?.end === "timeout") await sleep(20_000);
      // 폰이 돌려준 결과를 그대로 모은다(화면 글자가 없는 하드웨어 루틴도 무엇을 했는지 보고하게)
      const out = typeof res === "string" ? res : JSON.stringify(res ?? "").slice(0, 200);
      collect.push(`[하드웨어 ${String(a.op)}] ${out}`);
      await sleep(300);
      break;
    }
  }
}

function gather(collect: string[], tree: { elements: any[] }) {
  for (const l of screenText(tree as any)) if (!collect.includes(l)) collect.push(l);
}

export interface RunOpts { vars?: Record<string, string>; heal?: boolean; summarize?: boolean }

/** 재생 시작 → 작업 id 를 바로 돌려주고 뒤에서 돈다(진행은 GET /task/<id>) */
export function run(name: string, device: string, opts: RunOpts = {}): tasks.Task {
  const r = load(name);
  const job = tasks.createJob(device, `[루틴] ${name}`, "routine");
  hub.log({ ev: "routine_run", name, device, task: job.id });
  void play(r, job, device, opts).catch((e) => tasks.endJob(job, "error", `루틴 오류: ${(e as Error).message}`));
  return job;
}

async function play(r: Routine, job: tasks.Task, device: string, opts: RunOpts) {
  const vars = opts.vars ?? {};
  const collect: string[] = [];
  const shots: Shot[] = [];
  const t0 = Date.now();
  try { await playSteps(r, job, device, opts, vars, collect, shots, t0); } finally { dropShots(shots); }
}

async function playSteps(r: Routine, job: tasks.Task, device: string, opts: RunOpts, vars: Record<string, string>, collect: string[], shots: Shot[], t0: number) {
  for (let i = 0; i < r.steps.length; i++) {
    if (!tasks.isActive(job.id)) return;   // 폰 멈춤·취소
    const s = r.steps[i];
    tasks.jobStep(job, stepText(s));
    try {
      await exec(device, s, r.steps[i - 1], vars, collect, () => tasks.isActive(job.id), shots);
    } catch (e) {
      const err = e as Error & { stop?: boolean };
      if (err.stop || !tasks.isActive(job.id)) return tasks.endJob(job, tasks.isActive(job.id) && !/취소|승인/.test(err.message) ? "error" : "cancelled", `${i + 1}단계(${stepText(s)}): ${err.message}`);
      if (opts.heal === false) return tasks.endJob(job, "error", `${i + 1}단계(${stepText(s)})에서 막힘: ${err.message}`);
      return heal(r, job, device, i, err.message, vars);
    }
  }
  if (!tasks.isActive(job.id)) return;
  const before = collect.length;
  // 화면을 끄고 끝나는 루틴·하드웨어만 쓰는 루틴은 마지막 화면을 읽지 않는다(읽으면 꺼 둔 화면이 다시 켜진다)
  const isOff = (x: Step) => x.op === "hw" && x.args.op === "screen" && x.args.on === false;
  let off = -1;
  r.steps.forEach((x, k) => { if (isOff(x)) off = k; });
  // 마지막으로 화면을 끈 뒤에 화면을 쓰는 단계(하드웨어가 아닌 것·화면 켜기·설정 화면 열기)가 없으면 꺼진 채 끝난 것
  const endsOff = off >= 0 && r.steps.slice(off + 1).every((x) => x.op === "hw" && !["screen", "open_write_settings"].includes(String(x.args.op)));
  const noScreen = r.steps.every((x) => x.op === "hw") || endsOff;
  if (!noScreen) {
    try { gather(collect, await readTree(device)); } catch { /* 마지막 화면 못 읽어도 모은 것으로 */ }
    if (collect.length - before < 3) { try { shots.push(await shoot(device, "end")); } catch { /* 무시 */ } }
  }
  const text = collect.join("\n").slice(-12000);
  const sec = Math.round((Date.now() - t0) / 1000);
  // 하드웨어만 쓰는 루틴은 화면 요약 AI 없이 단계 결과를 그대로 보고
  const want = noScreen ? false : (opts.summarize ?? r.summarize ?? true);
  const result = want || (shots.length && !text) ? await summarize(fill(r.goal, vars), text, shots.slice(-4)).catch(() => text || "(화면 글자를 못 읽음)") : text;
  tasks.endJob(job, "done", `${result}\n(루틴 ${r.steps.length}단계 ${sec}초, AI 조작 없음)`, "ok");
}

/** 막힌 단계부터 AI 가 이어서 하고, 성공하면 그 뒤 단계를 새 녹화로 바꿔 저장 */
async function heal(r: Routine, job: tasks.Task, device: string, i: number, why: string, vars: Record<string, string>) {
  const done = r.steps.slice(0, i).map(stepText).join(" → ") || "(없음)";
  tasks.endJob(job, "error", `${i + 1}단계에서 막힘(${why}) — AI 가 이어서 합니다`);
  const prompt = `${fill(r.goal, vars)}\n\n(참고: 저장된 루틴을 재생하다 ${i + 1}단계 '${stepText(r.steps[i])}'에서 막혔다. 이미 한 단계: ${done}. 지금 화면에서 이어서 목표를 끝내라. 처음부터 다시 할 필요는 없지만, 화면이 엉뚱하면 앱을 다시 열어도 된다.)`;
  let t: tasks.Task;
  try { t = tasks.start(device, prompt, "heal"); job.next = t.id; }
  catch (e) { return hub.log({ ev: "routine_heal_fail", name: r.name, err: (e as Error).message }); }
  const end = await tasks.waitDone(t.id);
  const fresh = recorded(t.id);
  // '일부만 했다'는 복구는 루틴으로 굳히지 않는다
  if (end?.state === "done" && end.outcome !== "partial" && fresh?.length && !Object.keys(vars).length) {
    // 그사이 누가 루틴을 고치거나 지웠으면 덮어쓰지 않는다
    let cur: Routine | null = null;
    try { cur = load(r.name); } catch { /* 지워짐 */ }
    if (!cur || cur.version !== r.version || cur.updatedAt !== r.updatedAt) return hub.log({ ev: "routine_heal_skip", name: r.name });
    const next: Routine = { ...r, steps: tidy([...r.steps.slice(0, i), ...fresh]), version: r.version + 1, updatedAt: new Date().toISOString() };
    write(next);
    hub.log({ ev: "routine_healed", name: r.name, at: i, version: next.version });
  }
}
