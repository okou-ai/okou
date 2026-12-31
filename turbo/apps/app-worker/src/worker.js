import { createClerkClient } from "@clerk/backend";
import {
  derivePlatformServiceOrigin,
  okouApiPreviewJobRef,
  okouAppPreviewJobRef,
} from "@okouai/core/platform-service-origin";
import { isDomainConnectReturn } from "@okouai/core/integration-routes";
import { ARTIFACT_OG_BRAND, artifactOgHtml } from "@okouai/core/artifact-og";
import { artifactOgMetadataSchema } from "@okouai/api-contracts/contracts/artifact-og-metadata";
import { HOSTED_SITE_ACCESS_PATH } from "@okouai/api-contracts/contracts/hosted-site-access";

import { isBoundPublicPreview } from "./preview-origin.js";
import { nativeConnectorAuthorizationResponse } from "./native-connector-authorization.js";

import posthogClientMetadata from "../assets/posthog-metadata.json" with { type: "json" };

const POSTHOG_CLIENT_METADATA_PATH = "/connectors/posthog/metadata.json";
const POSTHOG_CLIENT_METADATA_BODY = JSON.stringify(posthogClientMetadata);
const COPPER_CALLBACK_PATH = "/connectors/copper/callback";
const COPPER_CALLBACK_FIELDS = ["code", "state", "error", "error_description"];
const COPPER_CALLBACK_MAX_BODY_BYTES = 16 * 1024;
const SHARED_THREAD_PATH =
  /^\/share\/threads\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\/?$/iu;
const APP_ASSET_PATH_PREFIX = "/okou-app/assets/";
const APP_API_PREFETCH_PATHS = [
  "/api/feature-switches/enabled",
  "/api/bootstrap",
  "/api/realtime/token",
  "/api/v2/models",
];
const APP_API_PREFETCH_MARKER = "<!--okou-app-api-prefetch-->";
// The deferred app module waits for HTML EOF, so prefetch must not extend the
// navigation indefinitely.
const APP_API_PREFETCH_BUDGET_MS = 500;
const APP_ASSET_REQUEST_HEADER_NAMES = [
  "Accept",
  "If-Modified-Since",
  "If-None-Match",
  "Range",
];
const PRODUCTION_APP_HOSTNAME = "app.okou.ai";
const VERCEL_PROTECTION_BYPASS = "x-vercel-protection-bypass";
const CLERK_EDGE_SESSION_TIMEOUT_MS = 1000;
const CLERK_EDGE_SESSION_PREVIEW_HOSTNAME_PATTERN =
  /^pr-[1-9][0-9]*-app-okou-app-preview\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.workers\.dev$/u;
const SECURITY_HEADERS = {
  "Permissions-Policy":
    "camera=(), geolocation=(), payment=(), usb=(), serial=(), display-capture=(self), clipboard-read=(), microphone=(self), bluetooth=(self), clipboard-write=(self), fullscreen=(self)",
  "Referrer-Policy": "strict-origin-when-cross-origin",
  "Strict-Transport-Security": "max-age=31536000; includeSubDomains",
  "X-Content-Type-Options": "nosniff",
  "X-Frame-Options": "DENY",
};
const EMBEDDED_SHELL_CONTENT_TYPES = new Map([
  ["/favicon.ico", "image/x-icon"],
  ["/index.html", "text/html; charset=UTF-8"],
  ["/sw.js", "application/javascript; charset=UTF-8"],
  ["/manifest.webmanifest", "application/manifest+json; charset=UTF-8"],
  ["/robots.txt", "text/plain; charset=UTF-8"],
  ["/icons/icon-192.png", "image/png"],
  ["/icons/icon-512.png", "image/png"],
  ["/icons/icon-512-maskable.png", "image/png"],
  [POSTHOG_CLIENT_METADATA_PATH, "application/json; charset=UTF-8"],
]);

const OKOU_APP_METADATA = {
  brandName: "Okou",
  canonicalUrl: "https://app.okou.ai/",
  description:
    "An AI teammate that connects to 4,000+ tools: get the right data, run agentic workflows, and deliver finished work with team-wide context.",
  documentTitle: "AI Teammate for Real Work — More Done, Same Team | Okou",
  openGraphTitle: "AI Teammate for Real Work — More Done, Same Team | Okou",
  staticAssetsOrigin: "https://static.okou.io",
  twitterDescription:
    "An AI teammate that connects to 4,000+ tools: get the right data, run agentic workflows, and deliver finished work with team-wide context.",
};

function apiOrigin(requestUrl) {
  const origin = derivePlatformServiceOrigin(requestUrl.origin, "api");
  if (origin === requestUrl.origin) {
    throw new Error("App API origin is unavailable");
  }
  return origin;
}

function setMetaContent(content) {
  return {
    element(element) {
      element.setAttribute("content", content);
    },
  };
}

function setBrandContext(brandName) {
  return {
    element(element) {
      element.setAttribute("data-app-brand-name", brandName);
    },
  };
}

function removeElement() {
  return {
    element(element) {
      element.remove();
    },
  };
}

function previewAppAssetHtml(indexHtml, requestUrl, env) {
  if (
    !requestUrl.hostname.toLowerCase().endsWith(".workers.dev") &&
    !isBoundPublicPreview(requestUrl, env)
  ) {
    return indexHtml;
  }

  const previewAssetBase = `${requestUrl.origin}${APP_ASSET_PATH_PREFIX}`;
  return indexHtml.replaceAll(
    `${OKOU_APP_METADATA.staticAssetsOrigin}${APP_ASSET_PATH_PREFIX}`,
    previewAssetBase,
  );
}

