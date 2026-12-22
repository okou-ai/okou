import {
  bytesToBase64,
  check,
  decode,
  integer,
  list,
  maxFile,
  safeName,
  text,
} from "./common.js";
import { webOrigin } from "./driver.js";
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
  "uploads.choose": "tab frame?",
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
function fileFields() {
  return Array.from(document.querySelectorAll("input[type=file]"))
    .slice(0, 30)
    .map((field, index) => ({
      index,
      label: (
        field.labels?.[0]?.innerText ||
        field.getAttribute("aria-label") ||
        field.name ||
        "File input"
      ).slice(0, 120),
      name: field.name,
      id: field.id,
      accept: field.accept,
      disabled: field.disabled,
      occupied: !!field.files.length,
    }));
}
function attachFile(field, name, data) {
  const input = document.querySelectorAll("input[type=file]")[field.index];
  if (
    !input ||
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
    item && !item.incognito && item.url === saved.url,
    "Download unavailable.",
  );
  return item;
}
function filename(item) {
  return safeName(item.filename.split(/[\\/]/).pop());
}
export async function reviewFile(ctx, op, a) {
  if (op === "uploads.attach") {
    const field = ctx.scope.get("field", a.field);
    const { size, name } = a.file;
    integer(size, maxFile, 1);
    check(text(name, 180) === safeName(name) && !/[\\/]/.test(name));
    await ctx.bound(field.a.tab);
    const target = await documentTarget(ctx, field.a);
    check(target.doc === field.doc, "Document changed.");
    return {
      detail:
        name +
        " (" +
        size +
        " bytes) → " +
        target.origin +
        " · " +
        field.label +
        " (#" +
        (field.index + 1) +
        ")\nThis website may upload the file immediately.",
    };
  }
  if (a.download) {
    check(!a.asset && op === "downloads.deliver");
    const item = await download(ctx, a.download);
    check(item.state === "complete" && item.exists && item.fileSize <= maxFile);
    return {
      detail: "Select the downloaded file to share with your agent.",
      choose: { name: filename(item), size: item.fileSize },
    };
  }
  const ids = op === "assets.bundle" ? list(a.assets, 8) : [a.asset];
  const detail = [];
  for (const id of ids) {
    const asset = await liveAsset(ctx, id);
    const origin = webOrigin(asset.url);
    if (op === "assets.bundle" || op === "downloads.deliver")
      check(
        origin === asset.origin,
        "Use downloads.save for cross-site resources.",
      );
    detail.push(safeName(asset.name) + " · " + origin);
  }
  return { detail: detail.join("\n") };
}

async function deliver(ctx, op, a) {
  const ids = op === "assets.bundle" ? list(a.assets, 8) : [a.asset];
  const items = [];
  let remaining = maxFile;
  for (const id of ids) {
    const asset = await liveAsset(ctx, id);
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
      const fields = await inject(ctx, a, fileFields, [], target.doc);
      return {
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
      const field = ctx.scope.get("field", a.field);
      await ctx.bound(field.a.tab);
      ctx.check();
      return inject(
        ctx,
        field.a,
        attachFile,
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
      if (a.download) return { bytes, mime: "application/octet-stream" };
      return deliver(ctx, op, a);
    case "assets.bundle":
      return deliver(ctx, op, a);
  }
}
