import assert from "node:assert/strict";
import { mkdtemp, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";
import test from "node:test";
import {
  clearTimeout as nodeClearTimeout,
  setTimeout as nodeSetTimeout,
} from "node:timers";
import { scheduler } from "node:timers/promises";
import { URL } from "node:url";
import { createContext, runInContext, runInNewContext } from "node:vm";

import { build, loadConfigFromFile } from "vite";
import { getDocument } from "pdfjs-dist/legacy/build/pdf.mjs";
import type {
  DocumentExportWorkerReadyMessage,
  PdfWorkerRequest,
  PdfWorkerResponse,
} from "../src/lib/message-pdf/types.ts";

import { applicationResourcePriorityHtmlPlugin } from "./app-resource-priority-html.ts";
import {
  applicationBundleViolations as validateApplicationBundle,
  applicationJavaScriptBundlePlugin,
  isVendorModule,
  DESKTOP_WORKER_FILE_PATTERN,
  singleWorkerBundleViolations,
  singleWorkerJavaScriptBundlePlugin,
} from "./single-bundle.ts";
import { clerkUiAssetPlugin } from "./clerk-ui.ts";
import {
  MESSAGE_PDF_WORKER_FILE_PATTERN,
  MESSAGE_PDF_WORKER_LIMIT_BYTES,
} from "./message-pdf-worker.ts";
import { dependencyVendorChunks } from "./vendor-chunks.ts";
import {
  domGlobalUsageCounts,
  workerDomGlobalsMessage,
} from "./worker-dom-globals.ts";

const productionConfigPromise = loadConfigFromFile(
  { command: "build", mode: "production" },
  new URL("../vite.config.ts", import.meta.url).pathname,
);

await test("built runtime supports resource scopes and URLs with missing or native capabilities", async () => {
  const entryId = new URL("./browser-resource-fixture.ts", import.meta.url)
    .pathname;
  const polyfillPath = new URL("../src/polyfill.ts", import.meta.url).pathname;
  const result = await build({
    configFile: false,
    logLevel: "silent",
    plugins: [
      {
        name: "browser-resource-fixture",
        resolveId(id) {
          return id === entryId ? entryId : undefined;
        },
        load(id) {
          if (id !== entryId) {
            return undefined;
          }
          return `
            import ${JSON.stringify(polyfillPath)};
            export async function initialize(report) {
              using observer = {
                [Symbol.dispose]() { report("observer disconnected"); },
              };
              await using connection = {
                async [Symbol.asyncDispose]() {
                  await Promise.resolve();
                  report("connection closed");
                },
              };
              report("resources ready");
            }
          `;
        },
      },
    ],
    build: {
      write: false,
      lib: {
        entry: entryId,
        formats: ["iife"],
        name: "BrowserResourceFixture",
      },
    },
  });
  const bundle = Array.isArray(result) ? result[0] : result;
  assert.ok(bundle && "output" in bundle);
  const entry = bundle.output.find((output) => {
    return output.type === "chunk" && output.isEntry;
  });
  assert.ok(entry?.type === "chunk");

  // Use an isolated Symbol constructor: native well-known symbols cannot be
  // deleted from Node's global constructor to model older Safari runtimes.
  const missingSymbols = Object.assign(
    (description?: string) => {
      return Symbol(description);
    },
    { for: Symbol.for },
  );
  class MissingCanParseURL extends URL {}
  Object.defineProperty(MissingCanParseURL, "canParse", {
    value: undefined,
    writable: true,
    configurable: true,
  });
  for (const [symbol, url] of [
    [missingSymbols, MissingCanParseURL],
    [Symbol, URL],
  ] as const) {
    const events: string[] = [];
    const nativeDispose = Reflect.get(symbol, "dispose");
    const nativeAsyncDispose = Reflect.get(symbol, "asyncDispose");
    const nativeCanParse = url.canParse;
    await runInNewContext(
      `${entry.code}\nBrowserResourceFixture.initialize(report);`,
      {
        Symbol: symbol,
        URL: url,
        AbortSignal,
        report: (event: string) => {
          events.push(event);
        },
      },
    );
    assert.deepEqual(events, [
      "resources ready",
      "connection closed",
      "observer disconnected",
    ]);
    if (nativeDispose) {
      assert.equal(Reflect.get(symbol, "dispose"), nativeDispose);
    }
    if (nativeAsyncDispose) {
      assert.equal(Reflect.get(symbol, "asyncDispose"), nativeAsyncDispose);
    }
    if (nativeCanParse) {
      assert.equal(url.canParse, nativeCanParse);
    }
    assert.equal(url.canParse("wss://browser.example/debugger"), true);
    assert.equal(url.canParse("/page", "https://example.com"), true);
    assert.equal(url.canParse("https://exa%mple.com"), false);
    assert.equal(url.canParse("https://example.com:65536"), false);
    assert.equal(url.canParse("/page"), false);
    assert.equal(url.canParse("https://example.com", "invalid base"), false);
  }
});

async function assertPdfLinkAnnotation(
  blob: Blob,
  expectedUrl: string,
): Promise<void> {
  const pdf = getDocument({
    data: new Uint8Array(await blob.arrayBuffer()),
    useSystemFonts: false,
  });
  try {
    const document = await pdf.promise;
    const page = await document.getPage(1);
    const annotations: unknown[] = await page.getAnnotations();
    assert.equal(annotations.length, 1);
    const annotation = annotations[0];
    assert.ok(
      annotation && typeof annotation === "object" && "url" in annotation,
    );
    assert.equal(annotation.url, expectedUrl);
  } finally {
    await pdf.destroy();
  }
}

type WorkerListener = (event: MessageEvent<unknown>) => void | Promise<void>;

async function dispatchWorkerEvent(
  listeners: ReadonlyMap<string, WorkerListener>,
  event: MessageEvent<unknown>,
): Promise<void> {
  const listener = listeners.get(event.type);
  assert.ok(listener, `The built worker must listen for ${event.type}`);
  await listener(event);
}

function desktopWorkerClock() {
  const alarms = new Map<() => void, number>();
  let now = 0;
  return {
    globals: {
      performance: {
        now: () => {
          return now;
        },
      },
      setTimeout(callback: () => void, ms: number) {
        alarms.set(callback, now + ms);
        return callback;
      },
      clearTimeout(callback: () => void) {
        alarms.delete(callback);
      },
    },
    async advance(ms: number) {
      now += ms;
      for (const [callback, due] of alarms) {
        if (due <= now) {
          alarms.delete(callback);
          callback();
        }
      }
      // Finish the worker task and its promise continuations before the next frame.
      await scheduler.yield();
    },
  };
}

await test("desktop worker recovers a rejected frame, expires stalled recovery and allows slow legacy decodes", async () => {
  const result = await build({
    configFile: false,
    logLevel: "silent",
    build: {
      write: false,
      rolldownOptions: {
        input: new URL(
          "../src/lib/desktop/desktop-video-worker.ts",
          import.meta.url,
        ).pathname,
        output: { format: "iife" },
      },
    },
  });
  assert.ok("output" in result);
  const entry = result.output.find((file) => {
    return file.type === "chunk" && file.isEntry;
  });
  assert.ok(entry?.type === "chunk");
  for (const mode of ["legacy", "rejected", "stalled"]) {
    const feedback = mode !== "legacy";
    const messages: string[] = [];
    const listeners = new Map<string, WorkerListener>();
    const clock = desktopWorkerClock();
    const frame: { deliver?: () => void } = {};
    let rejectKey = mode === "rejected";
    const gl = new Proxy(
      {
        NO_ERROR: 0,
        getError() {
          return 0;
        },
      },
      {
        get(target, key) {
          return (
            Reflect.get(target, key) ??
            (() => {
              return true;
            })
          );
        },
      },
    );
    const surface = {
      getContext: () => {
        return gl;
      },
      addEventListener() {},
    };
    runInNewContext(entry.code, {
      DOMException,
      ...clock.globals,
      AbortController,
      AbortSignal,
      addEventListener: listeners.set.bind(listeners),
      postMessage: (status: string) => {
        return messages.push(status);
      },
      requestAnimationFrame: queueMicrotask,
      EncodedVideoChunk: class {},
      VideoDecoder: class {
        state = "configured";
        constructor(
          readonly callbacks: {
            output(frame: { timestamp: number; close(): void }): void;
          },
        ) {}
        configure() {}
        reset() {}
        decode() {
          if (rejectKey) {
            rejectKey = false;
            throw new DOMException("Missing IDR", "DataError");
          }
          frame.deliver = () => {
            this.callbacks.output({ timestamp: 1, close() {} });
          };
        }
      },
    });
    const send = async (data: unknown) => {
      try {
        await dispatchWorkerEvent(
          listeners,
          new MessageEvent("message", { data }),
        );
      } catch (error) {
        // Unhandled worker exceptions propagate to the parent unless canceled.
        const event = Object.assign(
          new MessageEvent("error", { cancelable: true }),
          { error },
        );
        await dispatchWorkerEvent(listeners, event);
        if (!event.defaultPrevented) {
          throw error;
        }
      }
    };
    await send({ surface, codec: 1, feedback });
    const key = { key: true, data: new ArrayBuffer(4) };
    if (mode === "stalled") {
      await send(key);
      await clock.advance(750);
      assert.deepEqual(messages, ["recover"]);
      await clock.advance(10_000);
      assert.deepEqual(messages, ["recover", "error"]);
      continue;
    }
    if (feedback) {
      await send(key);
      assert.deepEqual(messages, ["recover"]);
      await send({ resume: true });
    }
    await send(key);
    if (!feedback) {
      await clock.advance(850);
    }
    assert.ok(frame.deliver);
    frame.deliver();
    await clock.advance(10_000);
    assert.deepEqual(
      messages,
      feedback ? ["recover", "ack", "paint"] : ["ack", "paint"],
    );
  }
});

await test("built PDF worker renders and reports decode failures with missing or native APIs", async () => {
  const result = await build({
    configFile: false,
    logLevel: "silent",
    build: {
      write: false,
      rolldownOptions: {
        input: new URL(
          "../src/lib/message-pdf/message-pdf-worker.ts",
          import.meta.url,
        ).pathname,
        output: { format: "iife" },
      },
    },
  });
  assert.ok("output" in result);
  const entry = result.output.find((output) => {
    return output.type === "chunk" && output.isEntry;
  });
  assert.ok(entry?.type === "chunk");
  assert.ok(Buffer.byteLength(entry.code) <= MESSAGE_PDF_WORKER_LIMIT_BYTES);
  const font = async (filename: string) => {
    return Uint8Array.from(
      await readFile(
        new URL(
          `../test-fixtures/message-pdf-fonts/${filename}`,
          import.meta.url,
        ),
      ),
    ).buffer;
  };
  const request: PdfWorkerRequest = {
    baseUrl: "https://app.okou.ai/",
    tree: {
      type: "root",
      children: [
        {
          type: "element",
          tagName: "p",
          properties: {},
          children: [
            { type: "text", value: "Compatibility e\u0301 👩‍💻 " },
            {
              type: "element",
              tagName: "a",
              properties: { href: "https://example.com/reference" },
              children: [{ type: "text", value: "Reference" }],
            },
          ],
        },
      ],
    },
    assets: { images: new Map(), diagrams: new Map() },
    regularFont: await font("NotoSansCJKsc-Regular.otf"),
    boldFont: await font("NotoSansCJKsc-Bold.otf"),
    emojiFont: await font("noto-emoji-emoji-400-normal.woff"),
  };
  for (const native of [false, true]) {
    const workerIntl = runInNewContext("Intl") as typeof Intl;
    const nativeSegmenter = workerIntl.Segmenter;
    if (!native) {
      Reflect.deleteProperty(workerIntl, "Segmenter");
    }
    class WorkerURL extends URL {}
    Object.defineProperty(WorkerURL, "canParse", {
      configurable: true,
      writable: true,
      value: native ? URL.canParse : undefined,
    });
    const listeners = new Map<string, WorkerListener>();
    const delivery: {
      response?: PdfWorkerResponse | DocumentExportWorkerReadyMessage;
    } = {};
    const workerScope = createContext({
      Intl: workerIntl,
      URL: WorkerURL,
      Blob,
      AbortController,
      AbortSignal,
      DOMException,
      navigator: { userAgent: "Mozilla/5.0" },
      TextEncoder,
      TextDecoder,
      setTimeout: nodeSetTimeout,
      clearTimeout: nodeClearTimeout,
      queueMicrotask,
      atob,
      btoa,
      addEventListener(type: string, listener: WorkerListener) {
        listeners.set(type, listener);
      },
      postMessage(
        response: PdfWorkerResponse | DocumentExportWorkerReadyMessage,
      ) {
        delivery.response = response;
      },
    });
    runInContext("globalThis.self = globalThis", workerScope);
    runInContext(entry.code, workerScope);
    await dispatchWorkerEvent(
      listeners,
      new MessageEvent("message", { data: request }),
    );
    const response = delivery.response;
    assert.ok(response && "ok" in response && response.ok);
    assert.equal(response.blob.type, "application/pdf");
    await assertPdfLinkAnnotation(
      response.blob,
      "https://example.com/reference",
    );
    await dispatchWorkerEvent(listeners, new MessageEvent("messageerror"));
    assert.deepEqual(structuredClone(delivery.response), {
      ok: false,
      failure: "message_decode",
    });
    assert.deepEqual(
      Array.from(new workerIntl.Segmenter().segment("e\u0301👩‍💻"), (part) => {
        return part.segment;
      }),
      ["e\u0301", "👩‍💻"],
    );
    if (native) {
      assert.equal(workerIntl.Segmenter, nativeSegmenter);
      assert.equal(WorkerURL.canParse, URL.canParse);
    }
  }
});

const TERMINAL_MODULE = "/repo/node_modules/ghostty-web/dist/ghostty-web.js";
const MERMAID_MODULE = "/repo/packages/mermaid-lite/dist/mermaid.esm.min.mjs";
const CSS_TREE_MODULE = "/repo/node_modules/css-tree/lib/index.js";

await test("production build isolates the configured lazy dependencies", async () => {
  const loaded = await productionConfigPromise;

  assert.ok(loaded);
  const rolldownOptions = loaded.config.build?.rolldownOptions;
  assert.ok(rolldownOptions);
  const output = rolldownOptions.output;
  assert.ok(output && !Array.isArray(output));
  const codeSplitting = output.codeSplitting;
  assert.equal(typeof codeSplitting, "object");
  assert.ok(codeSplitting && typeof codeSplitting === "object");
  const groups = codeSplitting.groups;
  assert.ok(groups);
  assert.equal(groups.length, 5);
  assert.equal(codeSplitting.includeDependenciesRecursively, false);
  assert.equal(output.strictExecutionOrder, true);
  assert.equal(rolldownOptions.preserveEntrySignatures, false);
  const vendorGroup = groups[1];
  const mermaidGroup = groups[4];
  assert.equal(
    isVendorModule("/repo/node_modules/katex/dist/katex.mjs"),
    false,
  );
  assert.equal(isVendorModule(TERMINAL_MODULE), false);
  assert.equal(isVendorModule(MERMAID_MODULE), false);
  assert.equal(isVendorModule(CSS_TREE_MODULE), false);
  assert.equal(
    isVendorModule("/repo/node_modules/source-map-js/source-map.js"),
    false,
  );
  assert.equal(vendorGroup?.name, "vendor-2");
  assert.equal(mermaidGroup?.name, "vendor-5");
  assert.equal(typeof vendorGroup?.test, "function");
  if (typeof vendorGroup?.test !== "function") {
    assert.fail("Expected a vendor module filter");
  }
  assert.equal(vendorGroup.test("/repo/node_modules/react/index.js"), true);
  assert.equal(
    typeof mermaidGroup.test === "function" &&
      mermaidGroup.test(MERMAID_MODULE),
    false,
  );
  assert.equal(
    vendorGroup.test("/repo/packages/mermaid-lite/src/index.ts"),
    false,
  );
  assert.equal(
    vendorGroup.test("/repo/packages/core/src/resource-registry.ts"),
    false,
  );
  assert.equal(
    vendorGroup.test("/repo/node_modules/katex/dist/katex.mjs"),
    false,
  );
  assert.equal(vendorGroup.test("/repo/src/main.ts"), false);
  assert.equal(
    typeof JSON.parse(loaded.config.define?.__OKOU_APP_VERSION__ ?? "null"),
    "string",
  );
  assert.ok(
    loaded.config.plugins?.some((plugin) => {
      return (
        typeof plugin === "object" &&
        plugin !== null &&
        "name" in plugin &&
        plugin.name === "platform-runtime-build-info-html"
      );
    }),
  );
});

await test("workers, Pandoc, and locale bundles stay on the app origin", async () => {
  const loaded = await productionConfigPromise;

  assert.ok(loaded);
  const renderBuiltUrl = loaded.config.experimental?.renderBuiltUrl;
  assert.equal(typeof renderBuiltUrl, "function");
  assert.ok(renderBuiltUrl);
  const context = {
    hostId: "assets/index-AbCd1234.js",
    hostType: "js",
    ssr: false,
    type: "asset",
  } satisfies Parameters<typeof renderBuiltUrl>[1];
  assert.deepEqual(
    renderBuiltUrl("assets/message-pdf-worker-AbCd1234.js", context),
    {
      runtime:
        'location.origin + "/okou-app/assets/message-pdf-worker-AbCd1234.js"',
    },
  );
  assert.deepEqual(renderBuiltUrl("assets/pandoc-AbCd1234.wasm", context), {
    runtime: 'location.origin + "/okou-app/assets/pandoc-AbCd1234.wasm"',
  });
  assert.deepEqual(
    renderBuiltUrl("assets/okou_tunnel_wasm_bg.wasm-AbCd1234.gz", context),
    {
      runtime:
        'location.origin + "/okou-app/assets/okou_tunnel_wasm_bg.wasm-AbCd1234.gz"',
    },
  );
  for (const filename of [
    "assets/common-DOGDn_mI.json",
    "assets/zh-Hans-DV_y0A-g.json",
  ]) {
    assert.deepEqual(renderBuiltUrl(filename, context), {
      runtime: `location.origin + "/okou-app/${filename}"`,
    });
  }
  for (const filename of [
    "assets/other-data-AbCd1234.json",
    "assets/NotoSansCJKsc-Regular-AbCd1234.otf",
    "assets/index-AbCd1234.js",
    "assets/other-worker-AbCd1234.js",
    "assets/message-pdf-worker-AbCd1234.js.map",
    "assets/not-message-pdf-worker-AbCd1234.js",
  ]) {
    assert.equal(renderBuiltUrl(filename, context), undefined);
  }
  assert.equal(
    renderBuiltUrl("assets/message-pdf-worker-AbCd1234.js", {
      ...context,
      hostType: "html",
    }),
    undefined,
  );
  assert.equal(
    renderBuiltUrl("assets/message-pdf-worker-AbCd1234.js", {
      ...context,
      type: "public",
    }),
    undefined,
  );
});

const APP_FILE = "assets/index-AppHash1.js";
const TERMINAL_FILE = "assets/ghostty-web-Abc123.js";
function terminalChunk() {
  return {
    code: "ghostty-web",
    fileName: TERMINAL_FILE,
    moduleIds: [TERMINAL_MODULE],
    type: "chunk" as const,
  };
}
const DIFF_FILE = "assets/diffs-DiffHash1.js";
function diffChunk() {
  return {
    code: "diffs",
    fileName: DIFF_FILE,
    moduleIds: ["/repo/node_modules/@pierre/diffs/dist/index.js"],
    type: "chunk" as const,
  };
}
const MERMAID_FILE = "assets/mermaid.esm.min-Mermaid1.js";
function mermaidChunk() {
  return {
    code: "mermaid",
    fileName: MERMAID_FILE,
    moduleIds: [MERMAID_MODULE],
    type: "chunk" as const,
  };
}
const CSS_TREE_FILE = "assets/css-tree-CssHash1.js";
function cssTreeChunk() {
  return {
    code: "css-tree",
    fileName: CSS_TREE_FILE,
    moduleIds: [CSS_TREE_MODULE],
    type: "chunk" as const,
  };
}
const LAZY_FILE = "assets/katex-KatexHash1.js";
const VENDOR_FILE = "assets/vendor-Vendor01.js";
const RUNTIME_FILE = "assets/rolldown-runtime-Runtime1.js";

function applicationBundleViolations(
  outputs: Parameters<typeof validateApplicationBundle>[0],
) {
  return validateApplicationBundle([
    ...outputs,
    {
      fileName: "assets/desktop-video-worker-Abc123.js",
      type: "asset",
      source: "video",
    },
    {
      type: "asset",
      fileName: "assets/clerk-ui-UiHash01.js",
      source: "ui",
    },
  ]);
}

function applicationChunk() {
  return {
    code: "entry",
    dynamicImports: [
      TERMINAL_FILE,
      DIFF_FILE,
      MERMAID_FILE,
      CSS_TREE_FILE,
      LAZY_FILE,
    ],
    fileName: APP_FILE,
    imports: [RUNTIME_FILE, VENDOR_FILE],
    isEntry: true,
    moduleIds: ["/repo/apps/platform/src/main.ts"],
    type: "chunk" as const,
  };
}

function lazyChunk() {
  return {
    code: "katex",
    fileName: LAZY_FILE,
    imports: [RUNTIME_FILE],
    moduleIds: ["/repo/node_modules/katex/dist/katex.mjs"],
    type: "chunk" as const,
  };
}

function vendorChunk() {
  return {
    code: "vendor",
    fileName: VENDOR_FILE,
    imports: [RUNTIME_FILE],
    moduleIds: [
      "/repo/node_modules/react/index.js",
      "/repo/node_modules/rehype-prism-plus/dist/common.es.js",
      "/repo/node_modules/refractor/lib/common.js",
    ],
    type: "chunk" as const,
  };
}

function runtimeChunk() {
  return {
    code: "runtime",
    fileName: RUNTIME_FILE,
    moduleIds: ["\0rolldown:runtime"],
    type: "chunk" as const,
  };
}

function pdfWorkerAsset() {
  return {
    fileName: "assets/message-pdf-worker-PdfHash1.js",
    source: "pdf-worker",
    type: "asset" as const,
  };
}

function validApplicationOutputs() {
  return [
    applicationChunk(),
    terminalChunk(),
    diffChunk(),
    mermaidChunk(),
    cssTreeChunk(),
    lazyChunk(),
    vendorChunk(),
    runtimeChunk(),
    pdfWorkerAsset(),
  ];
}

await test("requires the fixed app, lazy, vendor, and runtime layout", () => {
  assert.deepEqual(applicationBundleViolations(validApplicationOutputs()), []);
  assert.deepEqual(
    applicationBundleViolations([
      applicationChunk(),
      terminalChunk(),
      diffChunk(),
      mermaidChunk(),
      cssTreeChunk(),
      lazyChunk(),
      vendorChunk(),
      pdfWorkerAsset(),
    ]),
    [
      `Expected exactly one app entry, 5 lazy chunks, 1 vendor chunk(s), and one Rolldown runtime chunk, but generated: ${APP_FILE} (chunk), ${TERMINAL_FILE} (chunk), ${DIFF_FILE} (chunk), ${MERMAID_FILE} (chunk), ${CSS_TREE_FILE} (chunk), ${LAZY_FILE} (chunk), ${VENDOR_FILE} (chunk)`,
    ],
  );
  assert.deepEqual(
    applicationBundleViolations([
      ...validApplicationOutputs(),
      { code: "lazy", fileName: "assets/lazy-Extra001.js", type: "chunk" },
    ]),
    [
      `Expected exactly one app entry, 5 lazy chunks, 1 vendor chunk(s), and one Rolldown runtime chunk, but generated: ${APP_FILE} (chunk), ${TERMINAL_FILE} (chunk), ${DIFF_FILE} (chunk), ${MERMAID_FILE} (chunk), ${CSS_TREE_FILE} (chunk), ${LAZY_FILE} (chunk), ${VENDOR_FILE} (chunk), ${RUNTIME_FILE} (chunk), assets/lazy-Extra001.js (chunk)`,
    ],
  );
});

await test("keeps the configured dependency behind its own dynamic import", () => {
  const violations = applicationBundleViolations([
    { ...applicationChunk(), dynamicImports: [] },
    terminalChunk(),
    diffChunk(),
    mermaidChunk(),
    cssTreeChunk(),
    {
      ...lazyChunk(),
      moduleIds: [
        ...lazyChunk().moduleIds,
        "/repo/node_modules/react/index.js",
      ],
    },
    vendorChunk(),
    runtimeChunk(),
    pdfWorkerAsset(),
  ]);
  assert.deepEqual(violations, [
    `${APP_FILE}: expected dynamic imports for ${LAZY_FILE}, ${TERMINAL_FILE}, ${DIFF_FILE}, ${MERMAID_FILE}, ${CSS_TREE_FILE}`,
    `${LAZY_FILE}: unexpected modules in the configured lazy chunk: /repo/node_modules/react/index.js`,
  ]);
});

await test("rejects a copy of the terminal or mermaid runtime in the initial vendor bundle", () => {
  const terminalLeak = validApplicationOutputs().map((output) => {
    return output.fileName === VENDOR_FILE
      ? {
          ...vendorChunk(),
          moduleIds: [...vendorChunk().moduleIds, TERMINAL_MODULE],
        }
      : output;
  });
  assert.deepEqual(applicationBundleViolations(terminalLeak), [
    `${VENDOR_FILE}: forbidden packages reached the bundle: ghostty-web`,
  ]);

  const mermaidLeak = validApplicationOutputs().map((output) => {
    return output.fileName === VENDOR_FILE
      ? {
          ...vendorChunk(),
          moduleIds: [...vendorChunk().moduleIds, MERMAID_MODULE],
        }
      : output;
  });
  assert.deepEqual(applicationBundleViolations(mermaidLeak), [
    `${VENDOR_FILE}: forbidden packages reached the bundle: @okouai/mermaid-lite`,
    `${VENDOR_FILE}: only node_modules may be emitted in the vendor chunk: ${MERMAID_MODULE}`,
  ]);

  const cssTreeLeak = validApplicationOutputs().map((output) => {
    return output.fileName === VENDOR_FILE
      ? {
          ...vendorChunk(),
          moduleIds: [...vendorChunk().moduleIds, CSS_TREE_MODULE],
        }
      : output;
  });
  assert.deepEqual(applicationBundleViolations(cssTreeLeak), [
    `${VENDOR_FILE}: forbidden packages reached the bundle: css-tree`,
  ]);
});

await test("requires exactly one separately built on-demand PDF worker", () => {
  const outputs = validApplicationOutputs();
  const expected = [
    "Expected exactly one separately built on-demand PDF worker asset",
  ];
  assert.deepEqual(
    applicationBundleViolations(
      outputs.filter((output) => {
        return !MESSAGE_PDF_WORKER_FILE_PATTERN.test(output.fileName);
      }),
    ),
    expected,
  );
  assert.deepEqual(
    applicationBundleViolations([
      ...outputs,
      {
        ...pdfWorkerAsset(),
        fileName: "assets/message-pdf-worker-Extra001.js",
      },
    ]),
    expected,
  );
  assert.deepEqual(
    applicationBundleViolations(
      outputs.map((output) => {
        return MESSAGE_PDF_WORKER_FILE_PATTERN.test(output.fileName)
          ? {
              code: "pdf-worker",
              fileName: output.fileName,
              type: "chunk" as const,
            }
          : output;
      }),
    ),
    expected,
  );
});

await test("enforces the on-demand PDF worker byte budget", () => {
  const eagerOutputs = validApplicationOutputs().filter((output) => {
    return !MESSAGE_PDF_WORKER_FILE_PATTERN.test(output.fileName);
  });
  const limitWorker = {
    ...pdfWorkerAsset(),
    source: new Uint8Array(MESSAGE_PDF_WORKER_LIMIT_BYTES),
  };
  assert.deepEqual(
    applicationBundleViolations([...eagerOutputs, limitWorker]),
    [],
  );
  assert.deepEqual(
    applicationBundleViolations([
      ...eagerOutputs,
      {
        ...pdfWorkerAsset(),
        source: "x".repeat(MESSAGE_PDF_WORKER_LIMIT_BYTES - 1) + "é",
      },
    ]),
    [
      `On-demand PDF worker: ${MESSAGE_PDF_WORKER_LIMIT_BYTES + 1} raw bytes exceeds ${MESSAGE_PDF_WORKER_LIMIT_BYTES}`,
    ],
  );
});

await test("keeps third-party modules only in vendor and rejects extra edges", () => {
  const violations = applicationBundleViolations([
    {
      ...applicationChunk(),
      dynamicImports: [
        TERMINAL_FILE,
        DIFF_FILE,
        MERMAID_FILE,
        CSS_TREE_FILE,
        LAZY_FILE,
        "assets/lazy-Extra001.js",
      ],
      moduleIds: [
        "/repo/apps/platform/src/main.ts",
        "/repo/node_modules/react/index.js",
      ],
    },
    {
      ...vendorChunk(),
      moduleIds: [
        "/repo/node_modules/react/index.js",
        "/repo/node_modules/@clerk/clerk-js/dist/clerk.mjs",
      ],
    },
    terminalChunk(),
    diffChunk(),
    mermaidChunk(),
    cssTreeChunk(),
    lazyChunk(),
    runtimeChunk(),
    pdfWorkerAsset(),
  ]);
  assert.ok(
    violations.some((violation) => {
      return violation.includes("unexpected dynamic JavaScript imports");
    }),
  );
  assert.ok(
    violations.some((violation) => {
      return violation.includes("third-party modules must be emitted only");
    }),
  );
  assert.ok(
    violations.some((violation) => {
      return violation.includes(
        "forbidden packages reached the bundle: @clerk/clerk-js",
      );
    }),
  );
});

await test("rejects workspace modules from the vendor chunk", () => {
  const unrelatedWorkspaceModule =
    "/repo/packages/core/src/r2-image-transform.ts";
  assert.deepEqual(
    applicationBundleViolations([
      applicationChunk(),
      {
        ...vendorChunk(),
        moduleIds: [...vendorChunk().moduleIds, unrelatedWorkspaceModule],
      },
      terminalChunk(),
      diffChunk(),
      mermaidChunk(),
      cssTreeChunk(),
      lazyChunk(),
      runtimeChunk(),
      pdfWorkerAsset(),
    ]),
    [
      `${VENDOR_FILE}: only node_modules may be emitted in the vendor chunk: ${unrelatedWorkspaceModule}`,
    ],
  );
});

await test("allows Prism common and rejects non-common entries", () => {
  assert.deepEqual(applicationBundleViolations(validApplicationOutputs()), []);

  assert.deepEqual(
    applicationBundleViolations([
      applicationChunk(),
      {
        ...vendorChunk(),
        moduleIds: [
          ...vendorChunk().moduleIds,
          "/repo/node_modules/rehype-prism-plus/dist/index.es.js",
          "/repo/node_modules/rehype-prism-plus/dist/all.es.js",
          "/repo/node_modules/rehype-prism-plus/dist/generator.es.js",
          "/repo/node_modules/refractor/lib/all.js",
        ],
      },
      terminalChunk(),
      diffChunk(),
      mermaidChunk(),
      cssTreeChunk(),
      lazyChunk(),
      runtimeChunk(),
      pdfWorkerAsset(),
    ]),
    [
      `${VENDOR_FILE}: forbidden non-common Prism modules reached the bundle: rehype-prism-plus (root entry), rehype-prism-plus/all, rehype-prism-plus/generator, refractor/all`,
    ],
  );
});

await test("rejects server-served template catalog modules from the eager platform graph", () => {
  assert.deepEqual(
    applicationBundleViolations([
      {
        ...applicationChunk(),
        moduleIds: [
          ...applicationChunk().moduleIds,
          "/repo/packages/core/src/presentation-template-items.ts",
          "/repo/packages/core/src/workflow-template-items.ts",
        ],
      },
      vendorChunk(),
      terminalChunk(),
      diffChunk(),
      mermaidChunk(),
      cssTreeChunk(),
      lazyChunk(),
      runtimeChunk(),
      pdfWorkerAsset(),
    ]),
    [
      `${APP_FILE}: server-served template catalog modules reached the eager platform graph: /packages/core/src/presentation-template-items.ts, /packages/core/src/workflow-template-items.ts`,
    ],
  );
});

await test("rejects server-only contracts from the eager platform graph", () => {
  assert.deepEqual(
    applicationBundleViolations([
      {
        ...applicationChunk(),
        moduleIds: [
          "/repo/apps/platform/src/main.ts",
          "/repo/packages/api-contracts/src/contracts/runners.ts",
          "/repo/packages/api-contracts/src/contracts/webhooks.ts",
        ],
      },
      vendorChunk(),
      terminalChunk(),
      diffChunk(),
      mermaidChunk(),
      cssTreeChunk(),
      lazyChunk(),
      runtimeChunk(),
      pdfWorkerAsset(),
    ]),
    [
      `${APP_FILE}: server-only API contract modules reached the eager platform graph: /packages/api-contracts/src/contracts/runners.ts, /packages/api-contracts/src/contracts/webhooks.ts`,
    ],
  );

  assert.deepEqual(
    singleWorkerBundleViolations([
      {
        code: "worker",
        fileName: "assets/message-pdf-worker.js",
        moduleIds: ["/repo/packages/api-contracts/src/contracts/runners.ts"],
        type: "chunk",
      },
    ]),
    [
      "assets/message-pdf-worker.js: server-only API contract modules reached the eager platform graph: /packages/api-contracts/src/contracts/runners.ts",
    ],
  );
});

await test("rejects worker chunks with imports or forbidden packages", () => {
  assert.deepEqual(
    singleWorkerBundleViolations([
      {
        code: "worker",
        fileName: "assets/message-pdf-worker.js",
        type: "chunk",
      },
      {
        code: "dependency",
        fileName: "assets/worker-dependency.js",
        type: "chunk",
      },
    ]),
    [
      "Expected exactly one worker JavaScript bundle, but generated 2: assets/message-pdf-worker.js, assets/worker-dependency.js",
    ],
  );
  assert.deepEqual(
    singleWorkerBundleViolations([
      {
        code: "worker",
        fileName: "assets/message-pdf-worker.js",
        imports: ["assets/worker-dependency.js"],
        dynamicImports: ["assets/worker-lazy.js"],
        moduleIds: [
          "/repo/node_modules/katex/dist/katex.mjs",
          "/repo/node_modules/@clerk/clerk-js/dist/clerk.no-rhc.mjs",
        ],
        type: "chunk",
      },
    ]),
    [
      "assets/message-pdf-worker.js: unexpected JavaScript imports: assets/worker-dependency.js",
      "assets/message-pdf-worker.js: unexpected dynamic JavaScript imports: assets/worker-lazy.js",
      "assets/message-pdf-worker.js: forbidden packages reached the bundle: katex, @clerk/clerk-js",
    ],
  );
});

function clerkDiscoveryFixture(): string {
  return [
    "<!doctype html><html><head>",
    '<style id="app-bootstrap-critical-styles">body { color: black; }</style>',
    '<meta name="okou-clerk-ui-script" content="__OKOU_CLERK_UI_SCRIPT_URL__">',
    '<script id="okou-clerk-core-script" src="https://cdn.example.test/clerk.js" defer></script>',
    '<script data-okou-clerk-bootstrap="">window.__clerkConfigured = true;</script>',
    '<script type="module" src="/src/main.js"></script>',
    "</head><body>",
    '<div id="app-bootstrap-skeleton"></div>',
    "</body></html>",
  ].join("");
}

function assertClerkDiscoveryOrder(htmlSource: string): void {
  const clerkCoreIndex = htmlSource.indexOf('id="okou-clerk-core-script"');
  const clerkBootstrapIndex = htmlSource.indexOf(
    'data-okou-clerk-bootstrap=""',
  );
  const appModuleIndex = htmlSource.indexOf('<script type="module"');
  assert.notEqual(clerkCoreIndex, -1);
  assert.ok(clerkBootstrapIndex > clerkCoreIndex);
  assert.ok(appModuleIndex > clerkBootstrapIndex);
}

function assertApplicationStylesheetPreload(htmlSource: string): void {
  const criticalStyleIndex = htmlSource.indexOf(
    '<style id="app-bootstrap-critical-styles">',
  );
  const stylesheetIndex = htmlSource.indexOf('id="okou-main-stylesheet"');
  const stylesheetLoaderIndex = htmlSource.indexOf(
    'id="okou-main-stylesheet-loader"',
  );
  const clerkCoreIndex = htmlSource.indexOf('id="okou-clerk-core-script"');
  const clerkBootstrapIndex = htmlSource.indexOf(
    'data-okou-clerk-bootstrap=""',
  );
  const headEndIndex = htmlSource.indexOf("</head>");
  const skeletonIndex = htmlSource.indexOf('id="app-bootstrap-skeleton"');
  const appModuleIndex = htmlSource.indexOf('<script type="module"');

  assert.ok(criticalStyleIndex !== -1);
  assert.ok(clerkCoreIndex > criticalStyleIndex);
  assert.ok(clerkBootstrapIndex > clerkCoreIndex);
  assert.ok(appModuleIndex > clerkBootstrapIndex);
  assert.ok(stylesheetIndex > appModuleIndex);
  assert.ok(stylesheetLoaderIndex > stylesheetIndex);
  assert.ok(headEndIndex > stylesheetLoaderIndex);
  assert.ok(skeletonIndex > headEndIndex);
  assert.match(
    htmlSource,
    /<link id="okou-main-stylesheet" rel="preload" as="style"[^>]*>/u,
  );
  assert.equal((htmlSource.match(/<link rel="stylesheet"/gu) ?? []).length, 0);
  assert.doesNotMatch(htmlSource, /\sfetchpriority=/u);
  assert.match(
    htmlSource,
    /window\.__mainStylesheetLoaded = new Promise\(function \(resolve\)/u,
  );
  assert.match(htmlSource, /stylesheet\.rel = "stylesheet"/u);
  assert.match(
    htmlSource,
    /requestAnimationFrame\(function \(\) \{\s*requestAnimationFrame\(function \(\) \{\s*resolve\("loaded"\);/u,
  );
  assert.match(
    htmlSource,
    /"error",\s*function \(\) \{\s*resolve\("failed"\);/u,
  );
}

function assertBuiltPageDiscovery(
  htmlSource: string,
  outputs: readonly { fileName: string }[],
) {
  const uiAsset = outputs.find((item) => {
    return /^assets\/clerk-ui-[^/]+\.js$/u.test(item.fileName);
  });
  assert.ok(uiAsset);
  assert.ok(
    htmlSource.includes(
      `content="https://static.okou.io/okou-app/${uiAsset.fileName}"`,
    ),
    "the optional UI asset URL must be available to route-scoped loading",
  );
  assert.ok(!htmlSource.includes("__OKOU_CLERK_UI_SCRIPT_URL__"));
  assert.ok(
    !/<(?:script|link)[^>]*(?:src|href)="[^"]*clerk-ui-/u.test(htmlSource),
    "default routes must not eagerly download Clerk UI",
  );
  assertClerkDiscoveryOrder(htmlSource);
  assert.equal((htmlSource.match(/<script type="module"/gu) ?? []).length, 1);
  assert.equal((htmlSource.match(/rel="modulepreload"/gu) ?? []).length, 2);
  assertApplicationStylesheetPreload(htmlSource);
}

function testCodeSplittingGroups() {
  return [{ name: "vendor", test: isVendorModule }];
}

async function writeLazyPackageFixture(root: string): Promise<void> {
  for (const name of ["katex", "ghostty-web", "@pierre/diffs", "css-tree"]) {
    const directory = path.join(root, "node_modules", name);
    await mkdir(directory, { recursive: true });
    await writeFile(
      path.join(directory, "package.json"),
      JSON.stringify({ exports: "./index.mjs", name }),
    );
    await writeFile(
      path.join(directory, "index.mjs"),
      `export default "${name}";`,
    );
  }
}

async function writeExternalWorkerFixture(root: string): Promise<void> {
  const sourceDirectory = path.join(root, "src");
  const vendorDirectory = path.join(root, "node_modules", "fixture-vendor");
  const mermaidDirectory = path.join(root, "packages", "mermaid-lite", "dist");
  await mkdir(sourceDirectory, { recursive: true });
  await mkdir(vendorDirectory, { recursive: true });
  await mkdir(mermaidDirectory, { recursive: true });
  await writeLazyPackageFixture(root);
  await writeFile(path.join(root, "index.html"), clerkDiscoveryFixture());
  await writeFile(
    path.join(sourceDirectory, "main.js"),
    'import "./main.css"; import localeUrl from "./locale.json?url"; import vendor from "fixture-vendor"; import pdfFontUrl from "fixture-vendor/NotoSansCJKsc-Regular.otf?url"; globalThis.loadKatex = () => import("katex"); globalThis.loadMermaid = () => import("../packages/mermaid-lite/dist/mermaid.esm.min.mjs"); globalThis.loadCssTree = () => import("css-tree"); globalThis.openDesktop = () => new Worker(new URL("./desktop-video-worker.js", import.meta.url), { type: "module" }); globalThis.openTerminal = () => import("ghostty-web"); globalThis.showDiff = () => import("@pierre/diffs"); globalThis.exportPdf = () => new Worker(new URL("./message-pdf-worker.js", import.meta.url), { type: "module" }); console.log(localeUrl, vendor.value, pdfFontUrl);',
  );
  await writeFile(
    path.join(sourceDirectory, "main.css"),
    "body { color: red; }",
  );
  await writeFile(
    path.join(sourceDirectory, "desktop-video-worker.js"),
    'self.addEventListener("message", () => self.postMessage("video"));',
  );
  await writeFile(
    path.join(sourceDirectory, "message-pdf-worker.js"),
    'self.addEventListener("message", () => self.postMessage("pdf"));',
  );
  await writeFile(
    path.join(sourceDirectory, "locale.json"),
    JSON.stringify({ greeting: "hello" }),
  );
  await writeFile(
    path.join(vendorDirectory, "package.json"),
    JSON.stringify({
      exports: {
        ".": "./index.cjs",
        "./NotoSansCJKsc-Regular.otf": "./NotoSansCJKsc-Regular.otf",
      },
      name: "fixture-vendor",
    }),
  );
  await writeFile(
    path.join(vendorDirectory, "index.cjs"),
    'module.exports = { value: "vendor-static" };',
  );
  await writeFile(
    path.join(vendorDirectory, "NotoSansCJKsc-Regular.otf"),
    "font fixture",
  );
  await writeFile(
    path.join(mermaidDirectory, "mermaid.esm.min.mjs"),
    'export default { value: "mermaid-static" };',
  );
}

function hasMermaidModule(moduleIds: readonly string[]): boolean {
  return moduleIds.some((moduleId) => {
    return moduleId.endsWith("/packages/mermaid-lite/dist/mermaid.esm.min.mjs");
  });
}

await test("emits the fixed page topology and both on-demand workers", async () => {
  const root = await mkdtemp(path.join(tmpdir(), "okou-app-bundles-"));
  try {
    await writeExternalWorkerFixture(root);
    const loaded = await productionConfigPromise;
    assert.ok(loaded);
    const result = await build({
      configFile: false,
      logLevel: "silent",
      root,
      base: loaded.config.base,
      experimental: loaded.config.experimental,
      build: {
        assetsInlineLimit: 0,
        minify: false,
        write: false,
        rolldownOptions: {
          output: {
            codeSplitting: {
              groups: testCodeSplittingGroups(),
            },
          },
        },
      },
      plugins: [
        clerkUiAssetPlugin(),
        applicationJavaScriptBundlePlugin(),
        applicationResourcePriorityHtmlPlugin(),
      ],
      worker: {
        plugins: () => {
          return [singleWorkerJavaScriptBundlePlugin()];
        },
      },
    });
    if (Array.isArray(result) || !("output" in result)) {
      assert.fail("Expected one completed Vite build output");
    }
    const javaScriptOutputs = result.output.filter((item) => {
      return item.fileName.endsWith(".js");
    });
    // App entry, vendor, Rolldown runtime, the five lazy chunks,
    // the separately built optional Clerk UI asset, and both on-demand workers.
    assert.equal(javaScriptOutputs.length, 11);
    assert.equal(
      javaScriptOutputs.filter((item) => {
        return item.type === "chunk" && item.isEntry;
      }).length,
      1,
    );
    const emittedVendorChunk = javaScriptOutputs.find((item) => {
      return (
        item.type === "chunk" &&
        /^assets\/vendor-[^/]+\.js$/u.test(item.fileName)
      );
    });
    assert.ok(emittedVendorChunk?.type === "chunk");
    assert.match(
      emittedVendorChunk.code,
      /=\s*"https:\/\/static\.okou\.io\/okou-app\/assets\/NotoSansCJKsc-Regular-[^"/]+\.otf"/u,
    );
    assert.equal(hasMermaidModule(emittedVendorChunk.moduleIds), false);
    assert.ok(
      javaScriptOutputs.some((item) => {
        return (
          item.type === "chunk" &&
          !item.isEntry &&
          !/^assets\/vendor-[^/]+\.js$/u.test(item.fileName) &&
          hasMermaidModule(item.moduleIds)
        );
      }),
    );
    assert.ok(
      emittedVendorChunk.moduleIds.every((moduleId) => {
        return !moduleId.endsWith("/src/main.js");
      }),
    );
    for (const pattern of [
      /^assets\/vendor-[^/]+\.js$/u,
      /^assets\/rolldown-runtime-[^/]+\.js$/u,
      /^assets\/clerk-ui-[^/]+\.js$/u,
      DESKTOP_WORKER_FILE_PATTERN,
      MESSAGE_PDF_WORKER_FILE_PATTERN,
    ]) {
      assert.ok(
        javaScriptOutputs.some((item) => {
          return pattern.test(item.fileName);
        }),
        `expected JavaScript output matching ${pattern}`,
      );
    }
    const html = result.output.find((item) => {
      return item.type === "asset" && item.fileName === "index.html";
    });
    assert.ok(html?.type === "asset");
    const htmlSource = String(html.source);
    assertBuiltPageDiscovery(htmlSource, javaScriptOutputs);
    assert.doesNotMatch(htmlSource, /(?:message-pdf|desktop-video)-worker-/u);
    const pdfOutput = javaScriptOutputs.find((item) => {
      return MESSAGE_PDF_WORKER_FILE_PATTERN.test(item.fileName);
    });
    assert.ok(pdfOutput?.type === "asset");
    const entry = javaScriptOutputs.find((item) => {
      return item.type === "chunk" && item.isEntry;
    });
    assert.ok(entry?.type === "chunk");
    assert.ok(
      entry.code.includes(
        `location.origin + "/okou-app/${pdfOutput.fileName}"`,
      ),
    );
    assert.doesNotMatch(entry.code, /new Blob|createObjectURL|importScripts/u);
    assert.ok(
      result.output.some((item) => {
        return item.type === "asset" && item.fileName.endsWith(".json");
      }),
      "expected locale JSON to remain a separate asset",
    );
  } finally {
    await rm(root, { recursive: true, force: true });
  }
});

await test("dependency chunks keep lower layers cached and reject graph drift", async () => {
  const root = await mkdtemp(path.join(tmpdir(), "okou-vendor-graph-"));
  const assignments = Object.fromEntries(
    [1, 2, 3, 4, 5].map((group) => {
      return [`fixture-${group}`, group];
    }),
  );
  async function writePackage(group: number, code: string) {
    const directory = path.join(root, "node_modules", `fixture-${group}`);
    await mkdir(directory, { recursive: true });
    await writeFile(
      path.join(directory, "package.json"),
      JSON.stringify({ name: `fixture-${group}`, exports: "./index.mjs" }),
    );
    await writeFile(path.join(directory, "index.mjs"), code);
  }
  async function buildFixture() {
    const vendor = dependencyVendorChunks(assignments);
    const result = await build({
      configFile: false,
      logLevel: "silent",
      root,
      plugins: [vendor.plugin],
      build: {
        write: false,
        rolldownOptions: {
          preserveEntrySignatures: false,
          output: {
            strictExecutionOrder: true,
            codeSplitting: {
              includeDependenciesRecursively: false,
              groups: vendor.groups,
            },
          },
        },
      },
    });
    if (Array.isArray(result) || !("output" in result)) {
      assert.fail("Expected one completed build");
    }
    return new Map(
      result.output
        .filter((output) => {
          return output.type === "chunk";
        })
        .map((chunk) => {
          return [chunk.name, chunk.fileName];
        }),
    );
  }
  try {
    await writeFile(
      path.join(root, "index.html"),
      '<script type="module" src="/main.js"></script>',
    );
    const entry = [1, 2, 3, 4, 5]
      .map((group) => {
        return `import { value as v${group} } from "fixture-${group}"; console.log(v${group}());`;
      })
      .join("\n");
    await writeFile(path.join(root, "main.js"), entry);
    await writePackage(1, "export const value = () => Date.now();");
    await writePackage(
      2,
      'import { value as dep } from "fixture-1"; export const value = () => dep() + 2;',
    );
    await writePackage(
      3,
      'import { value as dep } from "fixture-2"; export const value = () => dep() + 3;',
    );
    await writePackage(
      4,
      'import { value as dep } from "fixture-1"; export const value = () => dep() + 4;',
    );
    await writePackage(5, "export const value = () => Math.random();");
    const before = await buildFixture();
    await writePackage(
      3,
      'import { value as dep } from "fixture-2"; export const value = () => dep() + 30;',
    );
    const after = await buildFixture();
    for (const group of [1, 2, 4, 5]) {
      assert.equal(after.get(`vendor-${group}`), before.get(`vendor-${group}`));
    }
    assert.notEqual(after.get("vendor-3"), before.get("vendor-3"));

    await writePackage(
      1,
      'import { value as dep } from "fixture-3"; export const value = () => dep() + 1;',
    );
    await assert.rejects(buildFixture, /Vendor dependency reverses layers/u);
    await writePackage(1, "export const value = () => Date.now();");
    await writePackage(6, "export const value = () => Math.random();");
    await writeFile(
      path.join(root, "main.js"),
      `${entry}\nimport { value } from "fixture-6"; console.log(value());`,
    );
    await assert.rejects(buildFixture, /Unassigned vendor package: fixture-6/u);
  } finally {
    await rm(root, { recursive: true, force: true });
  }
});

await test("counts window-only globals but ignores properties and typeof", () => {
  assert.deepEqual(
    [...domGlobalUsageCounts("export const a = document.title;").entries()],
    [["document", 1]],
  );
  assert.deepEqual(
    [
      ...domGlobalUsageCounts(
        "export const a = globalThis.document ?? scope.window;",
      ).entries(),
    ],
    [],
  );
  assert.deepEqual(
    [
      ...domGlobalUsageCounts(
        'export const a = typeof window === "undefined";',
      ).entries(),
    ],
    [],
  );
  // A local shadow is reported too: the check has no scope analysis, and a
  // module the worker imports has no reason to reuse the name.
  assert.deepEqual(
    [
      ...domGlobalUsageCounts(
        "export function f(x) { const document = x; return document.a; }",
      ).entries(),
    ],
    [["document", 2]],
  );
});

await test("names the offending module and globals", () => {
  const message = workerDomGlobalsMessage(
    "/repo/apps/platform/src/lib/platform-host.ts",
    new Map([["document", 2]]),
  );
  assert.match(message, /platform-host\.ts/u);
  assert.match(message, /document \(2x\)/u);
});