function htmlResponse(indexHtml, assetResponse, status, cacheControl) {
  const headers = new Headers(assetResponse.headers);
  headers.delete("Content-Encoding");
  headers.delete("Content-Length");
  headers.delete("ETag");
  headers.set("Content-Type", "text/html; charset=UTF-8");
  headers.set("Cache-Control", cacheControl);
  headers.set("X-Robots-Tag", "noindex, nofollow");
  return new Response(indexHtml, { status, headers });
}

function noIndexResponse(response, cacheControl) {
  const headers = new Headers(response.headers);
  headers.delete("Content-Encoding");
  headers.delete("Content-Length");
  headers.delete("ETag");
  headers.set("Cache-Control", cacheControl);
  headers.set("X-Robots-Tag", "noindex, nofollow");
  return new Response(response.body, {
    status: response.status,
    statusText: response.statusText,
    headers,
  });
}

function serializeJsonForScript(value) {
  return JSON.stringify(value)
    .replaceAll("<", "\\u003c")
    .replaceAll("\u2028", "\\u2028")
    .replaceAll("\u2029", "\\u2029");
}

function matchesPreviewApi(requestUrl, origin) {
  const api = new globalThis.URL(origin);
  const ref = okouAppPreviewJobRef(requestUrl.host);
  return (
    ref !== null &&
    requestUrl.protocol === "https:" &&
    api.protocol === "https:" &&
    okouApiPreviewJobRef(api.host) === ref
  );
}

function appApiPrefetchRequestHeaders(request, requestUrl, origin) {
  const headers = new Headers({
    Accept: "application/json",
    Origin: requestUrl.origin,
  });
  const cookie = request.headers.get("Cookie");
  if (cookie !== null) {
    headers.set("Cookie", cookie);
  }
  const bypass =
    requestUrl.searchParams.get(VERCEL_PROTECTION_BYPASS) ??
    request.headers.get(VERCEL_PROTECTION_BYPASS);
  if (bypass !== null && matchesPreviewApi(requestUrl, origin)) {
    headers.set(VERCEL_PROTECTION_BYPASS, bypass);
  }
  return headers;
}

async function fetchAppApiJson(path, origin, headers, fetcher, signal) {
  let response;
  try {
    response = await fetcher(new URL(path, origin), {
      headers,
      method: "GET",
      redirect: headers.has(VERCEL_PROTECTION_BYPASS) ? "manual" : "follow",
      signal,
    });
  } catch {
    return null;
  }
  if (!response.ok) {
    return null;
  }

  let body;
  try {
    body = await response.json();
  } catch {
    return null;
  }
  return { body };
}

function appApiPrefetchScript(path, body, status = 200) {
  return `<script type="application/json" data-okou-api-bootstrap="" data-method="GET" data-path="${encodeURIComponent(path)}" data-content-type="application/json" data-status="${status}">${serializeJsonForScript(body)}</script>`;
}

// Keep the App's existing one-shot responses and independent refresh paths.
function appApiPrefetchScripts(path, body) {
  if (path !== "/api/bootstrap") {
    return appApiPrefetchScript(path, body);
  }
  // An incomplete aggregate must not interrupt the HTML stream.
  if (
    !body?.onboarding ||
    !body.featureGuide ||
    !body.preferences?.body ||
    (body.preferences.status !== 200 && body.preferences.status !== 409)
  ) {
    return "";
  }
  const { org, onboarding, preferences, featureGuide } = body;
  return [
    org ? appApiPrefetchScript("/api/org", org) : "",
    appApiPrefetchScript("/api/onboarding/status", onboarding),
    appApiPrefetchScript(
      "/api/user-preferences",
      preferences.body,
      preferences.status,
    ),
    appApiPrefetchScript("/api/feature-guides/current", featureGuide),
  ].join("");
}

function appApiPrefetchStream(request, requestUrl, fetcher) {
  const encoder = new globalThis.TextEncoder();
  const origin = apiOrigin(requestUrl);
  const headers = appApiPrefetchRequestHeaders(request, requestUrl, origin);
  return new globalThis.ReadableStream({
    async start(controller) {
      const abortController = new globalThis.AbortController();
      let acceptingResults = true;
      const requests = Promise.all(
        APP_API_PREFETCH_PATHS.map(async (path) => {
          const result = await fetchAppApiJson(
            path,
            origin,
            headers,
            fetcher,
            abortController.signal,
          );
          if (result === null || !acceptingResults) {
            return;
          }
          controller.enqueue(
            encoder.encode(appApiPrefetchScripts(path, result.body)),
          );
        }),
      );
      let timeoutId;
      const deadline = new Promise((resolve) => {
        timeoutId = globalThis.setTimeout(() => {
          acceptingResults = false;
          abortController.abort();
          resolve();
        }, APP_API_PREFETCH_BUDGET_MS);
      });
      await Promise.race([requests, deadline]);
      acceptingResults = false;
      globalThis.clearTimeout(timeoutId);
      controller.close();
    },
  });
}

function byteSequenceIndex(bytes, sequence) {
  const lastStart = bytes.length - sequence.length;
  for (let start = 0; start <= lastStart; start += 1) {
    let matches = true;
    for (let offset = 0; offset < sequence.length; offset += 1) {
      if (bytes[start + offset] !== sequence[offset]) {
        matches = false;
        break;
      }
    }
    if (matches) {
      return start;
    }
  }
  return -1;
}

