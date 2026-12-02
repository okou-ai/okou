type CacheWork = { waitUntil(work: Promise<unknown>): void };

/** Only server-owned bytes enter this named cache. Access decisions, browser
 * cookies and viewer-specific headers are applied separately for each request. */
export async function siteByteCache(
  request: Request,
  parts: string[],
  execution: CacheWork,
) {
  const url = new URL(request.url);
  url.pathname = "/.okou/cache/" + parts.map(encodeURIComponent).join("/");
  url.search = "";
  const key = new Request(url);
  try {
    const cache = await caches.open("hosted-site-bytes-v1");
    const response = await cache.match(key);
    return {
      response,
      store(bytes: Response) {
        bytes.headers.set("Cache-Control", "public, max-age=3600");
        execution.waitUntil(
          cache.put(key, bytes).catch((error: unknown) => {
            console.warn("Hosted site byte cache write unavailable", error);
          }),
        );
      },
    };
  } catch (error) {
    // Storage remains authoritative when the optional byte cache is unavailable.
    console.warn("Hosted site byte cache read unavailable", error);
    return undefined;
  }
}

/** Called only after admission and lookup of an ordinary asset in its deployment manifest. */
export async function serveSiteAsset(
  request: Request,
  siteId: string,
  deploymentId: string,
  path: string,
  immutableContent: boolean,
  load: () => Promise<Response>,
  execution: CacheWork,
): Promise<Response> {
  // A named cache keeps internal byte entries separate from client URLs and
  // responses with Set-Cookie. Old uploads without verified bytes re-read R2.
  const entry = immutableContent
    ? await siteByteCache(
        request,
        [siteId, deploymentId, "file", path],
        execution,
      )
    : undefined;
  const response = entry?.response ?? (await load());
  if (!entry?.response && request.method === "GET" && response.status === 200)
    entry?.store(response.clone());

  const headers = new Headers(response.headers);
  // Revalidating the rolling URL against a new deployment must pick up its
  // representation metadata even when the R2 object ETag happens to match.
  const objectTag = headers.get("ETag");
  const etag = objectTag && `"${deploymentId}:${objectTag.slice(1)}`;
  if (etag) headers.set("ETag", etag);
  if (
    response.status === 200 &&
    etag &&
    request.headers
      .get("If-None-Match")
      ?.split(",")
      .some((tag) => {
        return tag.trim() === "*" || tag.trim().replace(/^W\//u, "") === etag;
      })
  ) {
    headers.delete("Content-Length");
    return new Response(null, { status: 304, headers });
  }
  return new Response(request.method === "HEAD" ? null : response.body, {
    status: response.status,
    headers,
  });
}
