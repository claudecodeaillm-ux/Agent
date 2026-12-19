// 모노드피 / febtt ai 공용 채팅 백엔드
// Groq 키는 Supabase 시크릿 GROQ_API_KEY에만 둔다.
const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type, x-title",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "POST") return new Response("POST only", { status: 405, headers: cors });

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
