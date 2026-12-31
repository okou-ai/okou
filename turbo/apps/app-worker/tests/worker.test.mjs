import { URLSearchParams } from "node:url";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFile } from "node:fs/promises";

import * as workerModule from "../src/worker.js";
import {
  previewBuildSha,
  withPreviewBuildIdentity,
} from "../src/preview-response.js";

function faviconEntries(favicon) {
  assert.equal(favicon.readUInt16LE(0), 0);
  assert.equal(favicon.readUInt16LE(2), 1);
  const count = favicon.readUInt16LE(4);
  const entries = [];
  for (let index = 0; index < count; index += 1) {
    const entryOffset = 6 + index * 16;
    const dataLength = favicon.readUInt32LE(entryOffset + 8);
    const dataOffset = favicon.readUInt32LE(entryOffset + 12);
    assert.ok(dataOffset >= 6 + count * 16);
    assert.ok(dataOffset + dataLength <= favicon.length);
    assert.equal(
      favicon.subarray(dataOffset, dataOffset + 8).toString("hex"),
      "89504e470d0a1a0a",
    );
    entries.push({
      bitDepth: favicon.readUInt16LE(entryOffset + 6),
      height: favicon[entryOffset + 1] || 256,
      width: favicon[entryOffset] || 256,
    });
  }
  return entries;
}

function parseAttributes(tag) {
  const attributes = new Map();
  const pattern = /([A-Za-z_:][A-Za-z0-9:._-]*)\s*=\s*(["'])(.*?)\2/gu;
  for (const match of tag.matchAll(pattern)) {
    const name = match[1];
    const value = match[3];
    if (name !== undefined && value !== undefined) {
      attributes.set(name, value);
    }
  }
  return attributes;
}

function serializeAttributes(attributes) {
  return [...attributes]
    .map(([name, value]) => {
      return ` ${name}="${value}"`;
    })
    .join("");
}

function matchesSelector(tagName, attributes, selector) {
  if (selector === tagName) {
    return true;
  }
  const match = /^(meta|link)\[(name|property|rel)(\^?=)"([^"]+)"\]$/u.exec(
    selector,
  );
  if (!match || match[1] !== tagName) {
    return false;
  }
  const attributeName = match[2];
  const operator = match[3];
  const expectedValue = match[4];
  const actualValue = attributes.get(attributeName);
  if (actualValue === undefined) {
    return false;
  }
  return operator === "^="
    ? actualValue.startsWith(expectedValue)
    : actualValue === expectedValue;
}

async function applyHandler({ attributes, handler, innerContent = "" }) {
  const state = {
    appendedContent: "",
    attributes,
    innerContent,
    mutated: false,
    prependedContent: "",
    removed: false,
  };
  await handler.element({
    append(content) {
      state.mutated = true;
      state.appendedContent += content;
    },
    getAttribute(name) {
      return state.attributes.get(name) ?? null;
    },
    remove() {
      state.mutated = true;
      state.removed = true;
    },
    prepend(content) {
      state.mutated = true;
      state.prependedContent = `${content}${state.prependedContent}`;
    },
    setAttribute(name, value) {
      state.mutated = true;
      state.attributes.set(name, value);
    },
    setInnerContent(content) {
      state.mutated = true;
      state.innerContent = content;
    },
  });
  return state;
}

async function rewritePairedTag(html, tagName, handler) {
  const pattern =
    tagName === "html"
      ? /<html([^>]*)>([\s\S]*?)<\/html>/iu
      : tagName === "head"
        ? /<head([^>]*)>([\s\S]*?)<\/head>/iu
        : tagName === "body"
          ? /<body([^>]*)>([\s\S]*?)<\/body>/iu
          : /<title([^>]*)>([\s\S]*?)<\/title>/iu;
  const match = pattern.exec(html);
  if (!match || match.index === undefined) {
    return html;
  }
  const attributeSource = match[1] ?? "";
  const innerContent = match[2] ?? "";
  const state = await applyHandler({
    attributes: parseAttributes(attributeSource),
    handler,
    innerContent,
  });
  if (!state.mutated) {
    return html;
  }
  const replacement = state.removed
    ? ""
    : `<${tagName}${serializeAttributes(state.attributes)}>${state.prependedContent}${state.innerContent}${state.appendedContent}</${tagName}>`;
  return `${html.slice(0, match.index)}${replacement}${html.slice(match.index + match[0].length)}`;
}

async function rewriteVoidTag(html, tagName, selector, handler) {
  const pattern =
    tagName === "meta"
      ? /<meta\b[^>]*>/giu
      : tagName === "link"
        ? /<link\b[^>]*>/giu
        : /<img\b[^>]*>/giu;
  let rewritten = "";
  let offset = 0;
  for (const match of html.matchAll(pattern)) {
    const tag = match[0];
    const index = match.index;
    const attributes = parseAttributes(tag);
    if (!matchesSelector(tagName, attributes, selector)) {
      continue;
    }
    const state = await applyHandler({ attributes, handler });
    rewritten += html.slice(offset, index);
    if (!state.mutated) {
      rewritten += tag;
    } else if (!state.removed) {
      rewritten += `<${tagName}${serializeAttributes(state.attributes)} />`;
    }
    offset = index + tag.length;
  }
  return offset === 0 ? html : `${rewritten}${html.slice(offset)}`;
}

async function rewriteElementById(html, id, handler) {
  const openingPattern = /<([A-Za-z][A-Za-z0-9:-]*)\b[^>]*>/giu;
  for (const openingMatch of html.matchAll(openingPattern)) {
    if (parseAttributes(openingMatch[0]).get("id") !== id) {
      continue;
    }
    const tagName = openingMatch[1];
    const openingIndex = openingMatch.index;
    if (!tagName || openingIndex === undefined) {
      return html;
    }
    const tagPattern = /<\/?([A-Za-z][A-Za-z0-9:-]*)\b[^>]*>/giu;
    tagPattern.lastIndex = openingIndex + openingMatch[0].length;
    let depth = 1;
    let closingMatch;
    for (const candidate of html.matchAll(tagPattern)) {
      if (candidate[1]?.toLowerCase() !== tagName.toLowerCase()) {
        continue;
      }
      if (candidate.index < tagPattern.lastIndex) {
        continue;
      }
      if (candidate[0].startsWith("</")) {
        depth -= 1;
      } else if (!candidate[0].endsWith("/>")) {
        depth += 1;
      }
      if (depth === 0) {
        closingMatch = candidate;
        break;
      }
    }
    if (!closingMatch || closingMatch.index === undefined) {
      return html;
    }
    const innerStart = openingIndex + openingMatch[0].length;
    const state = await applyHandler({
      attributes: parseAttributes(openingMatch[0]),
      handler,
      innerContent: html.slice(innerStart, closingMatch.index),
    });
    if (!state.mutated) {
      return html;
    }
    const replacement = state.removed
      ? ""
      : `<${tagName}${serializeAttributes(state.attributes)}>${state.prependedContent}${state.innerContent}${state.appendedContent}</${tagName}>`;
    return `${html.slice(0, openingIndex)}${replacement}${html.slice(closingMatch.index + closingMatch[0].length)}`;
  }
  return html;
}

async function rewriteHtml(html, selector, handler) {
  if (
    selector === "html" ||
    selector === "head" ||
    selector === "body" ||
    selector === "title"
  ) {
    return rewritePairedTag(html, selector, handler);
  }
  if (selector.startsWith("meta[")) {
    return rewriteVoidTag(html, "meta", selector, handler);
  }
  if (selector.startsWith("link[")) {
    return rewriteVoidTag(html, "link", selector, handler);
  }
  if (selector === "img") {
    return rewriteVoidTag(html, "img", selector, handler);
  }
  if (selector.startsWith("#")) {
    return rewriteElementById(html, selector.slice(1), handler);
  }
  throw new Error(`Unsupported test HTMLRewriter selector: ${selector}`);
}

globalThis.HTMLRewriter = class HTMLRewriter {
  handlers = [];

  on(selector, handler) {
    this.handlers.push({ handler, selector });
    return this;
  }

  transform(response) {
    const handlers = this.handlers;
    const body = new ReadableStream({
      async start(controller) {
        let html = await response.text();
        for (const { handler, selector } of handlers) {
          html = await rewriteHtml(html, selector, handler);
        }
        const marker = "<!--okou-app-api-prefetch-->";
        const markerIndex = html.indexOf(marker);
        const encoder = new TextEncoder();
        if (markerIndex === -1) {
          controller.enqueue(encoder.encode(html));
        } else {
          const splitIndex = markerIndex + Math.floor(marker.length / 2);
          controller.enqueue(encoder.encode(html.slice(0, splitIndex)));
          controller.enqueue(encoder.encode(html.slice(splitIndex)));
        }
        controller.close();
      },
    });
    return new Response(body, {
      status: response.status,
      statusText: response.statusText,
      headers: response.headers,
    });
  }
};

const [indexTemplate, manifestTemplate, favicon] = await Promise.all([
  readFile(new URL("../../platform/index.html", import.meta.url), "utf8"),
  readFile(
    new URL("../../platform/public/manifest.webmanifest", import.meta.url),
    "utf8",
  ),
  readFile(new URL("../assets/favicon.ico.bin", import.meta.url)),
]);
assert.deepEqual(faviconEntries(favicon), [
  { bitDepth: 32, height: 16, width: 16 },
  { bitDepth: 32, height: 32, width: 32 },
  { bitDepth: 32, height: 48, width: 48 },
  { bitDepth: 32, height: 256, width: 256 },
]);
const sharedThreadId = "10000000-0000-4000-8000-000000000001";
const previewOrigin = "https://pr-25304-api.omby.ai";
const clerkJsVersion = "6.25.8";
const previewClerkHost = "informed-calf-6.clerk.accounts.dev";
const productionClerkHost = "clerk.okou.ai";
const previewClerkPublishableKey = publishableKey("test", previewClerkHost);
const productionClerkPublishableKey = publishableKey(
  "live",
  productionClerkHost,
);
const clerkUiVersion = "1.26.0";
const clerkBrowserScriptUrl = `https://cdn.jsdelivr.net/npm/@clerk/clerk-js@${clerkJsVersion}/dist/clerk.browser.js`;
const clerkUiScriptUrl = `https://cdn.jsdelivr.net/npm/@clerk/ui@${clerkUiVersion}/dist/ui.browser.js`;
const builtIndexTemplate = indexTemplate
  .replaceAll(
    "%VITE_CLERK_PUBLISHABLE_KEY_PREVIEW%",
    previewClerkPublishableKey,
  )
  .replaceAll(
    "%VITE_CLERK_PUBLISHABLE_KEY_PROD%",
    productionClerkPublishableKey,
  )
  .replaceAll("__OKOU_CLERK_BROWSER_SCRIPT_URL__", clerkBrowserScriptUrl)
  .replaceAll("__OKOU_CLERK_UI_SCRIPT_URL__", clerkUiScriptUrl);
const embeddedIndexTemplate = builtIndexTemplate
  .replace(
    "</head>",
    [
      '<link id="okou-main-stylesheet" rel="preload" as="style" href="https://static.okou.io/okou-app/assets/index-Test1234.css" />',
      '<link rel="modulepreload" href="https://static.okou.io/okou-app/assets/vendor-Test1234.js" />',
      "</head>",
    ].join("\n"),
  )
  .replace(
    "</body>",
    '<script type="module" src="https://static.okou.io/okou-app/assets/index-Test1234.js"></script>\n</body>',
  );