// HTMLRewriter drains replacement streams before flushing its outer buffer.
// Splice into the top-level response so each API result can reach the browser.
function appApiPrefetchResponse(response, prefetchState) {
  const sourceReader = response.body.getReader();
  const marker = new globalThis.TextEncoder().encode(APP_API_PREFETCH_MARKER);
  const body = new globalThis.ReadableStream({
    async start(controller) {
      let pending = new Uint8Array();
      let injected = false;
      while (true) {
        const source = await sourceReader.read();
        if (source.done) {
          break;
        }
        if (injected) {
          controller.enqueue(source.value);
          continue;
        }

        const combined = new Uint8Array(pending.length + source.value.length);
        combined.set(pending);
        combined.set(source.value, pending.length);
        const markerIndex = byteSequenceIndex(combined, marker);
        if (markerIndex === -1) {
          const writeLength = Math.max(0, combined.length - marker.length + 1);
          if (writeLength > 0) {
            controller.enqueue(combined.slice(0, writeLength));
          }
          pending = combined.slice(writeLength);
          continue;
        }

        if (markerIndex > 0) {
          controller.enqueue(combined.slice(0, markerIndex));
        }
        const prefetchStream = prefetchState.stream;
        if (prefetchStream === null) {
          throw new Error("App API prefetch stream is unavailable");
        }
        const prefetchReader = prefetchStream.getReader();
        while (true) {
          const prefetched = await prefetchReader.read();
          if (prefetched.done) {
            break;
          }
          controller.enqueue(prefetched.value);
        }
        const remaining = combined.slice(markerIndex + marker.length);
        if (remaining.length > 0) {
          controller.enqueue(remaining);
        }
        pending = new Uint8Array();
        injected = true;
      }
      if (pending.length > 0) {
        controller.enqueue(pending);
      }
      controller.close();
    },
  });
  return new Response(body, {
    headers: response.headers,
    status: response.status,
    statusText: response.statusText,
  });
}

function clerkEdgeSessionAuthorizedParty(requestUrl, env) {
  if (requestUrl.protocol !== "https:") {
    return null;
  }
  if (requestUrl.hostname === PRODUCTION_APP_HOSTNAME) {
    return requestUrl.origin;
  }
  return (CLERK_EDGE_SESSION_PREVIEW_HOSTNAME_PATTERN.test(
    requestUrl.hostname,
  ) ||
    (/^pr-[1-9][0-9]*-app\.omby\.ai$/u.test(requestUrl.hostname) &&
      isBoundPublicPreview(requestUrl, env))) &&
    env.CLERK_EDGE_AUTHORIZED_PARTY === requestUrl.origin
    ? requestUrl.origin
    : null;
}

async function clerkEdgeSession(
  request,
  env,
  authorizedParty,
  clerkClientFactory,
) {
  let timeoutId;
  try {
    const publishableKey = env.CLERK_PUBLISHABLE_KEY;
    const secretKey = env.CLERK_SECRET_KEY;
    if (
      typeof publishableKey !== "string" ||
      publishableKey.length === 0 ||
      typeof secretKey !== "string" ||
      secretKey.length === 0
    ) {
      return null;
    }

    const timeout = new Promise((resolve) => {
      timeoutId = globalThis.setTimeout(() => {
        resolve(null);
      }, CLERK_EDGE_SESSION_TIMEOUT_MS);
    });
    const authentication = Promise.resolve().then(() => {
      const clerk = clerkClientFactory({
        publishableKey,
        secretKey,
        telemetry: { disabled: true },
      });
      return clerk.authenticateRequest(request, {
        acceptsToken: "session_token",
        authorizedParties: [authorizedParty],
      });
    });
    const requestState = await Promise.race([authentication, timeout]);
    // App shell session bootstrap must not forward Clerk browser mutations.
    if (
      requestState === null ||
      !requestState.isAuthenticated ||
      requestState.headers.has("Location") ||
      requestState.headers.has("Set-Cookie")
    ) {
      return null;
    }

    const { orgId, userId, sessionId } = requestState.toAuth();
    if (
      typeof userId !== "string" ||
      userId.length === 0 ||
      typeof sessionId !== "string" ||
      sessionId.length === 0
    ) {
      return null;
    }
    return {
      orgId: typeof orgId === "string" && orgId.length > 0 ? orgId : null,
      session: { userId, sessionId },
    };
  } catch {
    // Clerk must never affect availability of the existing app shell.
    return null;
  } finally {
    if (timeoutId !== undefined) {
      globalThis.clearTimeout(timeoutId);
    }
  }
}

