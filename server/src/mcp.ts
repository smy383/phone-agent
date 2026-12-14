// MCP 서버(stdio) — 도구 이름은 mobile-mcp 와 같게. 실제 조작은 중계 서버 → 폰 앱
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { z } from "zod";
import { loadConfig } from "./config.ts";

const cfg = loadConfig();
const API = `http://127.0.0.1:${cfg.apiPort}`;

async function call(cmd: string, args: Record<string, unknown> = {}, device?: string, timeoutMs = 20_000) {
  let res: Response;
  try {
    res = await fetch(`${API}/cmd`, {
      method: "POST",
      headers: { authorization: `Bearer ${cfg.adminToken}`, "content-type": "application/json" },
      // 작업 모드(서버가 띄운 claude -p)에선 그 폰으로 고정
      body: JSON.stringify({ device: process.env.PHONE_AGENT_DEVICE || device, cmd, args, timeoutMs, task: process.env.PHONE_AGENT_TASK }),
    });
  } catch {
    throw new Error("중계 서버가 꺼져 있다(npm start 로 서버를 먼저 띄우세요)");
  }
  const r = (await res.json()) as { ok?: boolean; result?: any; error?: string };
  if (!r.ok) throw new Error(r.error ?? `실패(HTTP ${res.status})`);
  return r.result;
}

const text = (v: unknown) => ({ content: [{ type: "text" as const, text: typeof v === "string" ? v : JSON.stringify(v) }] });
const fail = (e: unknown) => ({ isError: true, content: [{ type: "text" as const, text: (e as Error).message }] });
const dev = { device: z.string().optional().describe("폰 이름. 한 대만 연결돼 있으면 생략") };

const server = new McpServer({ name: "phone-agent", version: "0.1.0" });

function tool<S extends z.ZodRawShape>(name: string, description: string, shape: S, run: (a: z.infer<z.ZodObject<S>>) => Promise<any>) {
  server.registerTool(name, { description, inputSchema: shape }, (async (a: any) => {
    try { return await run(a); } catch (e) { return fail(e); }
  }) as any);
}

tool("mobile_list_available_devices", "중계 서버에 연결된 폰 목록(인터넷 어디서든 붙은 폰)", {}, async () => {
  const res = await fetch(`${API}/devices`, { headers: { authorization: `Bearer ${cfg.adminToken}` } });
  return text(await res.json());
});

tool("mobile_list_elements_on_screen",
  "지금 화면의 요소 목록(글자·설명·id·좌표). 좌표는 화면 픽셀이며 x,y 는 요소 중심. 스크린샷보다 먼저 쓸 것",
  { ...dev }, async (a) => text(await call("tree", {}, a.device)));

tool("mobile_tap_text",
  "글자(또는 리소스 id)로 요소를 찾아 누른다 — 좌표 탭보다 이것을 먼저 쓸 것(목록이 밀려도 정확, 루틴 저장 가능). 기본은 글자 포함 검색, 같은 글자가 여럿이면 index(0부터, 위→아래)",
  { ...dev, text: z.string().max(200).optional(), id: z.string().max(200).optional(), exact: z.boolean().optional(), index: z.number().int().min(0).max(50).optional() },
  async (a) => text(await call("tap_text", { text: a.text, id: a.id, exact: a.exact, index: a.index }, a.device)));

tool("mobile_click_on_screen_at_coordinates", "화면 픽셀 좌표를 누른다(글자 없는 아이콘·그림일 때만. 글자가 있으면 mobile_tap_text)",
  { ...dev, x: z.number(), y: z.number(), name: z.string().max(80).optional().describe("누르는 것이 무엇인지 짧은 이름(예: '내 모임 모두 보기'). 화면 글자가 없는 곳을 누를 때 꼭 넣을 것 — 루틴 재생 때 스크린샷에서 이 이름으로 다시 찾는다") },
  async (a) => text(await call("tap", { x: a.x, y: a.y, name: a.name }, a.device)));

tool("mobile_double_tap_on_screen", "화면 픽셀 좌표를 두 번 누른다",
  { ...dev, x: z.number(), y: z.number() }, async (a) => text(await call("double_tap", { x: a.x, y: a.y }, a.device)));

tool("mobile_long_press_on_screen_at_coordinates", "길게 누르기(기본 800ms)",
  { ...dev, x: z.number(), y: z.number(), duration: z.number().min(300).max(5000).optional(), name: z.string().max(80).optional() },
  async (a) => text(await call("long_press", { x: a.x, y: a.y, duration: a.duration ?? 800, name: a.name }, a.device)));

tool("mobile_swipe_on_screen", "밀기. direction=up 이면 손가락을 위로(목록이 아래로 내려감). x,y 시작점·distance 픽셀은 생략 가능",
  { ...dev, direction: z.enum(["up", "down", "left", "right"]), x: z.number().optional(), y: z.number().optional(), distance: z.number().optional() },
  async (a) => text(await call("swipe", { direction: a.direction, x: a.x, y: a.y, distance: a.distance }, a.device)));

tool("mobile_type_keys", "지금 포커스된 입력칸 끝에 글자를 넣는다(한글 가능). submit=true 면 입력 후 엔터(검색 등)",
  { ...dev, text: z.string().max(5000), submit: z.boolean().default(false) },
  async (a) => text(await call("type", { text: a.text, submit: a.submit }, a.device)));

tool("mobile_press_button", "버튼 누르기", {
  ...dev, button: z.enum(["BACK", "HOME", "APP_SWITCH", "ENTER", "VOLUME_UP", "VOLUME_DOWN"]),
}, async (a) => text(await call("button", { button: a.button }, a.device)));