const embeddedShell = {
  favicon: favicon.buffer.slice(
    favicon.byteOffset,
    favicon.byteOffset + favicon.byteLength,
  ),
  icon192: new TextEncoder().encode("icon-192").buffer,
  icon512: new TextEncoder().encode("icon-512").buffer,
  icon512Maskable: new TextEncoder().encode("icon-maskable").buffer,
  indexHtml: embeddedIndexTemplate,
  manifest: manifestTemplate,
  robots: "User-agent: *\nAllow: /\n",
  serviceWorker: 'self.addEventListener("install", () => {});',
};
const embeddedWorker = workerModule.createWorker(embeddedShell);
const worker = embeddedWorker;
const expectedClerkCoreScript = clerkCoreScript(builtIndexTemplate);
const expectedClerkBootstrap = clerkBootstrap(builtIndexTemplate);
const okouBrandImage = "https://www.okou.ai/og/okou-a37778bc6c62.png";
const okouTitle = "AI Teammate for Real Work — More Done, Same Team | Okou";
const okouDescription =
  "An AI teammate that connects to 4,000+ tools: get the right data, run agentic workflows, and deliver finished work with team-wide context.";

function publishableKey(environment, host) {
  return `pk_${environment}_${Buffer.from(`${host}$`).toString("base64")}`;
}

function assetEnvironment() {
  return {
    STATIC_ASSETS_BUCKET: {
      get(key, options) {
        observedR2Key = key;
        observedR2Options = options;
        const body = "export const worker = true;";
        const bodySize = new TextEncoder().encode(body).byteLength;
        const range = options?.range.get("Range")
          ? { offset: 0, length: bodySize }
          : undefined;
        return Promise.resolve({
          body: new ReadableStream({
            start(controller) {
              controller.enqueue(new TextEncoder().encode(body));
              controller.close();
            },
          }),
          httpEtag: '"pdf-worker-etag"',
          range,
          size: bodySize,
          writeHttpMetadata(headers) {
            headers.set("Content-Type", "application/javascript");
          },
        });
      },
    },
  };
}

function tagAttribute(html, tagName, selectorAttribute, selectorValue, target) {
  const pattern =
    tagName === "meta"
      ? /<meta\b[^>]*>/giu
      : tagName === "link"
        ? /<link\b[^>]*>/giu
        : /<img\b[^>]*>/giu;
  for (const match of html.matchAll(pattern)) {
    const attributes = parseAttributes(match[0]);
    if (attributes.get(selectorAttribute) === selectorValue) {
      return attributes.get(target) ?? null;
    }
  }
  return null;
}

function tagAttributeValues(html, tagName, target) {
  const pattern = tagName === "link" ? /<link\b[^>]*>/giu : /<img\b[^>]*>/giu;
  return [...html.matchAll(pattern)].flatMap((match) => {
    const value = parseAttributes(match[0]).get(target);
    return value === undefined ? [] : [value];
  });
}

function metaContent(html, selectorAttribute, selectorValue) {
  return tagAttribute(
    html,
    "meta",
    selectorAttribute,
    selectorValue,
    "content",
  );
}

function documentTitle(html) {
  return /<title[^>]*>([\s\S]*?)<\/title>/iu.exec(html)?.[1]?.trim() ?? null;
}

function htmlAttribute(html, attributeName) {
  const tag = /<html\b[^>]*>/iu.exec(html)?.[0];
  return tag ? (parseAttributes(tag).get(attributeName) ?? null) : null;
}

function clerkEdgeSessionJson(html) {
  const matches = [
    ...html.matchAll(
      /<script type="application\/json" id="okou-clerk-edge-session">([\s\S]*?)<\/script>/giu,
    ),
  ];
  assert.equal(matches.length, 1);
  return JSON.parse(matches[0][1]);
}

function prefetchedApiJson(html, path) {
  for (const match of html.matchAll(
    /<script\b[^>]*data-okou-api-bootstrap=""[^>]*>([\s\S]*?)<\/script>/giu,
  )) {
    const attributes = parseAttributes(match[0]);
    if (attributes.get("data-path") === encodeURIComponent(path)) {
      return JSON.parse(match[1]);
    }
  }
  throw new Error(`Prefetched API script is unavailable for ${path}`);
}

function prefetchedApiPaths(html) {
  return [
    ...html.matchAll(/<script\b[^>]*data-okou-api-bootstrap=""[^>]*>/giu),
  ].map((match) => {
    const path = parseAttributes(match[0]).get("data-path");
    if (path === undefined) {
      throw new Error("Prefetched API script path is unavailable");
    }
    return decodeURIComponent(path);
  });
}

async function responseSnapshot(targetWorker, url, env) {
  const response = await targetWorker.fetch(
    new Request(url, {
      headers: {
        Cookie:
          "__session=jwt-cookie-must-not-render; __clerk_db_jwt=dev-browser-jwt-must-not-render",
      },
    }),
    env,
  );
  return {
    body: await response.text(),
    headers: [...response.headers.entries()],
    status: response.status,
    statusText: response.statusText,
  };
}

function assertNoClerkSecrets(snapshot) {
  for (const sensitiveValue of [
    "jwt-cookie-must-not-render",
    "dev-browser-jwt-must-not-render",
    "sk_test_secret-must-not-render",
    "sk_live_secret-must-not-render",
    "session-token-must-not-render",
    "claim-must-not-render",
    "handshake-cookie-must-not-render",
    "refreshed-cookie-must-not-render",
    "token=must-not-render",
  ]) {
    assert.doesNotMatch(snapshot.body, new RegExp(sensitiveValue, "u"));
  }
}

function clerkBootstrap(html) {
  const bootstrap =
    /<script\b[^>]*data-okou-clerk-bootstrap=""[^>]*>[\s\S]*?<\/script>/iu.exec(
      html,
    )?.[0];
  if (!bootstrap) {
    throw new Error("Clerk bootstrap script is unavailable");
  }
  return bootstrap;
}

function clerkCoreScript(html) {
  const script =
    /<script\b[^>]*id="okou-clerk-core-script"[^>]*><\/script>/iu.exec(
      html,
    )?.[0];
  if (!script) {
    throw new Error("Clerk core script is unavailable");
  }
  return script;
}

function assertBootstrapMark(html) {
  assert.match(
    html,
    /--app-skeleton-mark:\s*url\("\.\/scripts\/app-skeleton-assets\/mark\.svg\?inline"\)/u,
  );
  assert.match(
    html,
    /--app-skeleton-mark-texture:\s*url\("\.\/scripts\/app-skeleton-assets\/mark-texture\.webp\?inline"\)/u,
  );
  assert.match(
    html,
    /<span\b[^>]*class="app-bootstrap-skeleton__mark"[^>]*aria-hidden="true"[^>]*>/iu,
  );
  assert.equal(
    [...html.matchAll(/class="app-bootstrap-skeleton__texture"/gu)].length,
    1,
  );
  assert.equal(
    [...html.matchAll(/class="app-bootstrap-skeleton__sweep"/gu)].length,
    1,
  );
  assert.doesNotMatch(html, /app-bootstrap-skeleton__avatar/u);
  assert.doesNotMatch(html, /assets\/avatar-svg\//u);
}

async function requestAppPage(origin) {
  const response = await worker.fetch(
    new Request(`${origin}/settings/profile`),
    assetEnvironment(),
  );
  const html = await response.text();
  return { html, response };
}

const reviewPath = "/onboarding?prefill=c7897d85-46e8-452a-ba78-c22f1053e0af";
for (const path of [
  reviewPath,
  "/sign-in?" +
    new URLSearchParams({ redirect_url: "https://app.okou.ai" + reviewPath }),
]) {
  const response = await worker.fetch(
    new Request("https://app.okou.ai" + path),
    assetEnvironment(),
  );
  assert.equal(response.status, 200);
  assert.equal(response.headers.get("referrer-policy"), "no-referrer");
  assert.equal(response.headers.get("cache-control"), "no-store");
}

// Both consent and cancellation return to the same public, stateless page.
for (const query of [
  "domain-connect-return=1",
  "error=access_denied&domain-connect-return=1&state=provider-state",
]) {
  const response = await worker.fetch(
    new Request(`https://app.okou.ai/artifacts?${query}`),
    {},
  );
  const html = await response.text();
  assert.equal(response.status, 200);
  assert.match(response.headers.get("content-type"), /text\/html/u);
  assert.equal(response.headers.get("referrer-policy"), "no-referrer");
  const script = "window.close();";
  assert.ok(html.includes(`<script>${script}</script>`));
  const hash = createHash("sha256").update(script).digest("base64");
  assert.ok(
    response.headers
      .get("content-security-policy")
      .includes(`script-src 'sha256-${hash}'`),
  );
  assert.match(html, /close this tab/iu);
  assert.doesNotMatch(html, /provider-state|access_denied|<script[^>]+src=/iu);
}

for (const path of ["/artifacts", "/artifacts?state=provider-state"]) {
  const response = await worker.fetch(
    new Request(new URL(path, "https://app.okou.ai")),
    assetEnvironment(),
  );
  assert.equal(response.status, 200);
  assert.equal(documentTitle(await response.text()), okouTitle);
}

const posthogMetadataUrl =
  "https://app.okou.ai/connectors/posthog/metadata.json";
const posthogMetadataResponse = await worker.fetch(
  new Request(posthogMetadataUrl),
  {},
);
assert.equal(posthogMetadataResponse.status, 200);
assert.equal(
  posthogMetadataResponse.headers.get("content-type"),
  "application/json; charset=UTF-8",
);
assert.equal(
  posthogMetadataResponse.headers.get("cache-control"),
  "public, max-age=300",
);
assert.equal(posthogMetadataResponse.headers.get("set-cookie"), null);
assert.equal(
  posthogMetadataResponse.headers.get("x-content-type-options"),
  "nosniff",
);
const posthogMetadata = await posthogMetadataResponse.json();
assert.equal(posthogMetadata.client_id, posthogMetadataUrl);
assert.deepEqual(posthogMetadata.redirect_uris, [
  "https://app.okou.ai/connectors/posthog/callback",
]);
assert.equal(posthogMetadata.token_endpoint_auth_method, "none");

const posthogMetadataHead = await worker.fetch(
  new Request(posthogMetadataUrl, { method: "HEAD" }),
  {},
);
assert.equal(posthogMetadataHead.status, 200);
assert.deepEqual(
  [...posthogMetadataHead.headers],
  [...posthogMetadataResponse.headers],
);
assert.equal(await posthogMetadataHead.text(), "");

const posthogMetadataPost = await worker.fetch(
  new Request(posthogMetadataUrl, { method: "POST" }),
  {},
);
assert.equal(posthogMetadataPost.status, 405);
assert.equal(posthogMetadataPost.headers.get("allow"), "GET, HEAD");

async function copperFormCallback(body, query = "") {
  return worker.fetch(
    new Request(`https://app.okou.ai/connectors/copper/callback${query}`, {
      method: "POST",
      body: new globalThis.URLSearchParams(body),
    }),
    {},
  );
}

const copperCallback = await copperFormCallback(
  {
    code: "copper+code/&=",
    state: "state+with/special&characters",
    redirect_uri: "https://untrusted.example/callback",
    responseMode: "json",
  },
  "?x-vercel-protection-bypass=preview-bypass&next=https://untrusted.example",
);
assert.equal(copperCallback.status, 303);
const copperCallbackUrl = new URL(copperCallback.headers.get("location"));
assert.equal(copperCallbackUrl.origin, "https://app.okou.ai");
assert.equal(copperCallbackUrl.pathname, "/connectors/copper/callback");
assert.deepEqual(
  [...copperCallbackUrl.searchParams],
  [
    ["code", "copper+code/&="],
    ["state", "state+with/special&characters"],
    ["x-vercel-protection-bypass", "preview-bypass"],
  ],
);
assert.equal(copperCallback.headers.get("cache-control"), "no-store");
assert.equal(copperCallback.headers.get("cdn-cache-control"), "no-store");
assert.equal(
  copperCallback.headers.get("cloudflare-cdn-cache-control"),
  "no-store",
);
assert.equal(copperCallback.headers.get("referrer-policy"), "no-referrer");
assert.equal(await copperCallback.text(), "");

for (const path of [
  "/connectors/oauth/return",
  "/actions/12345678-aaaa-4444-bbbb-123456789abc",
  "/connectors/oauth/confirm?attemptId=opaque",
  "/connectors/github/callback",
  "/integrations/lark/callback",
]) {
  const page = await worker.fetch(
    new Request(`https://app.okou.ai${path}`),
    {},
  );
  assert.equal(page.headers.get("cache-control"), "no-store");
  assert.equal(page.headers.get("referrer-policy"), "no-referrer");
}

const copperCallbackPage = await worker.fetch(
  new Request(copperCallbackUrl),
  {},
);
assert.equal(copperCallbackPage.status, 200);
assert.equal(copperCallbackPage.headers.get("cache-control"), "no-store");
assert.equal(copperCallbackPage.headers.get("referrer-policy"), "no-referrer");
assert.equal(documentTitle(await copperCallbackPage.text()), okouTitle);

const copperDenied = await copperFormCallback({
  state: "denied-state",
  error: "access_denied",
  error_description: "User denied access & no token was issued.",
});
assert.equal(copperDenied.status, 303);
assert.deepEqual(
  [...new URL(copperDenied.headers.get("location")).searchParams],
  [
    ["state", "denied-state"],
    ["error", "access_denied"],
    ["error_description", "User denied access & no token was issued."],
  ],
);

for (const body of [
  "code=missing-state",
  "state=missing-code",
  "state=state&code=first&code=second",
  "state=first&state=second&code=code",
  "state=state&code=code&error=access_denied",
  "state=state&error=first&error=second",
  "state=state&code=code&x-vercel-protection-bypass=body-bypass",
]) {
  const invalidCopperCallback = await copperFormCallback(body);
  assert.equal(invalidCopperCallback.status, 400);
  assert.equal(invalidCopperCallback.headers.get("location"), null);
  assert.equal(invalidCopperCallback.headers.get("cache-control"), "no-store");
  assert.equal(
    invalidCopperCallback.headers.get("referrer-policy"),
    "no-referrer",
  );
  assert.equal(await invalidCopperCallback.text(), "Invalid OAuth callback");
}
for (const query of [
  "?state=query-state",
  "?x-vercel-protection-bypass=first&x-vercel-protection-bypass=second",
  "?x-vercel-protection-bypass=same&x-vercel-protection-bypass=same",
]) {
  const mixedCopperCallback = await copperFormCallback(
    { state: "body-state", code: "code" },
    query,
  );
  assert.equal(mixedCopperCallback.status, 400);
  assert.equal(mixedCopperCallback.headers.get("location"), null);
  assert.equal(mixedCopperCallback.headers.get("cache-control"), "no-store");
  assert.equal(
    mixedCopperCallback.headers.get("referrer-policy"),
    "no-referrer",
  );
}

const unsupportedCopperCallback = await worker.fetch(
  new Request("https://app.okou.ai/connectors/copper/callback", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ state: "state", code: "code" }),
  }),
  {},
);
assert.equal(unsupportedCopperCallback.status, 415);
assert.equal(unsupportedCopperCallback.headers.get("location"), null);
assert.equal(
  unsupportedCopperCallback.headers.get("cache-control"),
  "no-store",
);

