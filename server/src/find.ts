// 화면 요소 찾기 — 좌표 대신 '글자·id' 로 누르기 위한 공용 함수(AI 탭·루틴 재생이 함께 씀)

export interface El {
  type?: string; x: number; y: number; rect?: number[];
  text?: string; label?: string; hint?: string; id?: string;
  clickable?: boolean; editable?: boolean; scrollable?: boolean;
}
export interface Tree { package?: string; screen?: { width: number; height: number }; elements: El[] }

/** 요소를 가리키는 방법 — 녹화·재생에 그대로 저장된다 */
export interface Target {
  text?: string;      // 요소 글자(라벨·힌트)
  exact?: boolean;    // true = 글자 전체 일치, 아니면 포함
  id?: string;        // 리소스 id (있으면 우선)
  index?: number;     // 같은 조건이 여러 개면 n번째(0부터, 위→아래)
  contains?: boolean; // true = '똑같은 글자 먼저' 규칙 없이 포함 검색만(여러 줄 요소를 첫 줄로 가리킬 때)
}

const norm = (s: string) => s.replace(/\s+/g, " ").trim();
const textOf = (e: El) => norm([e.text ?? "", e.label ?? "", e.hint ?? ""].join(" "));
const names = (e: El) => [e.text, e.label, e.hint].filter(Boolean).map((x) => norm(String(x)));

/** 조건에 맞는 요소들(위→아래, 왼→오 순) */
export function findAll(tree: Tree, t: Target): El[] {
  const want = t.text ? norm(t.text) : "";
  const hits = tree.elements.filter((e) => {
    if (t.id && e.id !== t.id) return false;
    if (!want) return !!t.id;
    const s = textOf(e);
    return t.exact ? names(e).includes(want) : s.includes(want);
  });
  // 글자 포함으로 찾으면 바깥 큰 상자도 함께 걸린다 → 가장 작은(안쪽) 것을 앞에
  return hits.sort((a, b) => (a.y - b.y) || (a.x - b.x) || area(a) - area(b));
}

/** 고를 목록: 글자가 '똑같은' 것이 하나라도 있으면 그것들만, 없으면 '포함'하는 것들("배터리"가 "배터리 및 디바이스 케어"보다 먼저) */
export function candidates(tree: Tree, t: Target): El[] {
  const exact = dedupeNested(findAll(tree, { ...t, exact: true }));
  if (t.contains) return dedupeNested(findAll(tree, { ...t, exact: false }));
  if (t.exact || !t.text || exact.length) return t.text ? exact : dedupeNested(findAll(tree, t));
  return dedupeNested(findAll(tree, t));
}
export function findOne(tree: Tree, t: Target): El | null {
  return candidates(tree, t)[t.index ?? 0] ?? null;
}

function area(e: El) { const r = e.rect; return r ? (r[2] - r[0]) * (r[3] - r[1]) : 0; }
function inside(a: El, b: El) {
  const r = a.rect, q = b.rect;
  return !!r && !!q && r[0] >= q[0] && r[1] >= q[1] && r[2] <= q[2] && r[3] <= q[3];
}
/** 서로 겹쳐 담긴 후보(바깥 상자·안쪽 글자)는 안쪽 하나만 남긴다 — n번째가 줄 단위로 세어지게 */
function dedupeNested(list: El[]): El[] {
  return list.filter((a) => !list.some((b) => b !== a && inside(b, a) && area(b) < area(a)));
}

/**
 * 좌표를 누른 요소 → 다시 찾을 수 있는 요소(녹화 때 좌표 탭을 글자 기준으로 바꾸기).
 * 누른 자리를 덮는 가장 작은 '누를 수 있는' 요소를 고르고, 그 안의 글자 요소를 대표로 쓴다
 * (설정 목록처럼 줄은 글자가 없고 안쪽 TextView 에만 글자가 있는 경우).
 */
export function elementAt(tree: Tree, x: number, y: number): El | null {
  const covers = (e: El) => !!e.rect && x >= e.rect[0] && x <= e.rect[2] && y >= e.rect[1] && y <= e.rect[3];
  const named = (e: El) => names(e).length > 0;
  const small = (l: El[]) => l.sort((a, b) => area(a) - area(b))[0] ?? null;
  const direct = small(tree.elements.filter((e) => covers(e) && named(e) && !e.scrollable));
  const box = small(tree.elements.filter((e) => covers(e) && e.clickable && !e.scrollable));
  if (direct && (!box || inside(direct, box))) return direct;
  if (box) {
    if (named(box)) return box;
    // 줄 안의 첫 글자 요소(위→아래)
    const kids = tree.elements.filter((e) => e !== box && named(e) && inside(e, box)).sort((a, b) => (a.y - b.y) || (a.x - b.x));
    if (kids[0]) return kids[0];
    if (box.id) return box;
  }
  return direct;
}

/** 요소를 다시 찾을 수 있는 가장 짧은 조건(첫 줄 글자 + id + 몇 번째) */
export function targetFor(tree: Tree, e: El): Target | null {
  const first = norm((e.text || e.label || e.hint || "").split("\n")[0]).slice(0, 60);
  if (!first && !e.id) return null;
  const t: Target = {};
  if (e.id) t.id = e.id;
  if (first) t.text = first;
  const pick = (q: Target) => {
    const all = candidates(tree, q);
    let i = all.indexOf(e);
    if (i < 0) i = all.findIndex((c) => inside(c, e));   // e 가 바깥 상자라 걸러졌으면 그 안의 글자 요소
    return i;
  };
  let i = pick(t);
  if (i < 0) {
    // 첫 줄만 같은 다른 요소가 있으면(여러 줄 항목) 포함 검색 목록에서 몇 번째인지로 가리킨다
    const c: Target = { ...t, contains: true };
    const j = pick(c);
    if (j >= 0) { if (j > 0) c.index = j; return c; }
    return t;
  }
  if (i > 0) t.index = i;
  return t;
}

/** 화면 글자 모음(루틴 결과로 돌려줄 때) */
export function screenText(tree: Tree): string[] {
  const out: string[] = [];
  for (const e of tree.elements) {
    for (const s of names(e)) if (s && !out.includes(s)) out.push(s);
  }
  return out;
}

export function describeTarget(t: Target): string {
  return [t.text ? `"${t.text}"` : "", t.id ? `#${t.id.split("/").pop()}` : "", t.index ? `${t.index + 1}번째` : ""].filter(Boolean).join(" ");
}