function rewriteAppPage(
  response,
  edgeSessionPromise,
  request,
  requestUrl,
  apiFetcher,
) {
  const prefetchState = { stream: null };
  const rewriter = new HTMLRewriter()
    .on("html", setBrandContext(OKOU_APP_METADATA.brandName))
    .on("title", {
      element(element) {
        element.setInnerContent(OKOU_APP_METADATA.documentTitle);
      },
    })
    .on(
      'meta[name="application-name"]',
      setMetaContent(OKOU_APP_METADATA.brandName),
    )
    .on(
      'meta[name="apple-mobile-web-app-title"]',
      setMetaContent(OKOU_APP_METADATA.brandName),
    )
    .on(
      'meta[name="description"]',
      setMetaContent(OKOU_APP_METADATA.description),
    )
    .on('meta[property="og:type"]', setMetaContent("website"))
    .on(
      'meta[property="og:site_name"]',
      setMetaContent(OKOU_APP_METADATA.brandName),
    )
    .on(
      'meta[property="og:title"]',
      setMetaContent(OKOU_APP_METADATA.openGraphTitle),
    )
    .on(
      'meta[property="og:description"]',
      setMetaContent(OKOU_APP_METADATA.description),
    )
    .on('meta[property="og:image"]', setMetaContent(ARTIFACT_OG_BRAND.imageUrl))
    .on(
      'meta[property="og:image:alt"]',
      setMetaContent(OKOU_APP_METADATA.openGraphTitle),
    )
    .on('meta[name="twitter:card"]', setMetaContent("summary_large_image"))
    .on('meta[name="twitter:site"]', setMetaContent("@okou_ai"))
    .on('meta[name="twitter:creator"]', setMetaContent("@okou_ai"))
    .on(
      'meta[name="twitter:title"]',
      setMetaContent(OKOU_APP_METADATA.openGraphTitle),
    )
    .on(
      'meta[name="twitter:description"]',
      setMetaContent(OKOU_APP_METADATA.twitterDescription),
    )
    .on(
      'meta[name="twitter:image"]',
      setMetaContent(ARTIFACT_OG_BRAND.imageUrl),
    )
    .on("head", {
      element(element) {
        element.append('<meta name="robots" content="noindex, nofollow" />', {
          html: true,
        });
        element.append(
          `<link rel="canonical" href="${OKOU_APP_METADATA.canonicalUrl}" />`,
          { html: true },
        );
        element.append(
          `<meta property="og:url" content="${OKOU_APP_METADATA.canonicalUrl}" />`,
          { html: true },
        );
      },
    });
  if (edgeSessionPromise !== null) {
    rewriter.on("body", {
      async element(element) {
        const edgeAuth = await edgeSessionPromise;
        if (edgeAuth === null) {
          return;
        }
        if (edgeAuth.orgId !== null) {
          prefetchState.stream = appApiPrefetchStream(
            request,
            requestUrl,
            apiFetcher,
          );
          element.append(APP_API_PREFETCH_MARKER, { html: true });
        }
        element.append(
          `<script type="application/json" id="okou-clerk-edge-session">${serializeJsonForScript(edgeAuth.session)}</script>`,
          { html: true },
        );
      },
    });
  }
  const rewrittenResponse = rewriter.transform(response);
  const responseWithPrefetch =
    edgeSessionPromise === null
      ? rewrittenResponse
      : appApiPrefetchResponse(rewrittenResponse, prefetchState);
  return noIndexResponse(
    responseWithPrefetch,
    edgeSessionPromise === null
      ? "public, max-age=0, must-revalidate"
      : "private, no-store",
  );
}

async function rewriteManifest(response) {
  const manifest = await response.json();
  manifest.name = OKOU_APP_METADATA.brandName;
  manifest.short_name = OKOU_APP_METADATA.brandName;
  manifest.description = OKOU_APP_METADATA.description;

  const headers = new Headers(response.headers);
  headers.delete("Content-Encoding");
  headers.delete("Content-Length");
  headers.delete("ETag");
  headers.set("Cache-Control", "public, max-age=3600, must-revalidate");
  headers.set("Content-Type", "application/manifest+json; charset=UTF-8");
  return new Response(JSON.stringify(manifest), {
    status: response.status,
    statusText: response.statusText,
    headers,
  });
}

function rewriteFound(response, title, canonicalUrl) {
  const sharedDescription = `A conversation shared from ${OKOU_APP_METADATA.brandName}`;
  const rewriter = new HTMLRewriter()
    .on("html", setBrandContext(OKOU_APP_METADATA.brandName))
    .on(
      'meta[name="application-name"]',
      setMetaContent(OKOU_APP_METADATA.brandName),
    )
    .on(
      'meta[name="apple-mobile-web-app-title"]',
      setMetaContent(OKOU_APP_METADATA.brandName),
    )
    .on("title", {
      element(element) {
        element.setInnerContent(`${title} | ${OKOU_APP_METADATA.brandName}`);
      },
    })
    .on('meta[name="description"]', setMetaContent(sharedDescription))
    .on('meta[property="og:type"]', setMetaContent("website"))
    .on(
      'meta[property="og:site_name"]',
      setMetaContent(OKOU_APP_METADATA.brandName),
    )
    .on('meta[property="og:title"]', setMetaContent(title))
    .on('meta[property="og:description"]', setMetaContent(sharedDescription))
    .on('meta[property="og:image"]', setMetaContent(ARTIFACT_OG_BRAND.imageUrl))
    .on('meta[property="og:image:alt"]', setMetaContent(title))
    .on('meta[name="twitter:title"]', setMetaContent(title))
    .on('meta[name="twitter:description"]', setMetaContent(sharedDescription))
    .on(
      'meta[name="twitter:image"]',
      setMetaContent(ARTIFACT_OG_BRAND.imageUrl),
    )
    .on("head", {
      element(element) {
        element.append('<meta name="robots" content="noindex, nofollow" />', {
          html: true,
        });
        element.append(`<meta property="og:url" content="${canonicalUrl}" />`, {
          html: true,
        });
      },
    });
  return rewriter.transform(response);
}

function rewriteNotFound(response) {
  const rewriter = new HTMLRewriter()
    .on("html", setBrandContext(OKOU_APP_METADATA.brandName))
    .on(
      'meta[name="application-name"]',
      setMetaContent(OKOU_APP_METADATA.brandName),
    )
    .on(
      'meta[name="apple-mobile-web-app-title"]',
      setMetaContent(OKOU_APP_METADATA.brandName),
    )
    .on("title", {
      element(element) {
        element.setInnerContent(
          `Shared conversation not found | ${OKOU_APP_METADATA.brandName}`,
        );
      },
    })
    .on('meta[property^="og:"]', removeElement())
    .on('meta[name^="twitter:"]', removeElement())
    .on("head", {
      element(element) {
        element.append('<meta name="robots" content="noindex, nofollow" />', {
          html: true,
        });
      },
    });
  return rewriter.transform(response);
}

function gatewayResponse(status) {
  return new Response(status === 503 ? "Service unavailable" : "Bad gateway", {
    status,
    headers: {
      "Cache-Control": "no-store",
      "Content-Type": "text/plain; charset=UTF-8",
      "X-Robots-Tag": "noindex, nofollow",
    },
  });
}