let oversizedCopperBodyCancelled = false;
const oversizedCopperCallback = await worker.fetch(
  new Request("https://app.okou.ai/connectors/copper/callback", {
    method: "POST",
    headers: {
      "Content-Type": "application/x-www-form-urlencoded",
      "Content-Length": "32",
    },
    duplex: "half",
    body: new ReadableStream({
      start(controller) {
        controller.enqueue(new TextEncoder().encode("state=state&code="));
        controller.enqueue(new TextEncoder().encode("x".repeat(16 * 1024)));
      },
      cancel() {
        oversizedCopperBodyCancelled = true;
      },
    }),
  }),
  {},
);
assert.equal(oversizedCopperCallback.status, 413);
assert.equal(oversizedCopperCallback.headers.get("location"), null);
assert.equal(
  oversizedCopperCallback.headers.get("referrer-policy"),
  "no-referrer",
);
assert.equal(oversizedCopperBodyCancelled, true);

for (const body of [
  new ReadableStream({
    start(controller) {
      controller.error(new Error("Unreadable sensitive callback body"));
    },
  }),
  new ReadableStream({
    start(controller) {
      controller.enqueue(new TextEncoder().encode("x".repeat(17 * 1024)));
    },
    cancel() {
      return Promise.reject(new Error("Sensitive body cleanup failure"));
    },
  }),
]) {
  const unreadableCopperCallback = await worker.fetch(
    new Request("https://app.okou.ai/connectors/copper/callback", {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      duplex: "half",
      body,
    }),
    {},
  );
  assert.equal(unreadableCopperCallback.status, 400);
  assert.equal(unreadableCopperCallback.headers.get("location"), null);
  assert.equal(
    unreadableCopperCallback.headers.get("cache-control"),
    "no-store",
  );
  assert.equal(
    unreadableCopperCallback.headers.get("referrer-policy"),
    "no-referrer",
  );
  assert.equal(await unreadableCopperCallback.text(), "Invalid OAuth callback");
}

const pendingCopperBodyRead = Promise.withResolvers();
const copperCallbackAbort = new globalThis.AbortController();
let abortedCopperBodyCancelled = false;
const abortedCopperCallbackPromise = worker.fetch(
  new Request("https://app.okou.ai/connectors/copper/callback", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    signal: copperCallbackAbort.signal,
    duplex: "half",
    body: new ReadableStream(
      {
        pull() {
          pendingCopperBodyRead.resolve();
        },
        cancel() {
          abortedCopperBodyCancelled = true;
        },
      },
      { highWaterMark: 0 },
    ),
  }),
  {},
);
await pendingCopperBodyRead.promise;
copperCallbackAbort.abort();
const abortedCopperCallback = await abortedCopperCallbackPromise;
assert.equal(abortedCopperCallback.status, 400);
assert.equal(abortedCopperCallback.headers.get("location"), null);
assert.equal(abortedCopperCallback.headers.get("cache-control"), "no-store");
assert.equal(
  abortedCopperCallback.headers.get("referrer-policy"),
  "no-referrer",
);
assert.equal(abortedCopperBodyCancelled, true);

const previewCopperCallback = await worker.fetch(
  new Request("https://pr-25304-app.omby.ai/connectors/copper/callback", {
    method: "POST",
    body: new globalThis.URLSearchParams({ code: "code", state: "state" }),
  }),
  {},
);
assert.equal(previewCopperCallback.status, 303);
assert.equal(
  new URL(previewCopperCallback.headers.get("location")).origin,
  "https://pr-25304-app.omby.ai",
);

const posthogCallbackPost = await worker.fetch(
  new Request("https://app.okou.ai/connectors/posthog/callback", {
    method: "POST",
    body: new globalThis.URLSearchParams({ code: "code", state: "state" }),
  }),
  {},
);
assert.equal(posthogCallbackPost.status, 405);
assert.equal(posthogCallbackPost.headers.get("allow"), "GET, HEAD");

const posthogCallbackResponse = await worker.fetch(
  new Request("https://app.okou.ai/connectors/posthog/callback?code=test"),
  {},
);
assert.equal(posthogCallbackResponse.status, 200);
assert.equal(
  posthogCallbackResponse.headers.get("content-type"),
  "text/html; charset=UTF-8",
);
assert.equal(documentTitle(await posthogCallbackResponse.text()), okouTitle);

assert.equal(
  metaContent(builtIndexTemplate, "property", "og:image"),
  okouBrandImage,
);
assert.equal(
  metaContent(builtIndexTemplate, "name", "twitter:image"),
  okouBrandImage,
);
const okouPage = await requestAppPage("https://app.okou.ai");
assert.equal(okouPage.response.status, 200);
assert.equal(
  okouPage.response.headers.get("x-robots-tag"),
  "noindex, nofollow",
);
assert.equal(okouPage.response.headers.get("content-encoding"), null);
assert.equal(okouPage.response.headers.get("etag"), null);
assert.equal(okouPage.response.headers.get("x-frame-options"), "DENY");
assert.equal(
  okouPage.response.headers.get("permissions-policy"),
  "camera=(), geolocation=(), payment=(), usb=(), serial=(), display-capture=(self), clipboard-read=(), microphone=(self), bluetooth=(self), clipboard-write=(self), fullscreen=(self)",
);
assert.equal(documentTitle(okouPage.html), okouTitle);
assert.equal(htmlAttribute(okouPage.html, "data-app-brand-name"), "Okou");
assert.equal(metaContent(okouPage.html, "name", "application-name"), "Okou");
assert.equal(
  metaContent(okouPage.html, "name", "description"),
  okouDescription,
);
assert.equal(metaContent(okouPage.html, "property", "og:site_name"), "Okou");
assert.equal(metaContent(okouPage.html, "property", "og:title"), okouTitle);
assert.equal(
  metaContent(okouPage.html, "property", "og:description"),
  okouDescription,
);
assert.equal(metaContent(okouPage.html, "property", "og:image:alt"), okouTitle);
assert.equal(
  metaContent(okouPage.html, "property", "og:image"),
  okouBrandImage,
);
assert.equal(metaContent(okouPage.html, "property", "og:image:width"), "2400");
assert.equal(metaContent(okouPage.html, "property", "og:image:height"), "1260");
assert.equal(metaContent(okouPage.html, "name", "twitter:title"), okouTitle);
assert.equal(
  metaContent(okouPage.html, "name", "twitter:description"),
  okouDescription,
);
assert.equal(
  metaContent(okouPage.html, "name", "twitter:image"),
  okouBrandImage,
);
assert.equal(
  tagAttribute(okouPage.html, "link", "rel", "canonical", "href"),
  "https://app.okou.ai/",
);
assert.ok(
  tagAttributeValues(okouPage.html, "link", "href").includes(
    "https://static.okou.io/public/okou-favicon-adaptive-602cc090ab4e.svg",
  ),
);
assert.equal(
  tagAttribute(okouPage.html, "link", "rel", "apple-touch-icon", "href"),
  "https://static.okou.io/platform/icons/okou-apple-touch-icon-180-af89cace7029.png",
);
assert.equal(
  tagAttributeValues(okouPage.html, "link", "href").some((href) => {
    return href === "https://static.okou.io";
  }),
  false,
);
assertBootstrapMark(okouPage.html);
assert.equal(clerkCoreScript(okouPage.html), expectedClerkCoreScript);
assert.equal(clerkBootstrap(okouPage.html), expectedClerkBootstrap);

const okouPreview = await requestAppPage(
  "https://pr-25304-app-okou-app-preview.vm0.workers.dev",
);
assert.equal(htmlAttribute(okouPreview.html, "data-app-brand-name"), "Okou");
assert.equal(
  tagAttribute(okouPreview.html, "link", "rel", "canonical", "href"),
  "https://app.okou.ai/",
);
assert.equal(clerkBootstrap(okouPreview.html), expectedClerkBootstrap);
assert.equal(clerkCoreScript(okouPreview.html), expectedClerkCoreScript);
// Hosted Clerk UI is pinned with the core release set; the page must carry
// exactly that URL and never an unsubstituted marker.
assert.equal(okouPreview.html.includes(clerkUiScriptUrl), true);
assert.equal(okouPreview.html.includes("__OKOU_CLERK_UI_SCRIPT_URL__"), false);

const serviceWorker = await worker.fetch(
  new Request("https://pr-25304-app-okou-app-preview.vm0.workers.dev/sw.js"),
  assetEnvironment(),
);
assert.equal(
  serviceWorker.headers.get("cache-control"),
  "public, max-age=0, must-revalidate",
);
assert.equal(serviceWorker.headers.get("service-worker-allowed"), "/");
assert.equal(serviceWorker.headers.get("x-content-type-options"), "nosniff");

