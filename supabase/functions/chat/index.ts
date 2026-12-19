// 모노드피 / febtt ai 공용 채팅 백엔드
// Groq 키는 Supabase 시크릿 GROQ_API_KEY에만 둔다.
//
// 보안 설정(선택, Supabase Edge Function Secrets):
//   ALLOWED_ORIGINS  - 쉼표로 구분한 허용 오리진. 기본값: https://localhost,capacitor://localhost,http://localhost,https://claudecodeaillm-ux.github.io
//   MONO_CLIENT_TOKEN - 설정하면 클라이언트가 x-mono-client 헤더(또는 Authorization: Bearer <토큰>)에
//                       같은 값을 보내야만 응답한다. 앱(모노드피/febtt)은 window.__MONO_CLIENT_TOKEN 을 헤더로 보낸다.
//                       비어 있으면 인증 검사를 하지 않는다(전환기: 서버 함수만 먼저 배포해도 기존 앱이 깨지지 않음).
// 배포: supabase functions deploy chat  (시크릿은 supabase secrets set KEY=VALUE)

const DEFAULT_ORIGINS = [
  "https://localhost",
  "capacitor://localhost",
  "http://localhost",
  "https://claudecodeaillm-ux.github.io",
];

function allowedOrigins(): string[] {
  const raw = Deno.env.get("ALLOWED_ORIGINS") || "";
  const extra = raw.split(",").map((s) => s.trim()).filter(Boolean);
  return [...new Set([...DEFAULT_ORIGINS, ...extra])];
}

function corsHeaders(origin: string | null, allowOrigin: string | null): Record<string, string> {
  const h: Record<string, string> = {
    "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type, x-title, x-mono-client",
    "Access-Control-Allow-Methods": "POST, OPTIONS",
    "Access-Control-Max-Age": "86400",
    "Vary": "Origin",
  };
  // 오리진이 허용 목록에 있으면 정확히 그 오리진만 돌려준다 (와일드카드 금지).
  if (origin && allowOrigin) h["Access-Control-Allow-Origin"] = allowOrigin;
  return h;
}

function timingSafeEqualStr(a: string, b: string): boolean {
  const enc = new TextEncoder();
  const ab = enc.encode(a), bb = enc.encode(b);
  if (ab.length !== bb.length) return false;
  let diff = 0;
  for (let i = 0; i < ab.length; i++) diff |= ab[i] ^ bb[i];
  return diff === 0;
}

Deno.serve(async (req) => {
  const origin = req.headers.get("origin");
  const allowed = allowedOrigins();
  const originOk = !origin || allowed.includes(origin);
  const allowOrigin = originOk ? (origin ?? null) : null;
  const cors = corsHeaders(origin, allowOrigin);

  if (origin && !originOk) {
    return Response.json({ error: "허용되지 않은 출처예요" }, { status: 403, headers: cors });
  }
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "POST") return new Response("POST only", { status: 405, headers: cors });

  // 앱-서버 공유 토큰 인증 (MONO_CLIENT_TOKEN 이 설정된 경우에만 강제)
  const expectedToken = Deno.env.get("MONO_CLIENT_TOKEN") || "";
  if (expectedToken) {
    const given = req.headers.get("x-mono-client")
      || ((req.headers.get("authorization") || "").match(/^Bearer\s+(.+)$/i)?.[1] || "");
    if (!timingSafeEqualStr(given.trim(), expectedToken)) {
      return Response.json({ error: "인증이 필요해요" }, { status: 401, headers: cors });
    }
  }

  const key = Deno.env.get("GROQ_API_KEY");
  if (!key) return Response.json({ error: "GROQ_API_KEY 시크릿이 없어요" }, { status: 500, headers: cors });

  let body: any;
  try { body = await req.json(); } catch {
    return Response.json({ error: "JSON이 필요해요" }, { status: 400, headers: cors });
  }

  const messages = Array.isArray(body.messages) ? body.messages.slice(-30) : null;
  if (!messages?.length) return Response.json({ error: "messages가 필요해요" }, { status: 400, headers: cors });

  // screen: 화면 조작 세션(스크린샷 포함)용 비전 모델
  const model = body.app === "febtt" ? "qwen/qwen3.8-27b"
    : body.app === "screen" ? "qwen/qwen3.8-27b"
    : "openai/gpt-oss-120b";

  const upstream = await fetch("https://api.groq.com/openai/v1/chat/completions", {
    method: "POST",
    headers: { "Content-Type": "application/json", Authorization: `Bearer ${key}` },
    body: JSON.stringify({
      model,
      messages,
      tools: body.tools,
      tool_choice: body.tools ? "auto" : undefined,
      temperature: body.app === "febtt" ? 0.9 : 0.7,
      max_tokens: body.app === "febtt" ? 300 : 2000,
      stream: !!body.stream,
    }),
  });

  if (body.stream && upstream.ok && upstream.body) {
    return new Response(upstream.body, {
      headers: { ...cors, "Content-Type": "text/event-stream", "Cache-Control": "no-cache" },
    });
  }
  const text = await upstream.text();
  return new Response(text, {
    status: upstream.status,
    headers: { ...cors, "Content-Type": "application/json" },
  });
});