function embeddedShellAsset(pathname, embeddedShell) {
  switch (pathname) {
    case "/favicon.ico":
      return embeddedShell.favicon;
    case "/index.html":
      return embeddedShell.indexHtml;
    case "/sw.js":
      return embeddedShell.serviceWorker;
    case "/manifest.webmanifest":
      return embeddedShell.manifest;
    case "/robots.txt":
      return embeddedShell.robots;
    case "/icons/icon-192.png":
      return embeddedShell.icon192;
    case "/icons/icon-512.png":
      return embeddedShell.icon512;
    case "/icons/icon-512-maskable.png":
      return embeddedShell.icon512Maskable;
    case POSTHOG_CLIENT_METADATA_PATH:
      return POSTHOG_CLIENT_METADATA_BODY;
    default:
      return embeddedShell.indexHtml;
  }
}

function embeddedShellResponse(request, embeddedShell, env) {
  if (!embeddedShell) {
    return null;
  }
  if (request.method !== "GET" && request.method !== "HEAD") {
    return new Response("Method not allowed", {
      status: 405,
      headers: { Allow: "GET, HEAD" },
    });
  }

  const requestUrl = new URL(request.url);
  const exactContentType = EMBEDDED_SHELL_CONTENT_TYPES.get(
    requestUrl.pathname,
  );
  const pathname = exactContentType ? requestUrl.pathname : "/index.html";
  const sourceBody = embeddedShellAsset(pathname, embeddedShell);
  const body =
    pathname === "/index.html" && typeof sourceBody === "string"
      ? previewAppAssetHtml(sourceBody, requestUrl, env)
      : sourceBody;
  const isImage = exactContentType?.startsWith("image/") ?? false;
  if (
    (isImage && !(body instanceof ArrayBuffer)) ||
    (!isImage && typeof body !== "string")
  ) {
    return gatewayResponse(503);
  }
  return new Response(request.method === "HEAD" ? null : body, {
    headers: {
      "Content-Type":
        exactContentType ?? EMBEDDED_SHELL_CONTENT_TYPES.get("/index.html"),
    },
  });
}

function fetchShellAsset(request, embeddedShell, env) {
  const embeddedResponse = embeddedShellResponse(request, embeddedShell, env);
  return Promise.resolve(embeddedResponse ?? gatewayResponse(503));
}

function metaRequestOptions(requestUrl, origin) {
  const headers = new Headers({ Accept: "application/json" });
  const preview = matchesPreviewApi(requestUrl, origin);
  if (preview) {
    const bypass = requestUrl.searchParams.get(VERCEL_PROTECTION_BYPASS);
    if (bypass) {
      headers.set(VERCEL_PROTECTION_BYPASS, bypass);
    }
  }
  return { headers, redirect: preview ? "manual" : "follow" };
}

function appAssetRequestHeaders(request) {
  const headers = new Headers();
  for (const name of APP_ASSET_REQUEST_HEADER_NAMES) {
    const value = request.headers.get(name);
    if (value !== null) {
      headers.set(name, value);
    }
  }
  return headers;
}