const embeddedPage = await embeddedWorker.fetch(
  new Request(
    "https://pr-25304-app-okou-app-preview.vm0.workers.dev/settings/profile",
  ),
  {},
);
const embeddedHtml = await embeddedPage.text();
assert.equal(embeddedPage.status, 200);
assert.equal(htmlAttribute(embeddedHtml, "data-app-brand-name"), "Okou");
assert.match(
  embeddedHtml,
  /https:\/\/pr-25304-app-okou-app-preview\.vm0\.workers\.dev\/okou-app\/assets\/index-Test1234\.js/u,
);
assert.match(
  embeddedHtml,
  /https:\/\/pr-25304-app-okou-app-preview\.vm0\.workers\.dev\/okou-app\/assets\/index-Test1234\.css/u,
);
assert.match(
  embeddedHtml,
  /https:\/\/pr-25304-app-okou-app-preview\.vm0\.workers\.dev\/okou-app\/assets\/vendor-Test1234\.js/u,
);
assert.doesNotMatch(
  embeddedHtml,
  /https:\/\/static\.okou\.io\/okou-app\/assets\//u,
);

const embeddedProductionPage = await embeddedWorker.fetch(
  new Request("https://app.okou.ai/settings/profile"),
  {},
);
const embeddedProductionHtml = await embeddedProductionPage.text();
assert.match(
  embeddedProductionHtml,
  /https:\/\/static\.okou\.io\/okou-app\/assets\/index-Test1234\.js/u,
);
assert.doesNotMatch(
  embeddedProductionHtml,
  /https:\/\/app\.okou\.ai\/okou-app\/assets\/index-Test1234\.js/u,
);

const edgePreviewOrigin =
  "https://pr-25304-app-okou-app-preview.vm0.workers.dev";
const edgePreviewUrl = `${edgePreviewOrigin}/settings/profile`;
const edgePreviewEnvironment = {
  CLERK_EDGE_AUTHORIZED_PARTY: edgePreviewOrigin,
  CLERK_PUBLISHABLE_KEY: previewClerkPublishableKey,
  CLERK_SECRET_KEY: "sk_test_secret-must-not-render",
};
let failingClerkClientFactoryCalls = 0;
const failingClerkClientFactory = () => {
  failingClerkClientFactoryCalls += 1;
  throw new Error("Clerk client factory failure");
};
const guardedEdgeWorker = workerModule.createWorker(
  embeddedShell,
  failingClerkClientFactory,
);
const edgePreviewBaseline = await responseSnapshot(
  guardedEdgeWorker,
  edgePreviewUrl,
  edgePreviewEnvironment,
);
assert.doesNotMatch(edgePreviewBaseline.body, /okou-clerk-edge-session/u);
assertNoClerkSecrets(edgePreviewBaseline);
assert.equal(failingClerkClientFactoryCalls, 1);

for (const ineligibleOrigin of [
  "http://app.okou.ai",
  "https://app.okou.ai.evil.example",
  "https://pr-25304-app.omby.ai",
  "https://staging-app-okou-app-preview.vm0.workers.dev",
]) {
  const ineligibleUrl = `${ineligibleOrigin}/settings/profile`;
  const ineligibleEnvironment = {
    ...edgePreviewEnvironment,
    CLERK_EDGE_AUTHORIZED_PARTY: ineligibleOrigin,
  };
  const baseline = await responseSnapshot(
    guardedEdgeWorker,
    ineligibleUrl,
    ineligibleEnvironment,
  );
  assert.doesNotMatch(baseline.body, /okou-clerk-edge-session/u);
  assertNoClerkSecrets(baseline);
}
assert.equal(failingClerkClientFactoryCalls, 1);

const missingConfig = await responseSnapshot(
  guardedEdgeWorker,
  edgePreviewUrl,
  {
    CLERK_EDGE_AUTHORIZED_PARTY: edgePreviewOrigin,
  },
);
assert.equal(missingConfig.body, edgePreviewBaseline.body);
assert.equal(missingConfig.status, edgePreviewBaseline.status);
assert.equal(
  new Headers(missingConfig.headers).get("Cache-Control"),
  "private, no-store",
);
assert.equal(failingClerkClientFactoryCalls, 1);

function clerkClientReturning(requestState) {
  return () => {
    return {
      authenticateRequest() {
        return Promise.resolve(requestState);
      },
    };
  };
}

const anonymous = await responseSnapshot(
  workerModule.createWorker(
    embeddedShell,
    clerkClientReturning({
      headers: new Headers(),
      isAuthenticated: false,
    }),
  ),
  edgePreviewUrl,
  edgePreviewEnvironment,
);

const handshake = await responseSnapshot(
  workerModule.createWorker(
    embeddedShell,
    clerkClientReturning({
      headers: new Headers({
        Location: "https://clerk.example/handshake?token=must-not-render",
        "Set-Cookie": "__session=handshake-cookie-must-not-render",
      }),
      isAuthenticated: false,
    }),
  ),
  edgePreviewUrl,
  edgePreviewEnvironment,
);

const refresh = await responseSnapshot(
  workerModule.createWorker(
    embeddedShell,
    clerkClientReturning({
      headers: new Headers({
        "Set-Cookie": "__session=refreshed-cookie-must-not-render",
      }),
      isAuthenticated: true,
      toAuth() {
        throw new Error("Refresh state must not be consumed");
      },
    }),
  ),
  edgePreviewUrl,
  edgePreviewEnvironment,
);

const thrown = await responseSnapshot(
  workerModule.createWorker(embeddedShell, () => {
    return {
      authenticateRequest() {
        return Promise.reject(new Error("Clerk network failure"));
      },
    };
  }),
  edgePreviewUrl,
  edgePreviewEnvironment,
);

const constructorThrown = await responseSnapshot(
  workerModule.createWorker(embeddedShell, () => {
    throw new Error("Clerk SDK failure");
  }),
  edgePreviewUrl,
  edgePreviewEnvironment,
);

const timedOut = await responseSnapshot(
  workerModule.createWorker(embeddedShell, () => {
    return {
      authenticateRequest() {
        return new Promise(() => {});
      },
    };
  }),
  edgePreviewUrl,
  edgePreviewEnvironment,
);

for (const unchanged of [
  anonymous,
  handshake,
  refresh,
  thrown,
  constructorThrown,
  timedOut,
]) {
  assert.equal(unchanged.body, edgePreviewBaseline.body);
  assert.equal(unchanged.status, edgePreviewBaseline.status);
  assert.equal(
    new Headers(unchanged.headers).get("Cache-Control"),
    "private, no-store",
  );
  assertNoClerkSecrets(unchanged);
  assert.equal(new Headers(unchanged.headers).get("Location"), null);
  assert.equal(new Headers(unchanged.headers).get("Set-Cookie"), null);
}

const currentUserId = "user_current</script><script>alert(1)</script>";
const escapedScript = currentUserId.slice("user_current".length);
const currentSessionId = "sess_current";
const failedApiFetcher = () => {
  return Promise.resolve(new Response(null, { status: 402 }));
};
const authenticatedWorker = workerModule.createWorker(
  embeddedShell,
  ({ publishableKey, secretKey, telemetry }) => {
    if (
      publishableKey !== previewClerkPublishableKey ||
      secretKey !== "sk_test_secret-must-not-render" ||
      telemetry?.disabled !== true
    ) {
      throw new Error("Unexpected Clerk client configuration");
    }
    return {
      authenticateRequest(request, options) {
        if (
          request.url !== edgePreviewUrl ||
          options.acceptsToken !== "session_token" ||
          options.authorizedParties.length !== 1 ||
          options.authorizedParties[0] !== edgePreviewOrigin
        ) {
          return Promise.reject(new Error("Unexpected Clerk request options"));
        }
        return Promise.resolve({
          headers: new Headers(),
          isAuthenticated: true,
          token: "session-token-must-not-render",
          toAuth() {
            return {
              orgId: "org_current",
              sessionClaims: { private: "claim-must-not-render" },
              sessionId: currentSessionId,
              userId: currentUserId,
            };
          },
        });
      },
    };
  },
  failedApiFetcher,
);
const authenticated = await responseSnapshot(
  authenticatedWorker,
  edgePreviewUrl,
  edgePreviewEnvironment,
);
assert.equal(authenticated.status, 200);
assert.equal(
  new Headers(authenticated.headers).get("Cache-Control"),
  "private, no-store",
);
assert.equal(new Headers(authenticated.headers).get("Location"), null);
assert.equal(new Headers(authenticated.headers).get("Set-Cookie"), null);
assert.match(authenticated.body, /id="app-bootstrap-skeleton"/u);
assert.match(authenticated.body, /\\u003c\/script>/u);
assert.doesNotMatch(authenticated.body, /<script>alert\(1\)<\/script>/u);
assert.deepEqual(clerkEdgeSessionJson(authenticated.body), {
  userId: currentUserId,
  sessionId: currentSessionId,
});
assert.deepEqual(Object.keys(clerkEdgeSessionJson(authenticated.body)).sort(), [
  "sessionId",
  "userId",
]);
assertNoClerkSecrets(authenticated);

const productionOrigin = "https://app.okou.ai";
const productionEdgeUrl = `${productionOrigin}/settings/profile`;
const productionEdgeEnvironment = {
  CLERK_PUBLISHABLE_KEY: productionClerkPublishableKey,
  CLERK_SECRET_KEY: "sk_live_secret-must-not-render",
};
let clerkClientFactoryCalls = 0;
const productionEdgeWorker = workerModule.createWorker(
  embeddedShell,
  ({ publishableKey, secretKey, telemetry }) => {
    clerkClientFactoryCalls += 1;
    assert.equal(publishableKey, productionClerkPublishableKey);
    assert.equal(secretKey, "sk_live_secret-must-not-render");
    assert.equal(telemetry?.disabled, true);
    return {
      authenticateRequest(request, options) {
        assert.equal(request.url, productionEdgeUrl);
        assert.equal(options.acceptsToken, "session_token");
        assert.deepEqual(options.authorizedParties, [productionOrigin]);
        return Promise.resolve({
          headers: new Headers(),
          isAuthenticated: true,
          toAuth() {
            return {
              orgId: "org_production",
              sessionId: "sess_production",
              userId: "user_production",
            };
          },
        });
      },
    };
  },
  failedApiFetcher,
);
const productionAuthenticated = await responseSnapshot(
  productionEdgeWorker,
  productionEdgeUrl,
  productionEdgeEnvironment,
);
assert.equal(clerkClientFactoryCalls, 1);
assert.deepEqual(clerkEdgeSessionJson(productionAuthenticated.body), {
  userId: "user_production",
  sessionId: "sess_production",
});
assert.equal(
  new Headers(productionAuthenticated.headers).get("Cache-Control"),
  "private, no-store",
);
assertNoClerkSecrets(productionAuthenticated);

const authenticatedWithoutSession = await responseSnapshot(
  workerModule.createWorker(
    embeddedShell,
    clerkClientReturning({
      headers: new Headers(),
      isAuthenticated: true,
      toAuth() {
        return { userId: "user_without_session", sessionId: null };
      },
    }),
    failedApiFetcher,
  ),
  edgePreviewUrl,
  edgePreviewEnvironment,
);
assert.doesNotMatch(
  authenticatedWithoutSession.body,
  /okou-clerk-edge-session/u,
);
assert.equal(
  new Headers(authenticatedWithoutSession.headers).get("Cache-Control"),
  "private, no-store",
);
assertNoClerkSecrets(authenticatedWithoutSession);

let apiFetchCallsWithoutOrganization = 0;
const authenticatedWithoutOrganization = await responseSnapshot(
  workerModule.createWorker(
    embeddedShell,
    clerkClientReturning({
      headers: new Headers(),
      isAuthenticated: true,
      toAuth() {
        return {
          userId: "user_without_organization",
          sessionId: "sess_without_organization",
          orgId: null,
        };
      },
    }),
    () => {
      apiFetchCallsWithoutOrganization += 1;
      return Promise.resolve(Response.json({}));
    },
  ),
  edgePreviewUrl,
  edgePreviewEnvironment,
);
assert.deepEqual(clerkEdgeSessionJson(authenticatedWithoutOrganization.body), {
  userId: "user_without_organization",
  sessionId: "sess_without_organization",
});
assert.equal(apiFetchCallsWithoutOrganization, 0);
assertNoClerkSecrets(authenticatedWithoutOrganization);

