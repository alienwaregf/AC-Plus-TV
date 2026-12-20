const ALLOWED = new Set([
  "ACPlus-TV-Launcher.apk",
  "ACPlus-TV-Launcher-NoHome.apk",
]);

export async function onRequestGet(context) {
  const file = String(context.params.file || "").trim();
  if (!ALLOWED.has(file)) {
    return new Response("Not found", { status: 404 });
  }

  // Atomically increment download counter in D1 without delaying the redirect
  if (context.env && context.env.DB) {
    context.waitUntil(
      context.env.DB.prepare(
        "INSERT INTO stats (key, value) VALUES ('downloads', 1) ON CONFLICT(key) DO UPDATE SET value = value + 1"
      ).run().catch(() => {})
    );
  }

  const target = new URL(`/downloads/${file}`, context.request.url);
  return Response.redirect(target.toString(), 302);
}
