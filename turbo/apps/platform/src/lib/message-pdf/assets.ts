import type { MermaidLiteApi } from "@okouai/mermaid-lite";
import type { Element, Root } from "hast";
import { visit } from "unist-util-visit";

import { createDeferredPromise } from "../../signals/utils.ts";
import { renderMermaidDiagramFile } from "../mermaid-renderer.ts";
import { prepareSvgImage } from "./svg.ts";
import type { PdfAssets, PdfRasterImage } from "./types.ts";
import { imageResourceUrl, readPdfResource } from "./urls.ts";
import {
  type CssTreeRuntime,
  createHtmlPreviewTemplate,
} from "../markdown/html-preview.ts";
import { renderHtmlPreviewImages } from "../markdown/html-preview-image.ts";

async function rasterizeImage(
  blob: Blob,
  signal: AbortSignal,
  svg = false,
): Promise<PdfRasterImage> {
  signal.throwIfAborted();
  // Chromium can taint canvases for foreignObject SVGs loaded from blob URLs.
  // A self-contained data URL keeps the trusted Mermaid SVG origin-clean.
  const url = svg
    ? `data:image/svg+xml;charset=utf-8,${encodeURIComponent(await blob.text())}`
    : URL.createObjectURL(blob);
  signal.throwIfAborted();
  const image = new Image();
  const loaded = createDeferredPromise<void>(signal);
  const onLoad = () => {
    if (!loaded.settled()) {
      loaded.resolve();
    }
  };
  const onError = () => {
    if (!loaded.settled()) {
      loaded.reject(new Error("PDF image could not be decoded"));
    }
  };
  image.addEventListener("load", onLoad, { once: true, signal });
  image.addEventListener("error", onError, { once: true, signal });
  signal.addEventListener(
    "abort",
    () => {
      image.removeAttribute("src");
      if (!svg) {
        URL.revokeObjectURL(url);
      }
    },
    { once: true },
  );
  image.src = url;
  await loaded.promise;
  signal.throwIfAborted();
  if (!(image.naturalWidth > 0 && image.naturalHeight > 0)) {
    throw new Error("PDF image has no usable dimensions");
  }
  // Preserve the original pixels except for a bounded very large image.
  const scale = Math.min(
    1,
    4096 / Math.max(image.naturalWidth, image.naturalHeight),
  );
  const canvas = document.createElement("canvas");
  canvas.width = Math.max(1, Math.round(image.naturalWidth * scale));
  canvas.height = Math.max(1, Math.round(image.naturalHeight * scale));
  const context = canvas.getContext("2d");
  if (!context) {
    throw new Error("PDF image canvas is unavailable");
  }
  context.drawImage(image, 0, 0, canvas.width, canvas.height);
  const dataUrl = canvas.toDataURL("image/png");
  canvas.width = 0;
  canvas.height = 0;
  return {
    dataUrl,
    width: image.naturalWidth,
    height: image.naturalHeight,
  };
}

export function hasHtmlPreviewNodes(tree: Root): boolean {
  let found = false;
  visit(tree, "element", (node) => {
    if (node.data?.htmlPreview) {
      found = true;
    }
  });
  return found;
}

export function markdownImageSources(
  tree: Root,
  baseUrl: string,
  cssTree?: CssTreeRuntime,
): string[] {
  const sources = new Set<string>();
  visit(tree, "element", (node) => {
    if (node.data?.htmlPreview) {
      if (!cssTree) {
        throw new Error("css-tree runtime is required for HTML preview images");
      }
      for (const source of createHtmlPreviewTemplate(
        node.data.htmlPreview,
        baseUrl,
        cssTree,
      ).images) {
        sources.add(source);
      }
    }
    if (node.tagName === "img" && typeof node.properties.src === "string") {
      sources.add(node.properties.src);
    }
  });
  return [...sources];
}

export interface PreparePdfAssetsOptions {
  readonly baseUrl?: string;
  readonly mermaidRuntime?: Promise<MermaidLiteApi>;
  readonly cssTreeRuntime?: Promise<CssTreeRuntime>;
}

export async function preparePdfAssets(
  tree: Root,
  imageUrls: ReadonlyMap<string, string>,
  signal: AbortSignal,
  options: PreparePdfAssetsOptions = {},
): Promise<PdfAssets> {
  const { baseUrl = location.href, mermaidRuntime, cssTreeRuntime } = options;
  const htmlPreviews = new Map<string, readonly PdfRasterImage[]>();
  const assets: PdfAssets = {
    images: new Map(),
    diagrams: new Map(),
    htmlPreviews,
  };
  const nodes: Element[] = [];
  visit(tree, "element", (node) => {
    if (
      node.tagName === "img" ||
      node.data?.mermaid ||
      node.data?.htmlPreview
    ) {
      nodes.push(node);
    }
  });
  for (const node of nodes) {
    signal.throwIfAborted();
    if (node.data?.htmlPreview) {
      const html = node.data.htmlPreview.html;
      if (!htmlPreviews.has(html)) {
        if (!cssTreeRuntime) {
          throw new Error("css-tree runtime is required for PDF HTML previews");
        }
        const cssTree = await cssTreeRuntime;
        signal.throwIfAborted();
        htmlPreviews.set(
          html,
          await renderHtmlPreviewImages(
            node.data.htmlPreview,
            imageUrls,
            baseUrl,
            signal,
            cssTree,
          ),
        );
        signal.throwIfAborted();
      }
    } else if (node.data?.mermaid) {
      const code = node.data.mermaid.code;
      if (!assets.diagrams.has(code)) {
        if (!mermaidRuntime) {
          throw new Error("Mermaid runtime is required for PDF diagrams");
        }
        const mermaid = await mermaidRuntime;
        signal.throwIfAborted();
        const file = await renderMermaidDiagramFile(code, mermaid);
        signal.throwIfAborted();
        if (!file) {
          throw new Error("PDF Mermaid diagram is invalid or unsupported");
        }
        assets.diagrams.set(code, await rasterizeImage(file, signal, true));
      }
    } else {
      const source = node.properties.src;
      if (typeof source !== "string" || source === "") {
        throw new Error("PDF image has no source URL");
      }
      if (!assets.images.has(source)) {
        const resource = imageResourceUrl(imageUrls.get(source) ?? source);
        // A preview may have cached an opaque <img> response. Export needs a
        // fresh CORS-readable response rather than that no-CORS cache entry.
        const response = await readPdfResource(resource, "reload", signal);
        const blob = await response.blob();
        signal.throwIfAborted();
        const svg = /^image\/svg\+xml(?:$|;)/iu.test(blob.type);
        if (
          !svg &&
          !/^image\/(?:png|jpeg|gif|webp|avif|bmp)(?:$|;)/iu.test(blob.type)
        ) {
          throw new Error("PDF image is not a supported image format");
        }
        const imageBlob = svg ? await prepareSvgImage(blob, signal) : blob;
        assets.images.set(source, await rasterizeImage(imageBlob, signal, svg));
      }
    }
  }
  return assets;
}