async function proxyAppAsset(request, requestUrl, env) {
  if (!env.STATIC_ASSETS_BUCKET) {
    const staticUrl = new URL(
      `${requestUrl.pathname}${requestUrl.search}`,
      OKOU_APP_METADATA.staticAssetsOrigin,
    );
    return fetch(
      new Request(staticUrl, {
        headers: appAssetRequestHeaders(request),
        method: request.method,
      }),
    );
  }

  const key = requestUrl.pathname.replace(/^\//u, "");
  const requestHeaders = appAssetRequestHeaders(request);
  const object = await env.STATIC_ASSETS_BUCKET.get(key, {
    onlyIf: requestHeaders,
    range: requestHeaders,
  });
  if (!object) {
    return new Response("Not found", {
      status: 404,
      headers: { "Cache-Control": "public, max-age=60" },
    });
  }

  const headers = new Headers();
  object.writeHttpMetadata(headers);
  headers.set("Accept-Ranges", "bytes");
  headers.set("Cache-Control", "public, max-age=31536000, immutable");
  headers.set("ETag", object.httpEtag);
  if (!object.body) {
    return new Response(null, { headers, status: 304 });
  }

  let status = 200;
  if (object.range && "offset" in object.range) {
    const offset = object.range.offset;
    const length = object.range.length;
    headers.set(
      "Content-Range",
      `bytes ${offset}-${offset + length - 1}/${object.size}`,
    );
    headers.set("Content-Length", String(length));
    status = 206;
  } else {
    headers.set("Content-Length", String(object.size));
  }
  return new Response(request.method === "HEAD" ? null : object.body, {
    headers,
    status,
  });
}

function hasPrefillContinuation(url) {
  if (url.pathname === "/onboarding") return url.searchParams.has("prefill");
  if (!/^\/sign-(?:in|up)(?:\/|$)/u.test(url.pathname)) return false;
  const redirect = url.searchParams.get("redirect_url");
  if (!redirect || !URL.canParse(redirect)) return false;
  const target = new URL(redirect);
  return (
    target.pathname === "/onboarding" && target.searchParams.has("prefill")
  );
}

function withAppHeaders(response, requestUrl) {
  const headers = new Headers(response.headers);
  for (const [name, value] of Object.entries(SECURITY_HEADERS)) {
    headers.set(name, value);
  }
  if (
    (response.status === 404 && !validActionDocument(requestUrl)) ||
    requestUrl.pathname.startsWith("/actions/") ||
    hasPrefillContinuation(requestUrl) ||
    /^\/connectors\/(?:[^/]+\/callback|oauth\/return)\/?$/iu.test(
      requestUrl.pathname,
    ) ||
    requestUrl.pathname === "/integrations/lark/callback" ||
    isDomainConnectReturn(requestUrl) ||
    requestUrl.pathname === "/native/connector-authorization"
  ) {
    headers.set("Cache-Control", "no-store");
    headers.set("CDN-Cache-Control", "no-store");
    headers.set("Cloudflare-CDN-Cache-Control", "no-store");
    headers.set("Referrer-Policy", "no-referrer");
    headers.set("X-Robots-Tag", "noindex, nofollow");
  } else if (
    requestUrl.pathname === POSTHOG_CLIENT_METADATA_PATH &&
    response.ok
  ) {
    headers.set("Cache-Control", "public, max-age=300");
  } else if (requestUrl.pathname === "/sw.js") {
    headers.set("Cache-Control", "public, max-age=0, must-revalidate");
    headers.set("Service-Worker-Allowed", "/");
  } else if (requestUrl.pathname === "/robots.txt") {
    headers.set("Cache-Control", "public, max-age=3600, must-revalidate");
  } else if (
    requestUrl.pathname === "/favicon.ico" ||
    requestUrl.pathname.startsWith("/icons/")
  ) {
    headers.set("Cache-Control", "public, max-age=3600, must-revalidate");
  }
  return new Response(response.body, {
    headers,
    status: response.status,
    statusText: response.statusText,
  });
}

async function artifactPageResponse(
  request,
  requestUrl,
  embeddedShell,
  apiFetcher,
  env,
) {
  const reference =
    /^\/artifacts\/((?:[a-f0-9]{32}|[a-z0-9]{10})(?:\.[a-z0-9]{1,12})?)$/u.exec(
      requestUrl.pathname,
    )?.[1] ??
    /^\/share\/artifacts\/([a-f0-9-]{36})$/u
      .exec(requestUrl.pathname)?.[1]
      ?.replaceAll("-", "");
  if (!reference) return null;
  const origin = apiOrigin(requestUrl);
  const url = new URL("/api/artifact-og/metadata", origin);
  url.search = new globalThis.URLSearchParams({
    kind: "reference",
    id: reference,
  }).toString();
  let metadata;
  try {
    // OG always represents anonymous visibility, regardless of the visitor's session.
    const result = await apiFetcher(url, {
      ...metaRequestOptions(requestUrl, origin),
      cache: "no-store",
      signal: globalThis.AbortSignal.any([
        request.signal,
        globalThis.AbortSignal.timeout(3000),
      ]),
    });
    if (!result.ok) {
      globalThis.console.error(
        "Artifact OG metadata unavailable",
        result.status,
      );
      return null;
    }
    const parsed = artifactOgMetadataSchema.parse(await result.json());
    if (!parsed.available) return null;
    metadata = {
      ...parsed,
      url: new URL(requestUrl.pathname, requestUrl.origin).href,
    };
  } catch (error) {
    if (request.signal.aborted) throw error;
    globalThis.console.error("Artifact OG metadata unavailable", error);
    return null;
  }
  const shell = await fetchShellAsset(
    new Request(new URL("/index.html", requestUrl)),
    embeddedShell,
    env,
  );
  if (!shell.ok) return shell;
  const html = previewAppAssetHtml(await shell.text(), requestUrl, env);
  return htmlResponse(
    artifactOgHtml(html, metadata, "replace-all"),
    shell,
    200,
    "private, no-store",
  );
}

async function copperCallbackForm(request) {
  if (!request.body) {
    return new globalThis.URLSearchParams();
  }
  const reader = request.body.getReader();
  const decoder = new globalThis.TextDecoder();
  let cancellation;
  const cancelReader = () => {
    cancellation ??= reader.cancel();
    return cancellation;
  };
  const cancelOnAbort = () => {
    // Observe early rejection; this same cancellation is awaited in finally.
    void cancelReader().catch(() => {});
  };
  request.signal.addEventListener("abort", cancelOnAbort, { once: true });
  let body = "";
  let byteLength = 0;
  try {
    while (true) {
      request.signal.throwIfAborted();
      const chunk = await reader.read();
      request.signal.throwIfAborted();
      if (chunk.done) {
        break;
      }
      byteLength += chunk.value.byteLength;
      if (byteLength > COPPER_CALLBACK_MAX_BODY_BYTES) {
        return null;
      }
      body += decoder.decode(chunk.value, { stream: true });
    }
    return new globalThis.URLSearchParams(body + decoder.decode());
  } finally {
    request.signal.removeEventListener("abort", cancelOnAbort);
    try {
      await cancelReader();
    } finally {
      reader.releaseLock();
    }
  }
}

async function copperPostCallbackResponse(request, requestUrl) {
  const contentType = request.headers
    .get("Content-Type")
    ?.split(";")[0]
    ?.trim()
    .toLowerCase();
  if (contentType !== "application/x-www-form-urlencoded") {
    return new Response("Unsupported OAuth callback content type", {
      status: 415,
    });
  }
  let form;
  try {
    form = await copperCallbackForm(request);
  } catch {
    // An unreadable or cancelled provider body cannot resume authorization.
    return new Response("Invalid OAuth callback", { status: 400 });
  }
  if (form === null) {
    return new Response("OAuth callback body too large", { status: 413 });
  }
  if (
    COPPER_CALLBACK_FIELDS.some((field) => {
      return (
        form.getAll(field).length > 1 || requestUrl.searchParams.has(field)
      );
    }) ||
    requestUrl.searchParams.getAll(VERCEL_PROTECTION_BYPASS).length > 1 ||
    form.has(VERCEL_PROTECTION_BYPASS) ||
    !form.get("state") ||
    Boolean(form.get("code")) === Boolean(form.get("error"))
  ) {
    return new Response("Invalid OAuth callback", { status: 400 });
  }

  // Copper posts the grant. Resume the existing App GET callback; the API still
  // owns state validation, token exchange, and the original registered redirect URI.
  const target = new URL(COPPER_CALLBACK_PATH, requestUrl.origin);
  for (const field of COPPER_CALLBACK_FIELDS) {
    const value = form.get(field);
    if (value !== null) {
      target.searchParams.set(field, value);
    }
  }
  const bypass = requestUrl.searchParams.get(VERCEL_PROTECTION_BYPASS);
  if (bypass !== null) {
    target.searchParams.set(VERCEL_PROTECTION_BYPASS, bypass);
  }
  return new Response(null, {
    status: 303,
    headers: { Location: target.toString() },
  });
}

function domainConnectReturnResponse(method) {
  if (method !== "GET" && method !== "HEAD") {
    return new Response(null, { status: 405, headers: { Allow: "GET, HEAD" } });
  }
  const html = `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>Return to domain setup</title>
  <script>window.close();</script>
</head>
<body><main><p>Close this tab to continue in the Custom domain panel in Okou.</p></main></body>
</html>`;
  return new Response(method === "HEAD" ? null : html, {
    headers: {
      "Content-Type": "text/html; charset=UTF-8",
      "Content-Security-Policy":
        "default-src 'none'; script-src 'sha256-Wn5wULmWNAS84lRO4JMQ9jE/kYWz1ADWjWy4z2jjosA='; base-uri 'none'; frame-ancestors 'none'",
    },
  });
}

async function handleRequest(
  request,
  env,
  requestUrl,
  embeddedShell,
  clerkClientFactory,
  apiFetcher,
) {
  const nativeResponse = nativeConnectorAuthorizationResponse(
    request,
    requestUrl,
    apiOrigin,
  );
  if (nativeResponse) return nativeResponse;
  if (
    request.method === "GET" &&
    (requestUrl.pathname.startsWith("/artifacts/") ||
      requestUrl.pathname.startsWith("/share/artifacts/"))
  ) {
    const artifactResponse = await artifactPageResponse(
      request,
      requestUrl,
      embeddedShell,
      apiFetcher,
      env,
    );
    if (artifactResponse) return artifactResponse;
  }
  if (
    (request.method === "GET" || request.method === "HEAD") &&
    requestUrl.pathname.startsWith(APP_ASSET_PATH_PREFIX)
  ) {
    return proxyAppAsset(request, requestUrl, env);
  }
  const match = SHARED_THREAD_PATH.exec(requestUrl.pathname);
  if (match && request.method === "GET") {
    let assetResponse;
    let indexHtml;
    let origin;
    try {
      const indexRequestUrl = new URL("/index.html", requestUrl);
      assetResponse = await fetchShellAsset(
        new Request(indexRequestUrl),
        embeddedShell,
        env,
      );
      if (!assetResponse.ok) {
        return gatewayResponse(503);
      }
      indexHtml = await assetResponse.text();
      origin = apiOrigin(requestUrl);
    } catch {
      return gatewayResponse(503);
    }
    const metaUrl = `${origin}/api/shared-threads/${match[1]}/meta`;
    let metaResponse;
    try {
      metaResponse = await fetch(metaUrl, {
        ...metaRequestOptions(requestUrl, origin),
        cf: { cacheEverything: true },
      });
    } catch {
      return gatewayResponse(503);
    }

    if (metaResponse.status === 404) {
      return rewriteNotFound(
        htmlResponse(
          indexHtml,
          assetResponse,
          404,
          "public, max-age=60, s-maxage=60",
        ),
      );
    }
    if (!metaResponse.ok) {
      return gatewayResponse(metaResponse.status === 503 ? 503 : 502);
    }
    let metadata;
    try {
      metadata = await metaResponse.json();
    } catch {
      return gatewayResponse(502);
    }
    if (typeof metadata.title !== "string" || metadata.title.length === 0) {
      return gatewayResponse(502);
    }
    const canonicalUrl = new URL(
      requestUrl.pathname,
      OKOU_APP_METADATA.canonicalUrl,
    ).toString();
    return rewriteFound(
      htmlResponse(
        indexHtml,
        assetResponse,
        200,
        "public, max-age=0, must-revalidate",
      ),
      metadata.title,
      canonicalUrl,
    );
  }

  const assetResponse = await fetchShellAsset(request, embeddedShell, env);
  if (request.method !== "GET") {
    return assetResponse;
  }

  if (requestUrl.pathname === "/manifest.webmanifest") {
    return rewriteManifest(assetResponse);
  }
  if (
    !assetResponse.headers
      .get("Content-Type")
      ?.toLowerCase()
      .startsWith("text/html")
  ) {
    return assetResponse;
  }
  const authorizedParty = clerkEdgeSessionAuthorizedParty(requestUrl, env);
  const edgeSessionPromise = authorizedParty
    ? clerkEdgeSession(request, env, authorizedParty, clerkClientFactory)
    : null;
  return rewriteAppPage(
    assetResponse,
    edgeSessionPromise,
    request,
    requestUrl,
    apiFetcher,
  );
}

const SHARED_PAGE_KEYS = new Map([
  [
    "connectors",
    [
      "scope",
      "keywords",
      "category",
      "terminal",
      "desktop",
      "localAgent",
      "remoteDevice",
      "remoteResource",
    ],
  ],
  ["slack", ["w", "u", "c", "t", "prompt"]],
  ["discord", ["discord", "discord_error", "guild_id"]],
  ["telegram", ["bot", "tgUser", "ts", "sig", "tgUserName", "tgDisplayName"]],
  ["github", ["installation", "ghUser", "ghLogin", "ts", "sig"]],
  ["teams", ["tenantId", "teamsUserId", "teamsAadObjectId", "teamId"]],
  ["agentphone", ["handle", "agent", "ts", "sig", "channel"]],
  ["wechat", ["token"]],
  ["feishu", ["connect", "installationId", "openId", "chatId", "ts", "sig"]],
  ["lark", ["connect", "installationId", "openId", "chatId", "ts", "sig"]],
]);

// Check document routes before auth redirects and the SPA fallback. Keep
// provider returns, encrypted browser input and ordinary settings available.
function ordinaryChatForm(url) {
  const id =
    /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/iu;
  const payload = url.searchParams.get("payload");
  if (
    url.href.length > 8192 ||
    !id.test(url.pathname.slice("/elicitation/".length)) ||
    url.searchParams.size !== 2 ||
    !id.test(url.searchParams.get("threadId") ?? "") ||
    !payload ||
    !/^[A-Za-z0-9_-]+$/u.test(payload)
  )
    return false;
  try {
    const form = JSON.parse(
      globalThis.atob(payload.replaceAll("-", "+").replaceAll("_", "/")),
    );
    const fields = form?.requestedSchema?.properties;
    const workspace =
      /^(?:gmail|google-(?:gmail-mcp|workspace|drive|workspace-(?:drive|slides|docs|sheets)-mcp|calendar|contacts|docs|sheets|forms|meet|slides|tasks|chat|people))$/u;
    return (
      form?.v === 1 &&
      typeof form.message === "string" &&
      form.message.trim().length > 0 &&
      form.requestedSchema?.type === "object" &&
      Object.keys(form).every((key) => {
        return ["v", "title", "source", "message", "requestedSchema"].includes(
          key,
        );
      }) &&
      !Array.isArray(fields) &&
      fields &&
      typeof fields === "object" &&
      Object.keys(fields).length > 0 &&
      !(
        workspace.test(form.source) &&
        ("decision" in fields || "approval_choice" in fields)
      )
    );
  } catch {
    return false;
  }
}

function validActionDocument(url) {
  const path = url.pathname;
  if (path === "/actions" || path === "/elicitation") return false;
  if (path.startsWith("/elicitation/")) return ordinaryChatForm(url);
  if (path.startsWith("/actions/")) {
    return (
      !url.search &&
      !url.hash &&
      /^\/actions\/[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/u.test(
        path,
      )
    );
  }
  if (
    /^\/(?:mail|remote|subscriptions|computer-use\/(?:shell\/)?authorize)\//u.test(
      path,
    )
  )
    return false;
  if (path.startsWith("/browser/"))
    return /^\/browser\/actions\/[^/]+$/u.test(path);
  if (path.startsWith("/banking/"))
    return /^\/banking\/connect\/return(?:\/[^/]+)?$/u.test(path);
  if (path.startsWith("/connectors/") && path !== "/connectors/") {
    return /^\/connectors\/(?:oauth\/return|[^/]+\/(?:callback(?:\/[^/]+)?|metadata\.json|redirecting))$/u.test(
      path,
    );
  }
  if (
    /^\/connectors\/?$/u.test(path) ||
    /^\/(?:github|telegram)\/connect\/?$/u.test(path) ||
    /^\/chats\/[^/]+\/?$/u.test(path) ||
    /^\/settings\/(?:slack|telegram|discord|lark|wechat|whatsapp|feishu|teams|email|agentphone|github)\/?$/u.test(
      path,
    )
  ) {
    // Only the provider that owns a shared page may supply its linking
    // parameters. The provider still checks signatures and account identity.
    const channel =
      path.split("/")[1] === "settings"
        ? path.split("/")[2]
        : path.split("/")[1];
    const keys = SHARED_PAGE_KEYS.get(channel);
    return Array.from(url.searchParams.keys()).every((key) => {
      if (url.searchParams.getAll(key).length !== 1) return false;
      return (
        keys?.includes(key) ||
        /^(?:pnl_|utm_|__clerk)/u.test(key) ||
        [
          "settings",
          "billingView",
          "runId",
          "eventId",
          "messageId",
          "focus",
          "highlight",
          "tab",
          "code",
          "state",
          "error",
          "error_description",
          "status",
          "connected",
          "installation_id",
          "setup_action",
          "orgId",
          "org",
          "ref",
          "source",
          "suggestion",
          "x-vercel-protection-bypass",
        ].includes(key)
      );
    });
  }
  return true;
}

export function createWorker(
  embeddedShell,
  clerkClientFactory = createClerkClient,
  apiFetcher = fetch,
) {
  return {
    async fetch(request, env) {
      const requestUrl = new URL(request.url);
      if (
        (request.method === "GET" || request.method === "HEAD") &&
        !validActionDocument(requestUrl)
      ) {
        return withAppHeaders(
          new Response(null, {
            status: 404,
            headers: { "Cache-Control": "no-store" },
          }),
          requestUrl,
        );
      }
      if (isDomainConnectReturn(requestUrl)) {
        return withAppHeaders(
          domainConnectReturnResponse(request.method),
          requestUrl,
        );
      }
      const response =
        request.method === "POST" &&
        requestUrl.pathname === COPPER_CALLBACK_PATH
          ? await copperPostCallbackResponse(request, requestUrl)
          : await handleRequest(
              request,
              env,
              requestUrl,
              embeddedShell,
              clerkClientFactory,
              apiFetcher,
            );
      const result = withAppHeaders(response, requestUrl);
      if (
        requestUrl.pathname.startsWith("/artifacts/") ||
        requestUrl.pathname.startsWith("/share/artifacts/") ||
        requestUrl.pathname === HOSTED_SITE_ACCESS_PATH
      ) {
        const headers = new Headers(result.headers);
        headers.set("Cache-Control", "private, no-store");
        headers.set("CDN-Cache-Control", "no-store");
        headers.set("Cloudflare-CDN-Cache-Control", "no-store");
        headers.set("Referrer-Policy", "no-referrer");
        return new Response(result.body, { status: result.status, headers });
      }
      return result;
    },
  };
}
