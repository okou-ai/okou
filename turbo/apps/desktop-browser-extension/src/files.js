import {
  bytesToBase64,
  check,
  decode,
  integer,
  list,
  maxFile,
  safeName,
  text,
  webOrigin,
} from "./common.js";
import { documentTarget, inject, performPage } from "./pages.js";

export const files = {
  "content.export": "tab format?",
  "assets.list": "tab frame?",
  "assets.bundle": "assets",
  "media.save": "asset",
  "downloads.save": "asset",
  "downloads.status": "download",
  "downloads.wait": "download timeout?",
  "downloads.cancel": "download",
  "downloads.deliver": "asset? download?",
  "uploads.choose": "tab frame? nextClick? chooser?",
  "uploads.attach": "field file",
};

// Only resources actually linked from a selected document can be requested.
// Resolve in the page so a network download never has extension-origin privileges.
function resources() {
  const nodes = document.querySelectorAll(
    "img,video,audio,source,track,a[download]",
  );
  return Array.from(nodes)
    .slice(0, 100)
    .map((node) => ({
      tag: node.localName,
      url: node.currentSrc || node.src || node.href,
      name: (
        node.download ||
        node.alt ||
        node.label ||
        node.title ||
        node.localName
      ).slice(0, 180),
    }));
}
async function readResource(url, max) {
  if (new URL(url).origin !== location.origin) return null;
  const response = await fetch(url, {
    mode: "same-origin",
    redirect: "error",
    signal: AbortSignal.timeout(60000),
  });
  if (
    !response.ok ||
    !response.body ||
    Number(response.headers.get("Content-Length")) > max
  )
    return null;
  const reader = response.body.getReader();
  const chunks = [];
  let size = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    size += value.length;
    if (size > max) {
      await reader.cancel();
      return null;
    }
    for (let i = 0; i < value.length; i += 8192)
      chunks.push(String.fromCharCode(...value.subarray(i, i + 8192)));
  }
  return {
    data: btoa(chunks.join("")),
    type: (response.headers.get("Content-Type") || "application/octet-stream")
      .split(";")[0]
      .slice(0, 100),
  };
}
// Both calls run in the same isolated document. A list can reorder or
// reuse an input for a different row while the file is in transit.
function fileInputs(field, name, data) {
  const nodes = document.querySelectorAll("input[type=file]");
  const fields = (globalThis.okouFileInputs ??= {
    ids: new WeakMap(),
    next: 0,
  });
  const label = (node) =>
    (
      node.labels?.[0]?.innerText ||
      node.getAttribute("aria-label") ||
      node.name ||
      "File input"
    ).slice(0, 120);
  if (!field || field === "chooser") {
    const describe = (node, index) => {
      if (!fields.ids.has(node)) fields.ids.set(node, ++fields.next);
      return {
        index,
        key: fields.ids.get(node),
        label: label(node),
        name: node.name,
        id: node.id,
        accept: node.accept,
        disabled: node.disabled,
        occupied: !!node.files.length,
      };
    };
    if (field === "chooser") {
      const index = Array.prototype.indexOf.call(nodes, this);
      return index < 0 ? null : describe(this, index);
    }
    return Array.from(nodes).slice(0, 30).map(describe);
  }
  const input = nodes[field.index];
  if (
    !input ||
    fields.ids.get(input) !== field.key ||
    label(input) !== field.label ||
    input.disabled ||
    input.files.length ||
    input.name !== field.name ||
    input.id !== field.id ||
    input.accept !== field.accept
  )
    return null;
  const transfer = new DataTransfer();
  const bytes = Uint8Array.from(atob(data), (c) => c.charCodeAt(0));
  transfer.items.add(new File([bytes], name));
  input.files = transfer.files;
  input.dispatchEvent(new Event("input", { bubbles: true }));
  input.dispatchEvent(new Event("change", { bubbles: true }));
  return { attached: true, bytes: bytes.byteLength };
}

// Resolve Chrome's file chooser in the same isolated world as uploads.attach.
// Never accept a node ID from the caller or expose a debugger handle.
export async function chosenInput(send, backendNodeId, executionContextId) {
  const { object } = await send("DOM.resolveNode", {
    backendNodeId,
    executionContextId,
  });
  const { objectId } = object;
  if (!objectId) return;
  try {
    const { result } = await send("Runtime.callFunctionOn", {
      objectId,
      functionDeclaration: fileInputs.toString(),
      arguments: [{ value: "chooser" }],
      returnByValue: true,
    });
    return result.value;
  } finally {
    await send("Runtime.releaseObject", { objectId });
  }
}

async function listAssets(ctx, a) {
  const target = await documentTarget(ctx, a);
  const items = await inject(ctx, a, resources, [], target.doc);
  return {
    items: items.flatMap((item, index) => {
      const origin = webOrigin(item.url);
      if (!origin || item.url.length > 4096) return [];
      const asset = ctx.scope.save("asset", { ...item, index, ...target, a });
      return [
        {
          asset,
          origin,
          name: safeName(item.name),
          tag: item.tag,
          deliverable: origin === target.origin,
        },
      ];
    }),
  };
}
async function liveAsset(ctx, id) {
  const asset = ctx.scope.get("asset", id);
  const current = (await inject(ctx, asset.a, resources, [], asset.doc))[
    asset.index
  ];
  check(
    current?.url === asset.url && current.tag === asset.tag,
    "Resource changed. List assets again.",
  );
  return asset;
}
async function download(ctx, id) {
  const saved = ctx.scope.get("download", id);
  const [item] = await chrome.downloads.search({ id: saved.id });
  check(
    item && item.id === saved.id && !item.incognito && item.url === saved.url,
    "Download unavailable.",
  );
  return item;
}
function filename(item) {
  return safeName(item.filename.split(/[\\/]/).pop());
}
async function uploadField(ctx, a, consume = false) {
  const field = ctx.scope.get("field", a.field);
  const owner = await ctx.bound(field.a.tab);
  if (field.a.chooser) {
    // One hidden input can serve several rows. Another click can change
    // the destination without changing the input itself.
    check(
      owner.driver.fileChooser(field.a.chooser),
      "Upload target changed. Inspect the page again.",
    );
    if (consume) owner.driver.cancelFileChooser();
  }
  return field;
}
export async function validateUpload(ctx, a) {
  const { size, name } = a.file;
  integer(size, maxFile, 1);
  check(text(name, 180) === safeName(name) && !/[\\/]/.test(name));
  const field = await uploadField(ctx, a);
  const target = await documentTarget(ctx, field.a);
  check(target.doc === field.doc, "Document changed.");
}