const prefetchPagePath =
  "/settings/profile?x-vercel-protection-bypass=query-secret&keep=value";
const bootstrapResponse = Promise.withResolvers();
const featureSwitchesBody = Promise.withResolvers();
const observedApiRequests = [];
const apiRequestsStarted = Promise.withResolvers();
const prefetchWorker = workerModule.createWorker(
  embeddedShell,
  clerkClientReturning({
    headers: new Headers(),
    isAuthenticated: true,
    toAuth() {
      return {
        userId: "user_prefetch",
        sessionId: "sess_prefetch",
        orgId: "org_prefetch",
      };
    },
  }),
  (input, init) => {
    const url = new URL(input);
    observedApiRequests.push({
      headers: new Headers(init?.headers),
      method: init?.method,
      url,
    });
    if (observedApiRequests.length === 4) {
      apiRequestsStarted.resolve();
    }
    if (url.pathname === "/api/bootstrap") {
      return {
        ok: true,
        json() {
          return bootstrapResponse.promise;
        },
      };
    }
    if (url.pathname === "/api/feature-switches/enabled") {
      return {
        ok: true,
        json() {
          return featureSwitchesBody.promise;
        },
      };
    }
    return new Response(null, { status: 402 });
  },
);
const prefetchedResponse = await prefetchWorker.fetch(
  new Request(`${edgePreviewOrigin}${prefetchPagePath}`, {
    headers: {
      Cookie:
        "__session=jwt-cookie-must-not-render; __clerk_db_jwt=dev-browser-jwt-must-not-render",
    },
  }),
  edgePreviewEnvironment,
);
await apiRequestsStarted.promise;
assert.deepEqual(
  observedApiRequests
    .map(({ url }) => {
      return url.pathname + url.search;
    })
    .sort(),
  [
    "/api/bootstrap",
    "/api/feature-switches/enabled",
    "/api/realtime/token",
    "/api/v2/models",
  ],
);
for (const { headers, method, url } of observedApiRequests) {
  assert.equal(url.origin, previewOrigin);
  assert.equal(url.search, "");
  assert.equal(method, "GET");
  assert.equal(headers.get("Origin"), edgePreviewOrigin);
  assert.equal(
    headers.get("Cookie"),
    "__session=jwt-cookie-must-not-render; __clerk_db_jwt=dev-browser-jwt-must-not-render",
  );
  assert.equal(headers.get("x-vercel-protection-bypass"), "query-secret");
}
const prefetchedReader = prefetchedResponse.body.getReader();
const prefetchedDecoder = new TextDecoder();
const firstPrefixChunk = await prefetchedReader.read();
assert.equal(firstPrefixChunk.done, false);
const secondPrefixChunk = await prefetchedReader.read();
assert.equal(secondPrefixChunk.done, false);
const prefixHtml =
  prefetchedDecoder.decode(firstPrefixChunk.value, { stream: true }) +
  prefetchedDecoder.decode(secondPrefixChunk.value, { stream: true });
assert.match(prefixHtml, /id="root"/u);
assert.match(prefixHtml, /id="app-bootstrap-skeleton"/u);
assert.doesNotMatch(prefixHtml, /data-okou-api-bootstrap/u);
assert.doesNotMatch(prefixHtml, /<\/body>/u);

const prefetchedOrg = { orgId: "org_prefetch" };
const bootstrapBody = {
  org: prefetchedOrg,
  onboarding: { needsOnboarding: true },
  preferences: {
    status: 409,
    body: { error: { code: "USER_PREFERENCES_UNINITIALIZED" } },
  },
  featureGuide: { edition: null },
};
bootstrapResponse.resolve(bootstrapBody);
const bootstrapChunk = await prefetchedReader.read();
assert.equal(bootstrapChunk.done, false);
const bootstrapHtml = prefetchedDecoder.decode(bootstrapChunk.value, {
  stream: true,
});
assert.deepEqual(
  prefetchedApiJson(bootstrapHtml, "/api/onboarding/status"),
  bootstrapBody.onboarding,
);
assert.deepEqual(
  prefetchedApiJson(bootstrapHtml, "/api/user-preferences"),
  bootstrapBody.preferences.body,
);
assert.match(
  bootstrapHtml,
  /data-path="%2Fapi%2Fuser-preferences"[^>]*data-status="409"/u,
);
assert.deepEqual(
  prefetchedApiJson(bootstrapHtml, "/api/feature-guides/current"),
  bootstrapBody.featureGuide,
);
assert.deepEqual(prefetchedApiJson(bootstrapHtml, "/api/org"), prefetchedOrg);
assert.doesNotMatch(bootstrapHtml, /api%2Ffeature-switches%2Fenabled/u);

featureSwitchesBody.resolve({
  enabled: [escapedScript],
});
const featureSwitchesChunk = await prefetchedReader.read();
assert.equal(featureSwitchesChunk.done, false);
const featureSwitchesHtml = prefetchedDecoder.decode(
  featureSwitchesChunk.value,
  { stream: true },
);
assert.deepEqual(prefetchedApiPaths(featureSwitchesHtml), [
  "/api/feature-switches/enabled",
]);
assert.deepEqual(
  prefetchedApiJson(featureSwitchesHtml, "/api/feature-switches/enabled"),
  {
    enabled: [escapedScript],
  },
);

let suffixHtml = "";
while (true) {
  const suffixChunk = await prefetchedReader.read();
  if (suffixChunk.done) {
    break;
  }
  suffixHtml += prefetchedDecoder.decode(suffixChunk.value, { stream: true });
}
suffixHtml += prefetchedDecoder.decode();
const prefetchedHtml = `${prefixHtml}${bootstrapHtml}${featureSwitchesHtml}${suffixHtml}`;
assert.match(suffixHtml, /<\/body>/u);
assert.deepEqual(prefetchedApiPaths(prefetchedHtml), [
  "/api/org",
  "/api/onboarding/status",
  "/api/user-preferences",
  "/api/feature-guides/current",
  "/api/feature-switches/enabled",
]);
assert.doesNotMatch(prefetchedHtml, /api%2Fmember%2Fpreferences/u);
assert.doesNotMatch(prefetchedHtml, /<script>alert\(1\)<\/script>/u);
assert.ok(
  prefetchedHtml.indexOf('id="app-bootstrap-skeleton"') <
    prefetchedHtml.indexOf("data-okou-api-bootstrap"),
);

const incompleteBootstrap = await responseSnapshot(
  workerModule.createWorker(
    embeddedShell,
    clerkClientReturning({
      headers: new Headers(),
      isAuthenticated: true,
      toAuth() {
        return {
          userId: "user_partial",
          sessionId: "sess_partial",
          orgId: "org_partial",
        };
      },
    }),
    (input) => {
      return Promise.resolve(
        new URL(input).pathname === "/api/bootstrap"
          ? Response.json({ org: null })
          : Response.json({}),
      );
    },
  ),
  edgePreviewUrl,
  edgePreviewEnvironment,
);
assert.match(incompleteBootstrap.body, /<\/body>/u);
assert.deepEqual(prefetchedApiPaths(incompleteBootstrap.body).sort(), [
  "/api/feature-switches/enabled",
  "/api/realtime/token",
  "/api/v2/models",
]);

const timedOutPrefetch = await responseSnapshot(
  workerModule.createWorker(
    embeddedShell,
    clerkClientReturning({
      headers: new Headers(),
      isAuthenticated: true,
      toAuth() {
        return {
          userId: "user_prefetch_timeout",
          sessionId: "sess_prefetch_timeout",
          orgId: "org_prefetch_timeout",
        };
      },
    }),
    (input, init) => {
      const path = new URL(input).pathname;
      if (path === "/api/feature-switches/enabled") {
        return Promise.resolve(Response.json({ enabled: [] }));
      }
      if (path === "/api/bootstrap") {
        return Promise.resolve(
          Response.json({
            ...bootstrapBody,
            org: null,
            preferences: { status: 200, body: { theme: "dark" } },
          }),
        );
      }
      if (path !== "/api/v2/models") {
        return Promise.resolve(new Response(null, { status: 402 }));
      }
      return new Promise((_resolve, reject) => {
        init.signal.addEventListener(
          "abort",
          () => {
            reject(new Error("App API prefetch deadline reached"));
          },
          { once: true },
        );
      });
    },
  ),
  edgePreviewUrl,
  edgePreviewEnvironment,
);
assert.match(timedOutPrefetch.body, /id="app-bootstrap-skeleton"/u);
assert.deepEqual(prefetchedApiPaths(timedOutPrefetch.body).sort(), [
  "/api/feature-guides/current",
  "/api/feature-switches/enabled",
  "/api/onboarding/status",
  "/api/user-preferences",
]);
assert.deepEqual(
  prefetchedApiJson(timedOutPrefetch.body, "/api/feature-guides/current"),
  { edition: null },
);
assert.deepEqual(
  prefetchedApiJson(timedOutPrefetch.body, "/api/user-preferences"),
  { theme: "dark" },
);
assert.deepEqual(
  prefetchedApiJson(timedOutPrefetch.body, "/api/feature-switches/enabled"),
  { enabled: [] },
);
assert.doesNotMatch(timedOutPrefetch.body, /api%2Forg/u);
assert.doesNotMatch(timedOutPrefetch.body, /api%2Fmember%2Fpreferences/u);
assert.deepEqual(clerkEdgeSessionJson(timedOutPrefetch.body), {
  userId: "user_prefetch_timeout",
  sessionId: "sess_prefetch_timeout",
});

const embeddedServiceWorker = await embeddedWorker.fetch(
  new Request("https://pr-25304-app-okou-app-preview.vm0.workers.dev/sw.js"),
  {},
);
assert.equal(
  await embeddedServiceWorker.text(),
  'self.addEventListener("install", () => {});',
);
assert.equal(
  embeddedServiceWorker.headers.get("content-type"),
  "application/javascript; charset=UTF-8",
);
assert.equal(embeddedServiceWorker.headers.get("service-worker-allowed"), "/");

const embeddedIcon = await embeddedWorker.fetch(
  new Request(
    "https://pr-25304-app-okou-app-preview.vm0.workers.dev/icons/icon-192.png",
  ),
  {},
);
assert.equal(embeddedIcon.headers.get("content-type"), "image/png");
assert.equal(await embeddedIcon.text(), "icon-192");

const embeddedFavicon = await embeddedWorker.fetch(
  new Request("https://app.okou.ai/favicon.ico"),
  {},
);
assert.equal(embeddedFavicon.status, 200);
assert.equal(embeddedFavicon.headers.get("content-type"), "image/x-icon");
assert.equal(
  embeddedFavicon.headers.get("cache-control"),
  "public, max-age=3600, must-revalidate",
);
assert.deepEqual(Buffer.from(await embeddedFavicon.arrayBuffer()), favicon);

const manifestResponse = await worker.fetch(
  new Request("https://app.okou.ai/manifest.webmanifest"),
  assetEnvironment(),
);
const manifest = await manifestResponse.json();
assert.equal(manifestResponse.headers.get("content-encoding"), null);
assert.equal(manifestResponse.headers.get("etag"), null);
assert.equal(
  manifestResponse.headers.get("content-type"),
  "application/manifest+json; charset=UTF-8",
);
assert.equal(manifest.name, "Okou");
assert.equal(manifest.short_name, "Okou");
assert.equal(manifest.description, okouDescription);
assert.equal(manifest.id, "/?source=pwa");
assert.equal(manifest.icons.length, 3);

