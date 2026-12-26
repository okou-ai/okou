import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import DOMPurify from "dompurify";

import { authenticatedWebFile } from "../message-url.ts";
import { fetchResource } from "../resource-fetch.ts";
import { createDeferredPromise } from "../../signals/utils.ts";
import { htmlPreviewBridge } from "./html-preview-bridge.ts";

export type CssTreeRuntime = Pick<
  typeof import("css-tree"),
  "generate" | "ident" | "parse" | "walk"
>;

/**
 * Load css-tree on demand so routes without html-preview blocks never download
 * or initialize its MDN CSS lexer during application startup.
 */
export async function loadCssTreeRuntime(): Promise<CssTreeRuntime> {
  const { generate, ident, parse, walk } = await import("css-tree");
  return { generate, ident, parse, walk };
}

export interface HtmlPreviewBlock {
  readonly html: string;
  readonly surface: "chat" | "report";
  readonly streaming: boolean;
}

interface HtmlPreviewTemplate {
  readonly hasContent: boolean;
  readonly html: string;
  readonly images: readonly string[];
}

const IMAGE_DATA_URL = /^data:image\/(?:png|jpeg|gif|webp|avif|svg\+xml)[;,]/iu;
const IMAGE_MIME = /^image\/(?:png|jpeg|gif|webp|avif|svg\+xml)(?:;|$)/iu;
const IMAGE_MAX_BYTES = 10 * 1024 * 1024;

/** Network access and executable content belong to the host, never the block. */
function imageReference(
  value: string,
  baseUrl: string,
  surface: HtmlPreviewBlock["surface"],
): string {
  if (IMAGE_DATA_URL.test(value)) {
    return value;
  }
  const url = new URL(value, new URL(baseUrl, location.href));
  if (!/^https?:$/u.test(url.protocol) || url.username || url.password) {
    throw new Error("HTML preview contains an unsupported image URL");
  }
  // The parent fetches these bytes before the frame CSP applies.
  if (
    surface === "chat" &&
    !parseArtifactReference(url.href, location.origin) &&
    !authenticatedWebFile(url.href)
  ) {
    throw new Error("Chat HTML images must be managed or embedded");
  }
  return url.href;
}

function rewriteCss(
  source: string,
  inline: boolean,
  image: (value: string) => string,
  cssTree: CssTreeRuntime,
): string {
  const ast = cssTree.parse(source, {
    context: inline ? "declarationList" : "stylesheet",
    parseCustomProperty: true,
  });
  cssTree.walk(ast, (node) => {
    // Container height units resolve against the viewport without a container.
    if (
      node.type === "Dimension" &&
      /^(?:[sld]?vh|[sld]?vb|[sld]?vmin|[sld]?vmax|cq(?:h|b|min|max))$/iu.test(
        cssTree.ident.decode(node.unit),
      )
    ) {
      throw new Error("HTML preview cannot depend on its own viewport height");
    }
    if (node.type === "Atrule") {
      const name = cssTree.ident.decode(node.name).toLowerCase();
      if (/^(?:import|font-face|namespace)$/u.test(name)) {
        throw new Error("HTML preview requires self-contained styles");
      }
      if (
        name === "media" &&
        node.prelude &&
        /\b(?:height|aspect-ratio|orientation)\b/iu.test(
          cssTree.ident.decode(cssTree.generate(node.prelude)),
        )
      ) {
        throw new Error(
          "HTML preview cannot depend on its own viewport height",
        );
      }
    }
    if (node.type === "Url" && !node.value.startsWith("#")) {
      node.value = image(node.value);
    }
  });
  return cssTree.generate(ast);
}

