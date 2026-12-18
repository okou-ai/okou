export interface Env {
  readonly NODE_UPDATES_ORIGIN: string;
  readonly ALLOWED_HOSTNAME?: string;
}

const SEMVER_PATTERN = /^\d{1,6}\.\d{1,6}\.\d{1,6}$/u;
const ASSET_PATTERN =
  /^\/v(\d{1,6}\.\d{1,6}\.\d{1,6})\/(SHA256SUMS|provenance\.sigstore\.json|okou-node-(?:darwin-(?:arm64|x86_64)|linux-(?:aarch64|x86_64)))$/u;

interface NodeUpdateManifest {
  readonly schemaVersion: 1;
  readonly version: string;
  readonly pubDate: string;
}

function parseManifest(raw: unknown): NodeUpdateManifest | null {
  if (typeof raw !== "object" || raw === null) {
    return null;
  }
  const record = raw as Record<string, unknown>;
  if (record.schemaVersion !== 1) {
    return null;
  }
  if (
    typeof record.version !== "string" ||
    !SEMVER_PATTERN.test(record.version)
  ) {
    return null;
  }
  if (typeof record.pubDate !== "string" || record.pubDate.length === 0) {
    return null;
  }
  return {
    schemaVersion: 1,
    version: record.version,
    pubDate: record.pubDate,
  };
}

function contentTypeForAsset(asset: string): string {
  if (asset === "SHA256SUMS") {
    return "text/plain; charset=utf-8";
  }
  if (asset === "provenance.sigstore.json") {
    return "application/json";
  }
  return "application/octet-stream";
}

function buildResponse(
  method: string,
  body: BodyInit | null,
  contentType: string,
  cacheControl: string,
): Response {
  return new Response(method === "HEAD" ? null : body, {
    status: 200,
    headers: {
      "Content-Type": contentType,
      "Cache-Control": cacheControl,
      "X-Content-Type-Options": "nosniff",
    },
  });
}

async function fetchUpstream(
  url: string,
  cacheTtlSeconds: number,
): Promise<Response | null> {
  // Cloudflare Workers (workerd) rejects redirect: "error" with TypeError;
  // use "manual" so 3xx responses are not followed and fail the status === 200 guard.
  const init: RequestInit = {
    method: "GET",
    redirect: "manual",
    headers: {
      "User-Agent": "okou-node-install",
    },
  };
  const cfInit = init as RequestInit & {
    cf?: {
      cacheEverything: boolean;
      cacheTtlByStatus: Record<string, number>;
    };
  };
  if (cacheTtlSeconds > 0) {
    cfInit.cf = {
      cacheEverything: true,
      cacheTtlByStatus: {
        "200-299": cacheTtlSeconds,
        "300-599": 0,
      },
    };
  }
  try {
    return await fetch(url, init);
  } catch {
    return null;
  }
}

async function mapUpstreamFailure(
  upstream: Response | null,
): Promise<Response> {
  if (!upstream) {
    return new Response(null, { status: 502 });
  }
  await upstream.body?.cancel();
  return new Response(null, {
    status: upstream.status === 404 ? 404 : 502,
  });
}

async function streamUpstream(
  method: string,
  url: string,
  cacheTtlSeconds: number,
  contentType: string,
  cacheControl: string,
): Promise<Response> {
  const upstream = await fetchUpstream(url, cacheTtlSeconds);
  if (!upstream || upstream.status !== 200) {
    return mapUpstreamFailure(upstream);
  }
  if (method === "HEAD") {
    await upstream.body?.cancel();
    return buildResponse(method, null, contentType, cacheControl);
  }
  return buildResponse(method, upstream.body, contentType, cacheControl);
}

async function serveManifest(
  method: string,
  pathname: "/manifest" | "/manifest.json",
  origin: string,
): Promise<Response> {
  const upstream = await fetchUpstream(`${origin}/manifest.json`, 0);
  if (!upstream || upstream.status !== 200) {
    return mapUpstreamFailure(upstream);
  }
  let parsed: NodeUpdateManifest | null = null;
  try {
    parsed = parseManifest(await upstream.json());
  } catch {
    return new Response(null, { status: 502 });
  }
  if (!parsed) {
    return new Response(null, { status: 502 });
  }
  if (pathname === "/manifest") {
    return buildResponse(
      method,
      JSON.stringify({ "crates/okou-node": parsed.version }),
      "application/json",
      "public, max-age=60",
    );
  }
  return buildResponse(
    method,
    JSON.stringify(parsed),
    "application/json",
    "no-store",
  );
}

function resolveOrigin(env: Env): string {
  let origin = env.NODE_UPDATES_ORIGIN.trim();
  while (origin.endsWith("/")) {
    origin = origin.slice(0, -1);
  }
  if (origin.length === 0) {
    throw new Error("NODE_UPDATES_ORIGIN must be configured");
  }
  return origin;
}

async function handleRequest(request: Request, env: Env): Promise<Response> {
  const url = new URL(request.url);
  if (env.ALLOWED_HOSTNAME && url.hostname !== env.ALLOWED_HOSTNAME) {
    return new Response(null, { status: 404 });
  }
  if (url.search.length > 0) {
    return new Response(null, { status: 404 });
  }
  if (request.method !== "GET" && request.method !== "HEAD") {
    return new Response(null, {
      status: 405,
      headers: { Allow: "GET, HEAD" },
    });
  }

  const origin = resolveOrigin(env);
  const { pathname } = url;

  if (pathname === "/" || pathname === "/install.sh") {
    return streamUpstream(
      request.method,
      `${origin}/install.sh`,
      300,
      "text/plain; charset=utf-8",
      "public, max-age=300",
    );
  }

  if (pathname === "/manifest" || pathname === "/manifest.json") {
    return serveManifest(request.method, pathname, origin);
  }

  const assetMatch = ASSET_PATTERN.exec(pathname);
  const version = assetMatch?.[1];
  const asset = assetMatch?.[2];
  if (!version || !asset) {
    return new Response(null, { status: 404 });
  }

  return streamUpstream(
    request.method,
    `${origin}/releases/v${version}/${asset}`,
    3600,
    contentTypeForAsset(asset),
    "public, max-age=31536000, immutable",
  );
}

export default {
  fetch(request: Request, env: Env): Promise<Response> {
    return handleRequest(request, env);
  },
};