let observedR2Key = null;
let observedR2Options = null;
const proxiedAsset = await worker.fetch(
  new Request(
    "https://app.okou.ai/okou-app/assets/message-pdf-worker-AbCd1234.js",
    {
      headers: {
        Authorization: "Bearer secret",
        Cookie: "session=secret",
        Range: "bytes=0-1023",
      },
    },
  ),
  assetEnvironment(),
);
assert.equal(observedR2Key, "okou-app/assets/message-pdf-worker-AbCd1234.js");
assert.equal(observedR2Options?.range.get("range"), "bytes=0-1023");
assert.equal(observedR2Options?.range.get("authorization"), null);
assert.equal(observedR2Options?.range.get("cookie"), null);
assert.equal(await proxiedAsset.text(), "export const worker = true;");
assert.equal(proxiedAsset.status, 206);
assert.equal(proxiedAsset.headers.get("content-range"), "bytes 0-26/27");
assert.equal(
  proxiedAsset.headers.get("cache-control"),
  "public, max-age=31536000, immutable",
);

let publicAssetRequest = null;
globalThis.fetch = (input) => {
  publicAssetRequest = input instanceof Request ? input : new Request(input);
  return Promise.resolve(
    new Response("export const publicWorker = true;", {
      headers: { "Content-Type": "application/javascript" },
    }),
  );
};
const publicOriginEnvironment = assetEnvironment();
delete publicOriginEnvironment.STATIC_ASSETS_BUCKET;
const publicOriginProxiedAsset = await worker.fetch(
  new Request(
    "https://app.okou.ai/okou-app/assets/message-pdf-worker-Legacy123.js",
    {
      headers: {
        Authorization: "Bearer secret",
        Cookie: "secret=true",
        Range: "bytes=0-1023",
      },
    },
  ),
  publicOriginEnvironment,
);
assert.equal(
  publicAssetRequest?.url,
  "https://static.okou.io/okou-app/assets/message-pdf-worker-Legacy123.js",
);
assert.equal(publicAssetRequest?.headers.get("authorization"), null);
assert.equal(publicAssetRequest?.headers.get("cookie"), null);
assert.equal(publicAssetRequest?.headers.get("range"), "bytes=0-1023");
assert.equal(
  await publicOriginProxiedAsset.text(),
  "export const publicWorker = true;",
);

async function requestSharedPage({ appOrigin, query = "", metaResponse }) {
  let observedUrl = null;
  let observedHeaders = null;
  globalThis.fetch = (input, init) => {
    observedUrl = String(input);
    observedHeaders = new Headers(init?.headers);
    return Promise.resolve(metaResponse());
  };
  const response = await worker.fetch(
    new Request(`${appOrigin}/share/threads/${sharedThreadId}${query}`),
    assetEnvironment(),
  );
  return { response, observedUrl, observedHeaders };
}

const preview = await requestSharedPage({
  appOrigin: "https://pr-25304-app.omby.ai",
  query: "?x-vercel-protection-bypass=preview-secret",
  metaResponse() {
    return Response.json({
      title: "Preview conversation",
      publicBrand: "okou",
    });
  },
});
assert.equal(preview.response.status, 200);
assert.equal(
  preview.observedUrl,
  `${previewOrigin}/api/shared-threads/${sharedThreadId}/meta`,
);
assert.equal(
  preview.observedHeaders.get("x-vercel-protection-bypass"),
  "preview-secret",
);
const previewHtml = await preview.response.text();
assert.equal(documentTitle(previewHtml), "Preview conversation | Okou");
assert.equal(htmlAttribute(previewHtml, "data-app-brand-name"), "Okou");
assert.equal(
  metaContent(previewHtml, "property", "og:title"),
  "Preview conversation",
);
assert.equal(
  metaContent(previewHtml, "property", "og:url"),
  `https://app.okou.ai/share/threads/${sharedThreadId}`,
);
assert.equal(metaContent(previewHtml, "property", "og:image"), okouBrandImage);
assert.equal(metaContent(previewHtml, "name", "twitter:image"), okouBrandImage);
assert.equal(
  tagAttribute(previewHtml, "link", "rel", "canonical", "href"),
  null,
);

const production = await requestSharedPage({
  appOrigin: "https://app.okou.ai",
  query: "?x-vercel-protection-bypass=must-not-forward",
  metaResponse() {
    return Response.json({
      title: "Production conversation",
      publicBrand: "okou",
    });
  },
});
assert.equal(production.response.status, 200);
assert.equal(
  production.observedUrl,
  `https://api.okou.ai/api/shared-threads/${sharedThreadId}/meta`,
);
assert.equal(
  production.observedHeaders.get("x-vercel-protection-bypass"),
  null,
);

const missing = await requestSharedPage({
  appOrigin: "https://app.okou.ai",
  metaResponse() {
    return Response.json(
      { error: { code: "NOT_FOUND", message: "Not found" } },
      { status: 404 },
    );
  },
});
assert.equal(missing.response.status, 404);
assert.equal(
  missing.observedUrl,
  `https://api.okou.ai/api/shared-threads/${sharedThreadId}/meta`,
);
assert.equal(
  missing.response.headers.get("cache-control"),
  "public, max-age=60, s-maxage=60",
);
assert.equal(missing.response.headers.get("x-robots-tag"), "noindex, nofollow");
const missingHtml = await missing.response.text();
assert.equal(
  documentTitle(missingHtml),
  "Shared conversation not found | Okou",
);
assert.equal(metaContent(missingHtml, "property", "og:title"), null);
assert.equal(metaContent(missingHtml, "name", "twitter:title"), null);

const upstreamFailure = await requestSharedPage({
  appOrigin: "https://app.okou.ai",
  metaResponse() {
    return new Response("failed", { status: 500 });
  },
});
assert.equal(upstreamFailure.response.status, 502);
assert.equal(upstreamFailure.response.headers.get("cache-control"), "no-store");

for (const path of [
  "/artifacts/00000000000040008000000000000010.html",
  "/share/artifacts/00000000-0000-4000-8000-000000000010",
  "/hosted-site-access?url=https%3A%2F%2Fdemo.okou.app%2F&reason=expired",
]) {
  const artifactHandoff = await worker.fetch(
    new Request(`https://app.okou.ai${path}`),
    assetEnvironment(),
  );
  assert.equal(artifactHandoff.status, 200);
  assert.equal(
    artifactHandoff.headers.get("cache-control"),
    "private, no-store",
  );
  assert.equal(artifactHandoff.headers.get("referrer-policy"), "no-referrer");
  assert.doesNotMatch(await artifactHandoff.text(), /<iframe/iu);
}

for (const state of [
  "public",
  "disabled",
  "private",
  "missing",
  "unavailable",
]) {
  const artifactWorker = workerModule.createWorker(
    embeddedShell,
    undefined,
    async (input, options) => {
      const url = new URL(input);
      assert.equal(url.origin, "https://api.okou.ai");
      assert.equal(url.pathname, "/api/artifact-og/metadata");
      assert.equal(options.headers.get("Cookie"), null);
      assert.equal(options.headers.get("Authorization"), null);
      assert.equal(options.cache, "no-store");
      if (state === "unavailable") return new Response(null, { status: 503 });
      return Response.json(
        state === "public"
          ? {
              available: true,
              title: 'Published <report> & "review"',
              description: "Published summary",
              imageUrl:
                "https://api.okou.ai/api/artifact-og/image?kind=reference&id=abc123abcd&version=one",
              url: "https://app.okou.ai/artifacts/abc123abcd.html",
            }
          : { available: false },
      );
    },
  );
  const response = await artifactWorker.fetch(
    new Request(
      "https://app.okou.ai/artifacts/abc123abcd.html?tracking=private",
      {
        headers: {
          Cookie: "owner-session",
          Authorization: "Bearer owner-token",
        },
      },
    ),
    assetEnvironment(),
  );
  const html = await response.text();
  assert.equal(response.status, 200);
  assert.equal(response.headers.get("Cache-Control"), "private, no-store");
  assert.equal(response.headers.get("Referrer-Policy"), "no-referrer");
  assert.doesNotMatch(html, /tracking=private/u);
  assert.ok(html.indexOf('property="og:image"') < html.indexOf("</head>"));
  assert.ok(html.includes('type="module"'));
  assert.equal(
    metaContent(html, "property", "og:title"),
    state === "public"
      ? "Published &lt;report&gt; &amp; &quot;review&quot;"
      : okouTitle,
  );
  assert.equal(
    metaContent(html, "property", "og:url"),
    state === "public"
      ? "https://app.okou.ai/artifacts/abc123abcd.html"
      : "https://app.okou.ai/",
  );
  if (state !== "public") {
    assert.equal(metaContent(html, "property", "og:image"), okouBrandImage);
    assert.equal(metaContent(html, "name", "twitter:image"), okouBrandImage);
    assert.equal(
      metaContent(html, "property", "og:description"),
      okouDescription,
    );
    assert.doesNotMatch(html, /artifact-og\/image|Shared artifact/u);
  }
}

const diagnosticSha = "0123456789abcdef0123456789abcdef01234567";
const diagnosticMeta = `<meta name="okou-app-git-commit-sha" content="${diagnosticSha}">`;
const diagnosticHtml = `<!doctype html><html><head>${diagnosticMeta}</head><body></body></html>`;
assert.equal(previewBuildSha(diagnosticHtml), diagnosticSha);
assert.equal(
  previewBuildSha(
    `<head><meta content='${diagnosticSha}' name='okou-app-git-commit-sha'></head>`,
  ),
  diagnosticSha,
);
assert.equal(
  previewBuildSha(
    `<head><!--${diagnosticMeta}--><script>const text = '${diagnosticMeta}';</script><title>${diagnosticMeta}</title>${diagnosticMeta}</head>`,
  ),
  diagnosticSha,
);
for (const html of [
  `<head></head><body>${diagnosticMeta}</body>`,
  `<head><!--${diagnosticMeta}--></head>`,
  `<head><script>${diagnosticMeta}</script></head>`,
  `<head><style>${diagnosticMeta}</style></head>`,
  `<head><noscript>${diagnosticMeta}</noscript></head>`,
  `<head><div>${diagnosticMeta}</div></head>`,
  `<head>${diagnosticMeta}${diagnosticMeta}</head>`,
  `<head>${diagnosticMeta.replace("content=", 'content="duplicate" content=')}</head>`,
  `<head>${diagnosticMeta.replace("name=", 'name="other" name=')}</head>`,
  `<head>${diagnosticMeta.replace(diagnosticSha, diagnosticSha.toUpperCase())}</head>`,
  `<head>${diagnosticMeta.replace(diagnosticSha, "")}</head>`,
  `<head>${diagnosticMeta.replace(`"${diagnosticSha}"`, diagnosticSha)}</head>`,
  `<head>${diagnosticMeta.replace("okou-app", "okou&#45;app")}</head>`,
  `<head><script>${diagnosticMeta}</head>`,
]) {
  assert.equal(previewBuildSha(html), undefined);
}

const diagnosticUrl =
  "https://pr-39515-app-okou-app-preview.vm0.workers.dev/sign-in";
function diagnosticRequest(url = diagnosticUrl, options = {}) {
  return new Request(url, {
    headers: {
      "sec-fetch-mode": "navigate",
      "sec-fetch-dest": "document",
      "sec-fetch-site": "none",
    },
    ...options,
  });
}

