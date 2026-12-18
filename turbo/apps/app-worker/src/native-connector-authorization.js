const NATIVE_AUTHORIZATION_PATH = "/native/connector-authorization";
const APP_ID = "C5UWSXYB67.ai.okou.ios";
const ANDROID_PACKAGE_NAME = "ai.okou.android";
const ANDROID_RELEASE_SHA256 =
  "FA:3D:67:27:D9:03:07:2B:35:2F:CA:62:1F:BC:4F:21:8B:20:4A:DC:6E:F7:DE:D2:A1:5F:23:B1:2C:31:C9:F1";
const NATIVE_HTTPS_RETURN_HOSTS = new Set([
  "app.okou.ai",
  "staging-app.omby.ai",
]);
const ANDROID_HTTPS_STATE_PREFIX = "android-https-v1:";
const CONNECTOR_CALLBACK_PATH =
  /^\/connectors\/([a-z0-9][a-z0-9-]{0,63})\/callback$/iu;
const NON_CONNECTOR_CALLBACK_SLUGS = new Set(["automatic", "feishu", "link"]);
const ASSOCIATION = JSON.stringify({
  applinks: {
    details: [
      {
        appIDs: [APP_ID],
        components: [
          { "/": NATIVE_AUTHORIZATION_PATH },
          {
            "/": "/connectors/tiktok/callback",
            "?": { state: "ios-https-v1:app-tiktok:*" },
          },
        ],
      },
    ],
  },
  webcredentials: { apps: [APP_ID] },
});
// Android restricts App Links strictly to /native/connector-authorization in
// AndroidManifest.xml, keeping all other app.okou.ai routes in the browser.
const ASSET_LINKS = JSON.stringify([
  {
    relation: [
      "delegate_permission/common.handle_all_urls",
      "delegate_permission/common.get_login_creds",
    ],
    target: {
      namespace: "android_app",
      package_name: ANDROID_PACKAGE_NAME,
      sha256_cert_fingerprints: [ANDROID_RELEASE_SHA256],
    },
  },
]);
const ATTEMPT_ID =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/iu;
const NATIVE_PLATFORMS = new Set(["ios", "android"]);

export function androidConnectorCallbackApiPath(url) {
  if (
    url.protocol !== "https:" ||
    url.port !== "" ||
    !NATIVE_HTTPS_RETURN_HOSTS.has(url.hostname)
  ) {
    return null;
  }
  const match = CONNECTOR_CALLBACK_PATH.exec(url.pathname);
  if (!match) {
    return null;
  }
  const slug = match[1].toLowerCase();
  if (
    NON_CONNECTOR_CALLBACK_SLUGS.has(slug) ||
    url.searchParams.has("integration") ||
    url.searchParams.has("responseMode")
  ) {
    return null;
  }
  const states = url.searchParams.getAll("state");
  if (
    states.length !== 1 ||
    !states[0].startsWith(ANDROID_HTTPS_STATE_PREFIX) ||
    states[0].length <= ANDROID_HTTPS_STATE_PREFIX.length
  ) {
    return null;
  }
  return slug === "custom"
    ? "/api/custom-connectors/oauth2/callback"
    : `/api/connectors/${slug}/callback`;
}

function androidConnectorCallbackRedirectResponse(
  request,
  url,
  resolveApiOrigin,
) {
  if (request.method !== "GET") {
    return null;
  }
  const apiPath = androidConnectorCallbackApiPath(url);
  if (apiPath === null) {
    return null;
  }
  // Forward Android Web-origin connector OAuth callbacks straight to the
  // API so the browser completes the grant in a single HTTP redirect chain
  // and lands on the verified App Link without booting the SPA.
  const target = new globalThis.URL(apiPath, resolveApiOrigin(url));
  target.search = url.search;
  return new globalThis.Response(null, {
    status: 307,
    headers: {
      Location: target.toString(),
      "Cache-Control": "no-store",
      "CDN-Cache-Control": "no-store",
      "Cloudflare-CDN-Cache-Control": "no-store",
      "Referrer-Policy": "no-referrer",
      "X-Robots-Tag": "noindex, nofollow",
    },
  });
}

export function nativeConnectorAuthorizationResponse(
  request,
  url,
  resolveApiOrigin,
) {
  const androidCallbackRedirect = androidConnectorCallbackRedirectResponse(
    request,
    url,
    resolveApiOrigin,
  );
  if (androidCallbackRedirect) {
    return androidCallbackRedirect;
  }
  const association =
    url.pathname === "/.well-known/apple-app-site-association";
  const assetLinks = url.pathname === "/.well-known/assetlinks.json";
  if (
    !association &&
    !assetLinks &&
    url.pathname !== NATIVE_AUTHORIZATION_PATH
  ) {
    return null;
  }
  if (request.method !== "GET" && request.method !== "HEAD") {
    return new globalThis.Response(null, {
      status: 405,
      headers: { Allow: "GET, HEAD" },
    });
  }
  if (association || assetLinks) {
    const body = association ? ASSOCIATION : ASSET_LINKS;
    return new globalThis.Response(request.method === "HEAD" ? null : body, {
      headers: {
        "Content-Type": "application/json",
        "Cache-Control": "public, max-age=3600",
      },
    });
  }

  const attemptIds = url.searchParams.getAll("attemptId");
  const platforms = url.searchParams.getAll("platform");
  const attemptId = attemptIds.length === 1 ? attemptIds[0] : null;
  const platform =
    platforms.length === 0
      ? "ios"
      : platforms.length === 1
        ? platforms[0]
        : null;
  const expectedParams = 1 + platforms.length;
  if (
    !attemptId ||
    !ATTEMPT_ID.test(attemptId) ||
    !platform ||
    !NATIVE_PLATFORMS.has(platform) ||
    [...url.searchParams].length !== expectedParams
  ) {
    return new globalThis.Response("Invalid authorization return", {
      status: 400,
    });
  }
  // The authentication session normally intercepts this HTTPS URL. A manual
  // recovery link handles browsers that keep Universal Links / App Links on the
  // website. Neither the URL nor this page establishes that the attempt succeeded.
  const html = `<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>Return to Okou</title></head>
<body><main><h1>Continue in Okou</h1><p>Return to the app to check your connection.</p><a href="ai.okou.${platform}://connector-authorization/${attemptId.toLowerCase()}">Return to Okou</a></main></body></html>`;
  return new globalThis.Response(request.method === "HEAD" ? null : html, {
    headers: {
      "Content-Type": "text/html; charset=UTF-8",
      "Cache-Control": "private, no-store",
      "CDN-Cache-Control": "no-store",
      "Cloudflare-CDN-Cache-Control": "no-store",
      "Referrer-Policy": "no-referrer",
      "X-Robots-Tag": "noindex, nofollow",
      "Content-Security-Policy":
        "default-src 'none'; frame-ancestors 'none'; base-uri 'none'",
    },
  });
}
