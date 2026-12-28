import { createElement } from "react";
import { renderToReadableStream } from "react-dom/server.edge";
import { escapeUTF8 } from "entities/escape";
import type { infer as zInfer } from "zod";
import type { hostedSitePresentationSchema } from "@okouai/api-contracts/contracts/hosted-site-access";
import { artifactHomePath } from "@okouai/core/artifact-referral";
import {
  hostedSiteBannerCsp,
  injectHostedSiteBanner,
} from "@okouai/core/hosted-site-banner";
import {
  ArtifactBanner,
  HostedSiteBannerActions,
} from "@okouai/ui/components/ui/artifact-banner";
import assets from "./site-banner-assets.json";

type Presentation = zInfer<typeof hostedSitePresentationSchema>;

/** Fetch destination is a presentation hint only; it never establishes access. */
export function standaloneSiteDocument(request: Request) {
  const destination = request.headers.get("Sec-Fetch-Dest");
  return (
    request.method === "GET" &&
    (destination === "document" ||
      (!destination &&
        request.headers.get("Accept")?.includes("text/html") === true))
  );
}

// Only frame a confirmed top-level navigation. Without Fetch Metadata the
// iframe request would also look standalone and could recursively wrap itself.
export function usesSiteViewport(
  request: Request,
  presentation: Presentation | undefined,
) {
  return (
    presentation?.showBanner &&
    request.headers.get("Sec-Fetch-Dest") === "document"
  );
}

/** The favorite action names its Site; the API checks it against the session. */
function favoriteSiteAttribute(presentation: Presentation, siteId: string) {
  return presentation.favorite ? ` data-site-id="${escapeUTF8(siteId)}"` : "";
}

export async function withSiteBanner(
  request: Request,
  response: Response,
  presentation: Presentation | undefined,
  authUrl: string | undefined,
  siteId: string,
): Promise<Response> {
  if (
    !presentation?.showBanner ||
    !standaloneSiteDocument(request) ||
    response.status !== 200 ||
    !response.headers
      .get("Content-Type")
      ?.toLowerCase()
      .startsWith("text/html") ||
    response.headers
      .get("Content-Disposition")
      ?.toLowerCase()
      .startsWith("attachment")
  )
    return response;
  const encoding = response.headers.get("Content-Encoding")?.toLowerCase();
  // A presentation feature must leave other document encodings intact.
  if (encoding && !["identity", "gzip", "deflate"].includes(encoding))
    return response;
  if (!authUrl) throw new Error("Site banner App origin is not configured");
  const home = new URL(artifactHomePath("hosted_logo"), authUrl);
  if (home.protocol !== "https:" || home.origin === new URL(request.url).origin)
    throw new Error("Invalid Site banner App origin");
  const continueUrl = new URL(artifactHomePath("hosted_continue"), home);
  continueUrl.searchParams.set(
    "prompt",
    `Help me work with this artifact: ${presentation.siteUrl}`,
  );
  const nonce = btoa(
    String.fromCharCode(...crypto.getRandomValues(new Uint8Array(24))),
  );
  const markup = await renderToReadableStream(
    createElement(ArtifactBanner, {
      title: presentation.title,
      titleAs: "p",
      subtitle: "Website",
      homeUrl: home.href,
      brandName: "Okou",
      brandMark: createElement("img", {
        src: "https://static.okou.io/public/okou-logo-wordmark-dark-8ac16c9eb76d.svg",
        width: 60,
        height: 16,
        alt: "Okou",
        referrerPolicy: "no-referrer",
        className: "block h-auto",
      }),
      children: createElement(HostedSiteBannerActions, {
        continueUrl: continueUrl.href,
        downloadAllowed: presentation.downloadAllowed,
        favorite: presentation.favorite,
      }),
    }),
    { signal: request.signal },
  );
  const chrome = await new Response(markup).text();
  const siteUrl = escapeUTF8(presentation.siteUrl);
  const favoriteSite = favoriteSiteAttribute(presentation, siteId);
  const script = `<script nonce="${nonce}">${assets.script}</script>`;
  const banner = `<div id="okou-site-banner" data-site-url="${siteUrl}"${favoriteSite} data-theme="light"><template shadowrootmode="open"><style nonce="${nonce}">${assets.css}:host([data-expanded]) header{visibility:hidden}</style>${chrome}</template></div>`;
  const siteOrigin = new URL(request.url).origin;
  let html: string;
  if (usesSiteViewport(request, presentation)) {
    await response.body?.cancel();
    const title = escapeUTF8(presentation.title);
    html = `<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>${title}</title>
<style nonce="${nonce}">
body{margin:0;height:100dvh;display:flex;flex-direction:column}
#okou-site-banner{flex:none;font:14px/1.5 system-ui,sans-serif}
#okou-site-banner[data-expanded]{position:fixed;inset:0 0 auto;height:0;z-index:2147483646}
iframe{flex:1;min-height:0;width:100%;border:0}
</style></head>
<body>${banner}<iframe id="okou-site-content" title="${title}" allowfullscreen></iframe>${script}</body></html>`;
  } else {
    const inline = `<style nonce="${nonce}">#okou-site-banner{all:initial;position:fixed;inset:0 0 auto;z-index:2147483646;display:block;height:56px;font:14px/1.5 system-ui,sans-serif}#okou-site-banner-space{all:initial;display:block;height:56px}#okou-site-banner[data-expanded],#okou-site-banner-space:has(+ #okou-site-banner[data-expanded]){height:0}</style><div id="okou-site-banner-space" aria-hidden="true"></div>${banner}${script}`;
    const original = await readSiteHtml(response, encoding);
    html = injectHostedSiteBanner(original, inline, nonce, siteOrigin);
  }
  const headers = new Headers(response.headers);
  for (const key of ["Content-Length", "ETag", "Content-Encoding"])
    headers.delete(key);
  const csp = headers.get("Content-Security-Policy");
  if (csp)
    headers.set(
      "Content-Security-Policy",
      hostedSiteBannerCsp(csp, nonce, siteOrigin),
    );
  headers.set("Cache-Control", "private, no-store");
  headers.set("CDN-Cache-Control", "no-store");
  headers.set("Cloudflare-CDN-Cache-Control", "no-store");
  return new Response(html, { status: response.status, headers });
}

async function readSiteHtml(response: Response, encoding: string | undefined) {
  let body = response.body;
  if (body && (encoding === "gzip" || encoding === "deflate")) {
    body = body.pipeThrough(new DecompressionStream(encoding));
  }
  return new Response(body).text();
}