// The wrapper must leave transfer ownership with its caller, even before data exists.
{
  let controller;
  let cancelled;
  const body = new ReadableStream({
    start(value) {
      controller = value;
    },
    cancel(reason) {
      cancelled = reason;
    },
  });
  const response = new Response(body, {
    headers: {
      "content-type": "text/html",
      "cache-control": "private",
      "x-existing": "retained",
    },
  });
  const request = diagnosticRequest();
  const env = { identity: "env" };
  const context = { identity: "context" };
  const delegate = {
    async fetch(actualRequest, actualEnv, actualContext) {
      assert.equal(this, delegate);
      assert.equal(actualRequest, request);
      assert.equal(actualEnv, env);
      assert.equal(actualContext, context);
      return response;
    },
  };
  const result = await withPreviewBuildIdentity(delegate, diagnosticHtml).fetch(
    request,
    env,
    context,
  );
  assert.equal(result, response);
  assert.equal(result.body, body);
  assert.equal(result.bodyUsed, false);
  assert.equal(body.locked, false);
  assert.equal(result.status, 200);
  assert.deepEqual(
    [...result.headers],
    [
      ["cache-control", "private"],
      ["content-type", "text/html"],
      ["x-existing", "retained"],
      ["x-okou-preview-build-sha", diagnosticSha],
    ],
  );
  const reader = result.body.getReader();
  controller.enqueue(new TextEncoder().encode("delayed chunk"));
  assert.deepEqual(await reader.read(), {
    done: false,
    value: new TextEncoder().encode("delayed chunk"),
  });
  const reason = new Error("caller cancellation");
  await reader.cancel(reason);
  assert.equal(cancelled, reason);
}
{
  let controller;
  const body = new ReadableStream({
    start(value) {
      controller = value;
    },
  });
  const response = new Response(body, {
    headers: { "content-type": "text/html" },
  });
  const result = await withPreviewBuildIdentity(
    {
      fetch: async () => {
        return response;
      },
    },
    diagnosticHtml,
  ).fetch(diagnosticRequest());
  const failure = new Error("stream failure");
  controller.error(failure);
  await assert.rejects(
    () => {
      return result.text();
    },
    (error) => {
      return error === failure;
    },
  );
  const rejection = new Error("delegate rejection");
  await assert.rejects(
    () => {
      return withPreviewBuildIdentity(
        {
          fetch: async () => {
            throw rejection;
          },
        },
        diagnosticHtml,
      ).fetch(diagnosticRequest());
    },
    (error) => {
      return error === rejection;
    },
  );
}
for (const request of [
  diagnosticRequest(diagnosticUrl, { method: "HEAD" }),
  diagnosticRequest(diagnosticUrl, {
    headers: { "sec-fetch-mode": "navigate", "sec-fetch-dest": "iframe" },
  }),
  diagnosticRequest(diagnosticUrl, {
    headers: { "sec-fetch-mode": "cors", "sec-fetch-dest": "empty" },
  }),
  diagnosticRequest(diagnosticUrl.replace("https:", "http:")),
  diagnosticRequest(diagnosticUrl.replace("/sign-in", "/other")),
  diagnosticRequest(diagnosticUrl.replace("workers.dev/", "workers.dev:8443/")),
  diagnosticRequest("https://app.okou.ai/sign-in"),
  diagnosticRequest("https://staging.okou.ai/sign-in"),
]) {
  const response = new Response("same body", {
    headers: { "content-type": "text/html" },
  });
  assert.equal(
    await withPreviewBuildIdentity(
      {
        fetch: async () => {
          return response;
        },
      },
      diagnosticHtml,
    ).fetch(request),
    response,
  );
  assert.equal(response.headers.has("x-okou-preview-build-sha"), false);
  assert.equal(await response.text(), "same body");
}
for (const response of [
  new Response("not html", { headers: { "content-type": "text/plain" } }),
  new Response("error", {
    status: 500,
    headers: { "content-type": "text/html" },
  }),
  Response.redirect(diagnosticUrl),
]) {
  const result = await withPreviewBuildIdentity(
    {
      fetch: async () => {
        return response;
      },
    },
    diagnosticHtml,
  ).fetch(diagnosticRequest());
  assert.equal(result, response);
  assert.equal(result.headers.has("x-okou-preview-build-sha"), false);
}
for (const url of [diagnosticUrl, "https://app.okou.ai/sign-in"]) {
  const response = await embeddedWorker.fetch(diagnosticRequest(url), {});
  assert.equal(response.headers.has("x-okou-preview-build-sha"), false);
  await response.body.cancel();
}
// Gateway requests reach the exact Worker alias but must serve the bound public
// origin. Direct aliases remain useful for diagnostics without public-origin auth.
for (const identity of ["pr-25304", "staging"]) {
  const publicOrigin = `https://${identity}-app.omby.ai`;
  const aliasOrigin = `https://${identity}-app-okou-app-preview.vm0.workers.dev`;
  const env = {
    ...edgePreviewEnvironment,
    APP_PREVIEW_ORIGIN: publicOrigin,
    CLERK_EDGE_AUTHORIZED_PARTY: publicOrigin,
  };
  const navigationHeaders = {
    "sec-fetch-mode": "navigate",
    "sec-fetch-dest": "document",
    "x-forwarded-host": `${identity}-app.omby.ai`,
    "x-forwarded-proto": "https",
    Cookie: "__session=public-preview-session",
  };
  const apiRequests = [];
  const publicWorker = withPreviewBuildIdentity(
    workerModule.createWorker(
      embeddedShell,
      () => {
        return {
          authenticateRequest(request, options) {
            assert.equal(request.url, `${publicOrigin}/sign-in?next=%2Fchats`);
            assert.equal(
              request.headers.get("host"),
              new URL(publicOrigin).host,
            );
            assert.equal(request.headers.get("x-forwarded-host"), null);
            assert.equal(request.headers.get("x-forwarded-proto"), null);
            assert.deepEqual(options.authorizedParties, [publicOrigin]);
            return Promise.resolve({
              headers: new Headers(),
              isAuthenticated: true,
              toAuth() {
                return {
                  userId: "user_public_preview",
                  sessionId: "sess_public_preview",
                  orgId: "org_public_preview",
                };
              },
            });
          },
        };
      },
      (url, options) => {
        apiRequests.push({ url: new URL(url), headers: options.headers });
        return Promise.resolve(
          Response.json(
            new URL(url).pathname === "/api/bootstrap"
              ? { ...bootstrapBody, org: { publicPreview: true } }
              : { publicPreview: true },
          ),
        );
      },
    ),
    diagnosticHtml,
  );
  const forwardedResponse = await publicWorker.fetch(
    new Request(`${aliasOrigin}/sign-in?next=%2Fchats`, {
      headers: navigationHeaders,
    }),
    env,
  );
  assert.equal(forwardedResponse.status, 200);
  assert.equal(
    forwardedResponse.headers.get("x-okou-preview-build-sha"),
    diagnosticSha,
  );
  const html = await forwardedResponse.text();
  for (const asset of [
    "index-Test1234.js",
    "index-Test1234.css",
    "vendor-Test1234.js",
  ]) {
    assert.ok(html.includes(`${publicOrigin}/okou-app/assets/${asset}`));
  }
  if (identity.startsWith("pr-")) {
    assert.deepEqual(clerkEdgeSessionJson(html), {
      userId: "user_public_preview",
      sessionId: "sess_public_preview",
    });
    assert.equal(apiRequests.length, 4);
    for (const { url, headers } of apiRequests) {
      assert.equal(url.origin, `https://${identity}-api.omby.ai`);
      assert.equal(headers.get("Origin"), publicOrigin);
      assert.equal(headers.get("Cookie"), "__session=public-preview-session");
    }
    assert.deepEqual(prefetchedApiJson(html, "/api/org"), {
      publicPreview: true,
    });
  }

  const directResponse = await publicWorker.fetch(
    diagnosticRequest(`${aliasOrigin}/sign-in`),
    env,
  );
  assert.equal(
    directResponse.headers.get("x-okou-preview-build-sha"),
    diagnosticSha,
  );
  const directHtml = await directResponse.text();
  assert.ok(
    directHtml.includes(`${aliasOrigin}/okou-app/assets/index-Test1234.js`),
  );
  assert.doesNotMatch(directHtml, /okou-clerk-edge-session/u);
}