function rewriteLink(
  element: Element,
  baseUrl: string,
  surface: HtmlPreviewBlock["surface"],
): void {
  if (element.localName !== "a" && element.localName !== "area") {
    return;
  }
  const href =
    element.getAttribute("href") ?? element.getAttribute("xlink:href");
  element.removeAttribute("xlink:href");
  if (surface === "chat") {
    element.removeAttribute("href");
    element.removeAttribute("target");
    return;
  }
  if (!href || href.startsWith("#")) {
    if (href) {
      element.setAttribute("href", href);
    }
    element.removeAttribute("target");
    return;
  }
  const url = new URL(href, new URL(baseUrl, location.href));
  if (
    /^(?:https?:|mailto:|tel:)$/u.test(url.protocol) &&
    !url.username &&
    !url.password
  ) {
    element.setAttribute("href", url.href);
    element.setAttribute("target", "_blank");
    element.setAttribute("rel", "noopener noreferrer");
  } else {
    element.removeAttribute("href");
  }
}

function rewriteImages(
  element: Element,
  image: (value: string) => string,
): void {
  if (element.localName === "img") {
    const src = element.getAttribute("src");
    if (src) {
      element.setAttribute("src", image(src));
    }
    element.removeAttribute("loading");
  }
  if (element.namespaceURI !== "http://www.w3.org/2000/svg") {
    return;
  }
  for (const attribute of ["href", "xlink:href"]) {
    const value = element.getAttribute(attribute);
    if (!value || value.startsWith("#")) {
      continue;
    }
    if (element.localName === "image") {
      element.setAttribute(attribute, image(value));
    } else if (element.localName !== "a") {
      element.removeAttribute(attribute);
    }
  }
}