tool("mobile_launch_app", "패키지 이름으로 앱 실행",
  { ...dev, packageName: z.string() }, async (a) => text(await call("launch", { package: a.packageName }, a.device)));

tool("mobile_list_apps", "실행 가능한 앱 목록(이름·패키지)", { ...dev },
  async (a) => text(await call("apps", {}, a.device)));

tool("mobile_get_foreground_app", "맨 앞 앱 패키지", { ...dev },
  async (a) => text(await call("foreground", {}, a.device)));

tool("mobile_get_screen_size", "화면 크기(픽셀)", { ...dev },
  async (a) => text(await call("size", {}, a.device)));

tool("mobile_open_url", "http/https 주소를 기본 브라우저나 해당 앱으로 연다",
  { ...dev, url: z.string().url() }, async (a) => text(await call("open_url", { url: a.url }, a.device)));

tool("mobile_take_screenshot",
  "스크린샷(JPEG, 축소본). 요소 목록에 안 나오는 화면(게임·그림)일 때만. 좌표는 결과 글의 배율로 화면 픽셀로 바꿔 쓸 것",
  { ...dev }, async (a) => {
    const r = await call("screenshot", {}, a.device, 30_000);
    return {
      content: [
        { type: "image" as const, data: r.jpeg, mimeType: "image/jpeg" },
        { type: "text" as const, text: `이미지 ${r.width}x${r.height} (화면 전체). 화면 좌표 = (${r.left} + 이미지x × ${Number(r.scale).toFixed(3)}, ${r.top} + 이미지y × ${Number(r.scale).toFixed(3)})` },
      ],
    };
  });

tool("mobile_ask_user",
  "폰 화면에 질문을 띄우고 사람의 답(승인/거절)을 기다린다(최대 3분). 결제·송금·주문·메시지 발송·삭제처럼 되돌릴 수 없는 버튼을 누르기 직전에 반드시 쓸 것",
  { ...dev, question: z.string().max(500) },
  async (a) => text(await call("ask", { question: a.question }, a.device, 190_000)));

tool("mobile_report_progress", "지금 무엇을 하는지 폰 화면 띠에 짧게 알린다(20자 안팎)",
  { ...dev, message: z.string().max(60) },
  async (a) => text(await call("progress", { message: a.message }, a.device)));

const HW_OPS = ["status", "torch", "vibrate", "volume", "brightness", "open_write_settings", "screen", "say", "play", "stop_sound", "clipboard_set", "clipboard_get", "sensors", "music", "music_next", "music_status"] as const;
tool("mobile_hardware",
  "화면과 상관없는 폰 하드웨어 명령(화면이 꺼져 있어도 됨). op 별 인자: " +
  "status(배터리·음량·밝기·망·화면 상태 한 번에) · torch{on} 손전등 · vibrate{ms} 진동 · volume{level 0~100, stream music|ring|alarm|notification|call} · " +
  "brightness{level 0~100 또는 auto:true}(권한 없으면 open_write_settings 로 설정 화면을 연 뒤 스위치를 켠다) · screen{on}(끄면 잠금이 있는 폰은 잠긴다) · " +
  "say{text, volume?, rate?, lang?, wait? 다 말할 때까지 기다림} 폰 스피커로 말하기(폰 내장 음성) · play{file 맥의 소리 파일 경로, volume?, loop?} · stop_sound · " +
  "clipboard_set{text} · clipboard_get · sensors{types?: light|proximity|accelerometer|gyroscope|magnetic|pressure|temperature|humidity, list?} · " +
  "music{query 곡·가수·분위기, volume?} 유튜브 음악을 앱이 뒤에서 찾아 바로 튼다(유튜브 앱·화면 조작 없음, 광고 없음, 검색 결과 최대 10곡 이어 틀기, 앱 0.6.0+) · music_next 다음 곡 · music_status 지금 곡 · 멈춤은 stop_sound",
  { ...dev, op: z.enum(HW_OPS), on: z.boolean().optional(), ms: z.number().int().min(50).max(5000).optional(),
    level: z.number().int().min(0).max(100).optional(), stream: z.enum(["music", "ring", "alarm", "notification", "call"]).optional(),
    auto: z.boolean().optional(), text: z.string().max(20_000).optional(), volume: z.number().int().min(0).max(100).optional(),
    rate: z.number().min(0.5).max(2).optional(), lang: z.string().max(20).optional(), file: z.string().max(500).optional(), loop: z.boolean().optional(),
    types: z.array(z.string().max(20)).max(8).optional(), list: z.boolean().optional(), wait: z.boolean().optional(), query: z.string().max(200).optional() },
  async (a) => {
    const { device, file, ...args } = a as any;
    if (a.op === "play") {
      // 소리 파일은 맥에서 읽어 보낸다. AI 작업 모드(화면 글에 속을 수 있는 쪽)에서는 맥 파일을 읽지 않는다
      if (process.env.PHONE_AGENT_TASK) throw new Error("작업 모드에서는 play 를 쓸 수 없다(say 를 쓸 것)");
      if (!file) throw new Error("play 는 file(맥의 소리 파일 경로)이 필요");
      const { readFile, stat } = await import("node:fs/promises");
      const st = await stat(file);
      if (!st.isFile()) throw new Error("일반 파일이 아니다");
      if (st.size > 8 * 1024 * 1024) throw new Error("소리 파일이 너무 큼(8MB 까지)");
      args.data = (await readFile(file)).toString("base64");
    }
    return text(await call("hw", args, device, a.op === "say" && a.wait ? 80_000 : a.op === "music" || a.op === "music_next" ? 40_000 : 30_000));
  });

await server.connect(new StdioServerTransport());
