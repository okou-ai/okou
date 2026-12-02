// The Atom release owns this small static bundle. Never forward the visitor's
// URL, cookies, authorization, or the redemption code to the static origin.
const GIFT_ORIGIN = "https://atom.okou.ai";
const ASSET =
  /^\/gift\/assets\/[\w.-]+-[\w-]{8,}\.(?:js|css|webp|png|ttf|woff2)$/u;
const SHELL_MARKER = "__OKOU_GIFT_PUBLISHABLE_KEY__";
const API_MARKER = "__OKOU_GIFT_API_ORIGIN__";

async function giftDocument(asset, method, publicKey, apiOrigin) {
  const html = await asset.text();
  if (
    !asset.headers.get("Content-Type")?.startsWith("text/html") ||
    !html.includes(SHELL_MARKER) ||
    !html.includes(API_MARKER)
  ) {
    return new globalThis.Response("Gift page unavailable", { status: 503 });
  }
  const body =
    method === "HEAD"
      ? null
      : html.replace(SHELL_MARKER, publicKey).replace(API_MARKER, apiOrigin);
  return new globalThis.Response(body, {
    headers: { "Content-Type": "text/html; charset=UTF-8" },
  });
}

export async function atomGiftResponse(
  method,
  pathname,
  publicKey,
  apiOrigin,
  fetchAsset,
) {
  if (method !== "GET" && method !== "HEAD") {
    return new globalThis.Response(null, {
      status: 405,
      headers: { Allow: "GET, HEAD" },
    });
  }
  const shell = pathname === "/gift" || pathname === "/gift/";
  if (!shell && !ASSET.test(pathname))
    return new globalThis.Response(null, { status: 404 });
  if (
    shell &&
    (typeof publicKey !== "string" ||
      !/^pk_(?:test|live)_[A-Za-z0-9_=-]+$/u.test(publicKey))
  ) {
    return new globalThis.Response("Gift page unavailable", { status: 503 });
  }
  const target = new globalThis.URL(
    shell ? "/gift/index.html" : pathname,
    GIFT_ORIGIN,
  );
  try {
    const asset = await fetchAsset(target, {
      method: shell ? "GET" : method,
      redirect: "error",
    });
    if (!asset.ok)
      return new globalThis.Response(null, {
        status: asset.status === 404 ? 404 : 502,
      });
    const type = asset.headers.get("Content-Type") ?? "";
    if (shell) return await giftDocument(asset, method, publicKey, apiOrigin);
    // Vercel serves its admin index for unknown paths.
    if (!type || type.startsWith("text/html"))
      return new globalThis.Response(null, { status: 404 });
    return new globalThis.Response(method === "HEAD" ? null : asset.body, {
      headers: {
        "Content-Type": type,
        "Cache-Control": "public, max-age=31536000, immutable",
      },
    });
  } catch {
    return new globalThis.Response("Gift page unavailable", { status: 502 });
  }
}