// Chrome exposes metadata, not file bytes. Only resolve a completed download
// created by this extension in the current run, never a caller-supplied path.
export async function savedDownload(ctx, a) {
  check(a.asset === undefined);
  const item = await download(ctx, a.download);
  check(
    item.byExtensionId === chrome.runtime.id &&
      item.state === "complete" &&
      item.exists &&
      item.filename.startsWith("/"),
    "Download unavailable.",
  );
  return {
    ref: a.download,
    path: item.filename,
    size: integer(item.fileSize, maxFile),
  };
}

async function deliver(ctx, op, a) {
  const ids = op === "assets.bundle" ? list(a.assets, 8) : [a.asset];
  const items = [];
  let remaining = maxFile;
  for (const id of ids) {
    const asset = await liveAsset(ctx, id);
    check(
      webOrigin(asset.url) === asset.origin,
      "Use downloads.save for cross-site resources.",
    );
    const result = await inject(
      ctx,
      asset.a,
      readResource,
      [asset.url, remaining],
      asset.doc,
    );
    const bytes = decode(result.data);
    if (op === "downloads.deliver") return { bytes, mime: result.type };
    remaining -= bytes.length;
    check(remaining >= 0);
    items.push({
      name: safeName(asset.name),
      mime: result.type,
      base64: result.data,
    });
  }
  return {
    bytes: new TextEncoder().encode(JSON.stringify({ items })),
    mime: "application/json",
  };
}
async function progress(ctx, op, a) {
  const until = Date.now() + integer(a.timeout ?? 30000, 120000, 1);
  for (;;) {
    ctx.check();
    const item = await download(ctx, a.download);
    ctx.check();
    if (op === "downloads.cancel" && item.state === "in_progress") {
      await chrome.downloads.cancel(item.id);
      return progress(ctx, "downloads.status", a);
    }
    if (
      op !== "downloads.wait" ||
      item.state !== "in_progress" ||
      Date.now() >= until
    ) {
      if (item.state === "complete" && item.exists)
        ctx.completed(item.id, filename(item));
      return {
        state: item.state,
        received: item.bytesReceived,
        total: item.totalBytes,
        exists: item.exists,
      };
    }
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
}
export async function performFile(ctx, op, a, bytes) {
  switch (op) {
    case "uploads.choose": {
      const target = await documentTarget(ctx, a);
      let fields;
      if (a.nextClick !== undefined || a.chooser !== undefined) {
        check(a.frame === undefined);
        const { driver } = await ctx.bound(a.tab);
        if (a.nextClick !== undefined) {
          check(a.nextClick === true && a.chooser === undefined);
          return {
            chooser: driver.armFileChooser(),
            usage:
              "Click the upload control once with agent-browser, then call uploads.choose with tab and chooser.",
          };
        }
        const chooser = driver.fileChooser(text(a.chooser));
        check(
          chooser?.input,
          "No unique file chooser for this click. Inspect the page before continuing.",
        );
        fields = [chooser.input];
        delete chooser.input;
      } else {
        fields = await inject(ctx, a, fileInputs, [], target.doc);
      }
      return {
        ...(!a.frame &&
          !a.chooser && {
            usage:
              "For a specific upload button, call uploads.choose with tab and nextClick: true before clicking.",
          }),
        items: fields
          .filter((f) => !f.disabled && !f.occupied)
          .map((f) => ({
            field: ctx.scope.save("field", { ...f, ...target, a }),
            label: safeName(f.label),
            accept: safeName(f.accept),
            origin: target.origin,
          })),
      };
    }
    case "uploads.attach": {
      const field = await uploadField(ctx, a, true);
      ctx.check();
      return inject(
        ctx,
        field.a,
        fileInputs,
        [field, a.file.name, bytesToBase64(bytes)],
        field.doc,
      );
    }
    case "content.export": {
      if (a.format === "pdf") return performPage(ctx, op, a);
      check(!a.format || a.format === "text");
      const result = await inject(
        ctx,
        a,
        () => {
          const content = document.body.innerText;
          return content.length > 8000000 ? { tooLarge: true } : { content };
        },
        [],
      );
      check(!result.tooLarge, "Document exceeds the text export limit.");
      return {
        bytes: new TextEncoder().encode(result.content),
        mime: "text/plain",
      };
    }
    case "assets.list":
      return listAssets(ctx, a);
    case "media.save":
    case "downloads.save": {
      const asset = await liveAsset(ctx, a.asset);
      ctx.check();
      const id = await chrome.downloads.download({
        url: asset.url,
        conflictAction: "uniquify",
        saveAs: false,
      });
      return { download: ctx.scope.save("download", { id, url: asset.url }) };
    }
    case "downloads.status":
    case "downloads.wait":
    case "downloads.cancel":
      return progress(ctx, op, a);
    case "downloads.deliver":
    case "assets.bundle":
      return deliver(ctx, op, a);
  }
}