// Untrusted forwarding must not change the serving origin or grant Clerk auth.
// These are live trust-boundary cases, not retired behavior assertions.
for (const scenario of [
  { origin: edgePreviewOrigin, forwardedHost: "pr-25305-app.omby.ai" },
  { origin: edgePreviewOrigin, forwardedHost: "app.okou.ai" },
  { origin: edgePreviewOrigin, forwardedHost: "unrelated.example" },
  {
    origin: edgePreviewOrigin,
    forwardedHost: "pr-25304-app.omby.ai, unrelated.example",
  },
  {
    origin: edgePreviewOrigin,
    forwardedHost: "pr-25304-app.omby.ai",
    proto: "http",
  },
  {
    origin: edgePreviewOrigin,
    forwardedHost: "pr-25304-app.omby.ai",
    binding: undefined,
  },
  {
    origin: "https://pr-25305-app-okou-app-preview.vm0.workers.dev",
    forwardedHost: "pr-25304-app.omby.ai",
  },
  {
    origin: "https://staging-app-okou-app-preview.vm0.workers.dev",
    forwardedHost: "pr-25304-app.omby.ai",
  },
  {
    origin: "https://unrelated.example",
    forwardedHost: "pr-25304-app.omby.ai",
  },
]) {
  const env = {
    ...edgePreviewEnvironment,
    APP_PREVIEW_ORIGIN: Object.hasOwn(scenario, "binding")
      ? scenario.binding
      : "https://pr-25304-app.omby.ai",
    CLERK_EDGE_AUTHORIZED_PARTY: "https://pr-25304-app.omby.ai",
  };
  const response = await withPreviewBuildIdentity(
    guardedEdgeWorker,
    diagnosticHtml,
  ).fetch(
    new Request(`${scenario.origin}/sign-in`, {
      headers: {
        "x-forwarded-host": scenario.forwardedHost,
        "x-forwarded-proto": scenario.proto ?? "https",
        Forwarded: "host=pr-25304-app.omby.ai;proto=https",
      },
    }),
    env,
  );
  const html = await response.text();
  assert.doesNotMatch(html, /okou-clerk-edge-session/u);
  const assetOrigin = scenario.origin.endsWith(".workers.dev")
    ? scenario.origin
    : "https://static.okou.io";
  assert.ok(html.includes(`${assetOrigin}/okou-app/assets/index-Test1234.js`));
}
{
  const association = await worker.fetch(
    new Request("https://app.okou.ai/.well-known/apple-app-site-association"),
    {},
  );
  assert.equal(association.status, 200);
  assert.equal(association.headers.get("Content-Type"), "application/json");
  assert.deepEqual(await association.json(), {
    applinks: {
      details: [
        {
          appIDs: ["C5UWSXYB67.ai.okou.ios"],
          components: [
            { "/": "/native/connector-authorization" },
            {
              "/": "/connectors/tiktok/callback",
              "?": { state: "ios-https-v1:app-tiktok:*" },
            },
          ],
        },
      ],
    },
    webcredentials: { apps: ["C5UWSXYB67.ai.okou.ios"] },
  });
  const assetLinks = await worker.fetch(
    new Request("https://app.okou.ai/.well-known/assetlinks.json"),
    {},
  );
  assert.equal(assetLinks.status, 200);
  assert.equal(assetLinks.headers.get("Content-Type"), "application/json");
  assert.equal(assetLinks.headers.get("Cache-Control"), "public, max-age=3600");
  assert.deepEqual(await assetLinks.json(), [
    {
      relation: [
        "delegate_permission/common.handle_all_urls",
        "delegate_permission/common.get_login_creds",
      ],
      target: {
        namespace: "android_app",
        package_name: "ai.okou.android",
        sha256_cert_fingerprints: [
          "FA:3D:67:27:D9:03:07:2B:35:2F:CA:62:1F:BC:4F:21:8B:20:4A:DC:6E:F7:DE:D2:A1:5F:23:B1:2C:31:C9:F1",
        ],
      },
    },
  ]);
  const assetLinksHead = await worker.fetch(
    new Request("https://app.okou.ai/.well-known/assetlinks.json", {
      method: "HEAD",
    }),
    {},
  );
  assert.equal(assetLinksHead.status, 200);
  assert.equal(assetLinksHead.headers.get("Content-Type"), "application/json");
  assert.equal(await assetLinksHead.text(), "");
  const assetLinksPost = await worker.fetch(
    new Request("https://app.okou.ai/.well-known/assetlinks.json", {
      method: "POST",
    }),
    {},
  );
  assert.equal(assetLinksPost.status, 405);
  assert.equal(assetLinksPost.headers.get("Allow"), "GET, HEAD");
  const id = "11111111-2222-4333-8444-555555555555";
  const recovery = await worker.fetch(
    new Request(
      `https://app.okou.ai/native/connector-authorization?attemptId=${id}`,
    ),
    {},
  );
  assert.equal(recovery.status, 200);
  assert.equal(recovery.headers.get("Cache-Control"), "no-store");
  assert.equal(recovery.headers.get("Referrer-Policy"), "no-referrer");
  const html = await recovery.text();
  assert.ok(
    html.includes(`href="ai.okou.ios://connector-authorization/${id}"`),
  );
  assert.doesNotMatch(html, /connected|access_token|refresh_token|<script/iu);
  const iosExplicit = await worker.fetch(
    new Request(
      `https://app.okou.ai/native/connector-authorization?attemptId=${id}&platform=ios`,
    ),
    {},
  );
  assert.equal(iosExplicit.status, 200);
  assert.ok(
    (await iosExplicit.text()).includes(
      `href="ai.okou.ios://connector-authorization/${id}"`,
    ),
  );
  const androidRecovery = await worker.fetch(
    new Request(
      `https://app.okou.ai/native/connector-authorization?attemptId=${id}&platform=android`,
    ),
    {},
  );
  assert.equal(androidRecovery.status, 200);
  assert.equal(androidRecovery.headers.get("Cache-Control"), "no-store");
  assert.equal(androidRecovery.headers.get("Referrer-Policy"), "no-referrer");
  const androidHtml = await androidRecovery.text();
  assert.ok(
    androidHtml.includes(
      `href="ai.okou.android://connector-authorization/${id}"`,
    ),
  );
  assert.doesNotMatch(
    androidHtml,
    /connected|access_token|refresh_token|<script/iu,
  );
  for (const query of [
    "attemptId=bad",
    `attemptId=${id}&attemptId=${id}`,
    `attemptId=${id}&platform=web`,
    `attemptId=${id}&platform=android&platform=ios`,
    `attemptId=${id}&platform=android&returnUrl=https://evil.invalid`,
    `attemptId=${id}&returnUrl=https://evil.invalid`,
  ]) {
    const invalid = await worker.fetch(
      new Request(
        `https://app.okou.ai/native/connector-authorization?${query}`,
      ),
      {},
    );
    assert.equal(invalid.status, 400);
    assert.equal(invalid.headers.get("Location"), null);
  }

  for (const scenario of [
    {
      requestUrl:
        "https://app.okou.ai/connectors/strava/callback?code=abc&state=ios-https-v1:deadbeef",
      expectedLocation:
        "https://api.okou.ai/api/connectors/strava/callback?code=abc&state=ios-https-v1:deadbeef",
    },
    {
      requestUrl:
        "https://app.okou.ai/connectors/gmail/callback?code=abc&state=android-https-v1:deadbeef&scope=read%20write",
      expectedLocation:
        "https://api.okou.ai/api/connectors/gmail/callback?code=abc&state=android-https-v1:deadbeef&scope=read%20write",
    },
    {
      requestUrl:
        "https://app.okou.ai/connectors/GitHub/callback?code=abc&state=android-https-v1:deadbeef",
      expectedLocation:
        "https://api.okou.ai/api/connectors/github/callback?code=abc&state=android-https-v1:deadbeef",
    },
    {
      requestUrl:
        "https://app.okou.ai/connectors/custom/callback?code=abc&state=android-https-v1:deadbeef&iss=https%3A%2F%2Fauth.example.com",
      expectedLocation:
        "https://api.okou.ai/api/custom-connectors/oauth2/callback?code=abc&state=android-https-v1:deadbeef&iss=https%3A%2F%2Fauth.example.com",
    },
    {
      requestUrl:
        "https://staging-app.omby.ai/connectors/github/callback?error=access_denied&state=android-https-v1:deadbeef",
      expectedLocation:
        "https://staging-api.omby.ai/api/connectors/github/callback?error=access_denied&state=android-https-v1:deadbeef",
    },
  ]) {
    const redirected = await worker.fetch(new Request(scenario.requestUrl), {});
    assert.equal(redirected.status, 307);
    assert.equal(redirected.headers.get("Location"), scenario.expectedLocation);
    assert.equal(redirected.headers.get("Cache-Control"), "no-store");
    assert.equal(redirected.headers.get("CDN-Cache-Control"), "no-store");
    assert.equal(
      redirected.headers.get("Cloudflare-CDN-Cache-Control"),
      "no-store",
    );
    assert.equal(redirected.headers.get("Referrer-Policy"), "no-referrer");
    assert.equal(redirected.headers.get("X-Robots-Tag"), "noindex, nofollow");
    assert.equal(await redirected.text(), "");
  }

  const copperAndroidPost = await worker.fetch(
    new Request("https://app.okou.ai/connectors/copper/callback", {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new globalThis.URLSearchParams({
        code: "copper-code",
        state: "android-https-v1:deadbeef",
      }),
    }),
    {},
  );
  assert.equal(copperAndroidPost.status, 303);
  const copperAndroidGet = await worker.fetch(
    new Request(copperAndroidPost.headers.get("Location")),
    {},
  );
  assert.equal(copperAndroidGet.status, 307);
  assert.equal(
    copperAndroidGet.headers.get("Location"),
    "https://api.okou.ai/api/connectors/copper/callback?code=copper-code&state=android-https-v1%3Adeadbeef",
  );
  assert.equal(copperAndroidGet.headers.get("Referrer-Policy"), "no-referrer");

  const androidCallbackHead = await worker.fetch(
    new Request(
      "https://app.okou.ai/connectors/gmail/callback?code=abc&state=android-https-v1:deadbeef",
      { method: "HEAD" },
    ),
    {},
  );
  assert.equal(androidCallbackHead.status, 200);
  assert.equal(androidCallbackHead.headers.get("Location"), null);
  assert.equal(androidCallbackHead.headers.get("Cache-Control"), "no-store");
  assert.equal(
    androidCallbackHead.headers.get("Referrer-Policy"),
    "no-referrer",
  );
  assert.equal(await androidCallbackHead.text(), "");

  const androidCallbackPost = await worker.fetch(
    new Request(
      "https://app.okou.ai/connectors/gmail/callback?state=android-https-v1:deadbeef",
      { method: "POST" },
    ),
    {},
  );
  assert.equal(androidCallbackPost.status, 405);
  assert.equal(androidCallbackPost.headers.get("Location"), null);

  for (const passthroughUrl of [
    "https://app.okou.ai/connectors/gmail/callback?code=abc&state=web-state",
    "https://app.okou.ai/connectors/tiktok/callback?code=abc&state=ios-https-v1:app-tiktok:deadbeef",
    "https://app.okou.ai/connectors/gmail/callback?code=abc&state=android-https-v1:",
    "https://app.okou.ai/connectors/gmail/callback?code=abc&state=android-https-v1:a&state=android-https-v1:b",
    "https://app.okou.ai/connectors/slack/callback?integration=slack&code=abc&state=android-https-v1:deadbeef",
    "https://app.okou.ai/connectors/gmail/callback?code=abc&state=android-https-v1:deadbeef&responseMode=json",
    "https://app.okou.ai/connectors/link/callback?code=abc&state=android-https-v1:deadbeef",
    "https://app.okou.ai/connectors/feishu/callback?code=abc&state=android-https-v1:deadbeef",
    "https://app.okou.ai/connectors/automatic/callback?code=abc&state=android-https-v1:deadbeef",
    "https://app.okou.ai/connectors/gmail/callback/success?state=android-https-v1:deadbeef",
    "https://app.okou.ai/connectors/custom/callback/error?state=android-https-v1:deadbeef",
    "https://app.okou.ai/connectors/-bad/callback?code=abc&state=android-https-v1:deadbeef",
    `https://app.okou.ai/connectors/${"a".repeat(65)}/callback?code=abc&state=android-https-v1:deadbeef`,
    "https://pr-42-app.omby.ai/connectors/gmail/callback?code=abc&state=android-https-v1:deadbeef",
    "http://app.okou.ai/connectors/gmail/callback?code=abc&state=android-https-v1:deadbeef",
    "https://app.okou.ai:8443/connectors/gmail/callback?code=abc&state=android-https-v1:deadbeef",
  ]) {
    const passthrough = await worker.fetch(new Request(passthroughUrl), {});
    assert.equal(passthrough.status, 200, passthroughUrl);
    assert.equal(passthrough.headers.get("Location"), null, passthroughUrl);
  }
}
const formId = "12345678-aaaa-4444-bbbb-123456789abc";
function chatFormUrl(payload) {
  return (
    "/elicitation/" +
    formId +
    "?threadId=" +
    formId +
    "&payload=" +
    Buffer.from(JSON.stringify({ v: 1, ...payload })).toString("base64url")
  );
}
const question = chatFormUrl({
  message: "Name",
  requestedSchema: { type: "object", properties: { name: { type: "string" } } },
});
assert.equal(
  (await worker.fetch(new Request("https://app.okou.ai" + question), {}))
    .status,
  200,
);

for (const method of ["GET", "HEAD"]) {
  for (const path of [
    "/actions/" + formId,
    "/connectors?scope=remote-control&remoteDevice=" + formId,
    "/settings/slack?w=team&u=user&c=channel&t=123",
    "/settings/teams?tenantId=tenant&teamsUserId=user",
    "/settings/telegram?tgUser=42&ts=123&sig=signature",
    "/connectors/gmail/callback?state=state&code=code",
    "/chats/" + formId + "?eventId=" + formId,
    question,
  ]) {
    const response = await worker.fetch(
      new Request("https://app.okou.ai" + path, { method }),
      {},
    );
    assert.equal(response.status, 200, path);
  }
  for (const path of [
    chatFormUrl({ confirmation: "member" }),
    ...[
      "gmail",
      "google-workspace-calendar-mcp",
      "google-workspace-people-mcp",
    ].flatMap((source) => {
      return ["decision", "approval_choice"].map((field) => {
        return chatFormUrl({
          source,
          message: "Review this request",
          requestedSchema: {
            type: "object",
            properties: { [field]: { type: "string" } },
          },
        });
      });
    }),
    "/remote/permissions/batch",
    "/connectors/github/authorize?threadId=ref",
    "/github/connect?callbackPrompt=ask",
    "/telegram/connect?threadId=old",
    "/computer-use/authorize/request",
    "/computer-use/shell/authorize/request",
    "/connectors/oauth/confirm?attemptId=abc",
    "/connectors/permissions",
    "/connectors/permissions/batch",
    "/connectors/gmail/reconnect/123",
    "/mail/drafts/batch",
    "/mail/drafts/id",
    "/browser/authorize/token",
    "/banking/access",
    "/subscriptions/a/reset",
    "/chats/id?remoteConnectionApproval=old",
    "/settings/slack?threadId=x&callbackPrompt=approve",
    "/actions",
    "/actions/invalid",
    "/elicitation",
    "/elicitation/" + formId + "?threadId=" + formId + "&payload=invalid",
    "/connectors/accounts/" + formId + "/member-approval",
    "/connectors/gmail/connect",
    "/connectors?scope=custom&callbackPrompt=legacy",
    "/settings/slack?w=one&w=two&u=U",
    "/settings/telegram?callbackPrompt=ask",
    "/settings/github?threadId=old",
    "/settings/teams?w=T&u=U",
    "/settings/agentphone?threadId=old",
    "/settings/email?threadId=old",
    "/settings/discord?threadId=old",
    "/settings/wechat?threadId=old",
    "/settings/whatsapp?threadId=old",
    "/settings/feishu?threadId=old",
    "/settings/lark?threadId=old",
    "/chats/" + formId + "?connectorAccountApproval=old",
    "/actions/12345678-aaaa-4444-bbbb-123456789abc?duration=always",
  ]) {
    for (const headers of [{}, { cookie: "__session=test" }]) {
      const response = await worker.fetch(
        new Request("https://app.okou.ai" + path, { method, headers }),
        {},
      );
      assert.equal(response.status, 404, path);
      assert.equal(response.headers.get("location"), null);
    }
  }
}

console.log("okou app worker tests passed");
