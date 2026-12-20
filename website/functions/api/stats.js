export async function onRequestGet(context) {
  let downloads = 0;
  try {
    if (context.env && context.env.DB) {
      const row = await context.env.DB.prepare(
        "SELECT value FROM stats WHERE key = 'downloads'"
      ).first();
      downloads = Number(row?.value || 0);
    }
  } catch (_) {}

  return new Response(JSON.stringify({ downloads }), {
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "public, max-age=300, s-maxage=300",
      "Access-Control-Allow-Origin": "*",
    },
  });
}