// Never paint a partial stylesheet or an incomplete vector. The sanitizer
// below still processes every revision, including the final unmodified source.
function streamingPrefix(source: string): string {
  let start = -1;
  let depth = 0;
  for (const match of source.matchAll(
    /<(\/?)(?:svg|style)(?=[\s/>])[^>]*>/giu,
  )) {
    if (match[1]) {
      depth = Math.max(0, depth - 1);
    } else if (!match[0].endsWith("/>")) {
      if (depth === 0) {
        start = match.index;
      }
      depth++;
    }
  }
  // Closing Markdown fence markers may themselves arrive in pieces.
  const prefix = depth ? source.slice(0, start) : source;
  return prefix.replace(/(?:^|\n) {0,3}(?:`{1,2}|~{1,2})$/u, "");
}

/** Called outside React render, once for each document's source revision. */
export function createHtmlPreviewTemplate(
  block: HtmlPreviewBlock,
  baseUrl: string,
  cssTree: CssTreeRuntime,
  replacements: ReadonlyMap<string, string> = new Map(),
  chatTheme?: "light" | "dark",
): HtmlPreviewTemplate {
  const source = block.streaming ? streamingPrefix(block.html) : block.html;
  const clean = DOMPurify.sanitize(source, {
    FORCE_BODY: true,
    USE_PROFILES: { html: true, svg: true, svgFilters: true },
    ADD_TAGS: ["style"],
    FORBID_TAGS: [
      "script",
      "iframe",
      "frame",
      "frameset",
      "object",
      "embed",
      "form",
      "input",
      "button",
      "select",
      "textarea",
      "link",
      "meta",
      "base",
      "foreignObject",
      "animate",
      "animateMotion",
      "animateTransform",
      "set",
      "audio",
      "video",
      "source",
      "track",
    ],
    FORBID_ATTR: ["srcset", "ping", "autofocus", "contenteditable", "is"],
  });
  const document = new DOMParser().parseFromString(clean, "text/html");
  // The assembled document gets no author-owned browsing or execution surfaces,
  // including empty elements left by a parser's HTML error recovery.
  for (const element of document.querySelectorAll(
    "script,iframe,frame,frameset,object,embed,form,input,button,select,textarea,link,meta,base,foreignObject,animate,animateMotion,animateTransform,set,audio,video,source,track",
  )) {
    element.remove();
  }
  const images = new Set<string>();
  const image = (value: string): string => {
    if (block.streaming) {
      return "data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==";
    }
    const reference = imageReference(value, baseUrl, block.surface);
    images.add(reference);
    return replacements.get(reference) ?? reference;
  };
  for (const element of document.querySelectorAll("*")) {
    // Even data URLs must not introduce a second browsing context.
    for (const name of element.getAttributeNames()) {
      if (/^on/iu.test(name)) {
        element.removeAttribute(name);
      }
    }
    rewriteImages(element, image);
    rewriteLink(element, baseUrl, block.surface);
    const style = element.getAttribute("style");
    if (style) {
      element.setAttribute("style", rewriteCss(style, true, image, cssTree));
    }
    // SVG presentation attributes can also load paint servers.
    for (const attribute of ["fill", "stroke", "filter", "clip-path", "mask"]) {
      const value = element.getAttribute(attribute);
      if (value?.includes("url(")) {
        const rewritten = rewriteCss(
          `${attribute}:${value}`,
          true,
          image,
          cssTree,
        );
        element.setAttribute(
          attribute,
          rewritten.slice(rewritten.indexOf(":") + 1),
        );
      }
    }
  }
  const styles = Array.from(document.querySelectorAll("style"), (style) => {
    const css = rewriteCss(style.textContent, false, image, cssTree);
    style.remove();
    // A CSS string must never terminate the application-owned style element.
    return css.replaceAll("<", String.raw`\3c `);
  }).join("\n");
  const body = document.body.innerHTML;
  // A mismatched iframe scheme makes browsers paint an opaque canvas.
  const scheme = chatTheme ? `html{color-scheme:${chatTheme}}` : "";
  const colors = chatTheme
    ? "color:CanvasText;background:transparent"
    : "color:#202124;background:white";
  const csp =
    "default-src 'none'; script-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src 'none'; connect-src 'none'; base-uri 'none'; form-action 'none'";
  return {
    hasContent: body.trim().length > 0,
    images: [...images],
    // The first layer's !important rules outrank authored stylesheets, keeping
    // the measured root content-sized so percentages never reach the viewport.
    html: `<!doctype html><html><head><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="${csp}"><style>@layer{html,body,body>main{position:static!important;writing-mode:horizontal-tb!important;height:auto!important;min-height:0!important;max-height:none!important}}${scheme}html,body{margin:0;padding:0}body{font:16px/1.6 system-ui,sans-serif;${colors}}body>main{display:flow-root;overflow-wrap:anywhere}img,svg{max-width:100%}*{box-sizing:border-box;animation:none!important;transition:none!important}${styles}</style></head><body><main>${body}</main></body></html>`,
  };
}

/** Only the host-owned measurement bridge gets a nonce; authored scripts stay forbidden. */
export function htmlPreviewWithBridge(
  html: string,
  session: string,
  parentOrigin: string,
  block: HtmlPreviewBlock,
): string {
  const document = new DOMParser().parseFromString(html, "text/html");
  const csp = document.head.querySelector<HTMLMetaElement>(
    'meta[http-equiv="Content-Security-Policy"]',
  );
  if (!csp) {
    throw new Error("HTML preview security policy is missing");
  }
  csp.content = csp.content.replace(
    "script-src 'none'",
    `script-src 'nonce-${session}'`,
  );
  const targetOrigin = /^https?:\/\//u.test(parentOrigin) ? parentOrigin : "*";
  // Serialize the trusted nonce explicitly: DOM nonce hiding can omit a nonce
  // property when an inert script element is serialized through outerHTML.
  const scriptSource = htmlPreviewBridge.replace(
    /<\/script/giu,
    String.raw`<\/script`,
  );
  const bridge = `<script type="module" nonce="${session}" data-session="${session}" data-surface="${block.surface}" data-streaming="${block.streaming}" data-target-origin="${encodeURIComponent(targetOrigin)}">${scriptSource}</script>`;
  return `<!doctype html><html><head>${document.head.innerHTML}</head><body>${document.body.innerHTML}${bridge}</body></html>`;
}

/** Embed authorized bytes so a sandbox cannot make independent network requests. */
export async function htmlPreviewImageData(
  url: string,
  signal: AbortSignal,
): Promise<string> {
  if (IMAGE_DATA_URL.test(url)) {
    return url;
  }
  const response = await fetchResource(
    url,
    {
      mode: "cors",
      referrerPolicy: "no-referrer",
    },
    signal,
  );
  signal.throwIfAborted();
  if (
    !response.ok ||
    !IMAGE_MIME.test(response.headers.get("content-type") ?? "")
  ) {
    throw new Error("HTML preview image could not be loaded");
  }
  const reader = response.body?.getReader();
  if (!reader) {
    throw new Error("HTML preview image is empty");
  }
  const chunks: Uint8Array<ArrayBuffer>[] = [];
  let size = 0;
  const read = async () => {
    for (;;) {
      const { done, value } = await reader.read();
      signal.throwIfAborted();
      if (done) {
        break;
      }
      size += value.byteLength;
      if (size > IMAGE_MAX_BYTES) {
        await reader.cancel();
        throw new Error("HTML preview image is too large");
      }
      chunks.push(value);
    }
  };
  await read().finally(() => {
    reader.releaseLock();
  });
  signal.throwIfAborted();
  const blob = new Blob(chunks, {
    type: response.headers.get("content-type") ?? "",
  });
  const loaded = createDeferredPromise<string>({ rejection: "owner" }, signal);
  const fileReader = new FileReader();
  const abort = () => {
    return fileReader.abort();
  };
  signal.addEventListener("abort", abort, { once: true });
  fileReader.addEventListener(
    "load",
    () => {
      if (!loaded.settled() && typeof fileReader.result === "string") {
        loaded.resolve(fileReader.result);
      }
    },
    { once: true, signal },
  );
  fileReader.addEventListener(
    "error",
    () => {
      if (!loaded.settled()) {
        loaded.reject(fileReader.error);
      }
    },
    { once: true, signal },
  );
  fileReader.readAsDataURL(blob);
  const data = await loaded.promise.finally(() => {
    signal.removeEventListener("abort", abort);
  });
  signal.throwIfAborted();
  return data;
}

/** Native load events and the caller's cancellation own this finite operation. */
export async function loadHtmlPreviewFrame(
  frame: HTMLIFrameElement,
  html: string,
  signal: AbortSignal,
): Promise<HTMLElement> {
  const loaded = createDeferredPromise<void>({ rejection: "owner" }, signal);
  const onLoad = () => {
    // Mounting can also finish the initial about:blank load. Only the owned
    // srcdoc's wrapper establishes the document needed by the operation.
    if (frame.contentDocument?.body.firstElementChild?.localName !== "main") {
      return;
    }
    frame.removeEventListener("load", onLoad);
    if (!loaded.settled()) {
      loaded.resolve();
    }
  };
  frame.addEventListener("load", onLoad, { signal });
  frame.srcdoc = html;
  await loaded.promise;
  signal.throwIfAborted();
  const document = frame.contentDocument;
  const root = document?.body.firstElementChild;
  if (!document || !root || root.localName !== "main") {
    throw new Error("HTML preview document is unavailable");
  }
  await Promise.all(
    Array.from(document.querySelectorAll("img"), async (image) => {
      await image.decode();
      signal.throwIfAborted();
    }),
  );
  await document.fonts?.ready;
  signal.throwIfAborted();
  return root as HTMLElement;
}

export function measureHtmlPreviewFrame(frame: HTMLIFrameElement): void {
  const root = frame.contentDocument?.body.firstElementChild;
  if (root) {
    const height = Math.ceil(root.getBoundingClientRect().height);
    const next = String(Math.max(1, height));
    if (frame.height !== next) {
      frame.height = next;
    }
  }
}
