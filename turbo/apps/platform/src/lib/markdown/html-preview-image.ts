import { toCanvas } from "html-to-image";
import type { PdfRasterImage } from "../message-pdf/types.ts";
import {
  type HtmlPreviewBlock,
  createHtmlPreviewTemplate,
  htmlPreviewImageData,
  loadHtmlPreviewFrame,
  measureHtmlPreviewFrame,
} from "./html-preview.ts";

// Match the PDF text column at 96 CSS pixels per inch.
const PRINT_WIDTH = 666;
const PRINT_HEIGHT = 860;
const MAX_CANVAS_PIXELS = 32_000_000;

function pageBoundaries(root: HTMLElement, height: number) {
  const top = root.getBoundingClientRect().top;
  const atomic = Array.from(root.querySelectorAll("svg,img,tr"), (element) => {
    const rect = element.getBoundingClientRect();
    return { top: rect.top - top, bottom: rect.bottom - top };
  });
  const walker = root.ownerDocument.createTreeWalker(
    root,
    NodeFilter.SHOW_TEXT,
  );
  let text = walker.nextNode();
  while (text) {
    const range = root.ownerDocument.createRange();
    range.selectNodeContents(text);
    for (const rect of range.getClientRects()) {
      if (rect.height > 0 && rect.width > 0) {
        atomic.push({ top: rect.top - top, bottom: rect.bottom - top });
      }
    }
    text = walker.nextNode();
  }
  // Prefer the ends of authored blocks; an indivisible oversized visual
  // remains whole and pdfmake scales it to the page.
  const preferred = Array.from(
    root.querySelectorAll("div,li,tr,section,article,figure,svg,img"),
    (element) => {
      return Math.ceil(element.getBoundingClientRect().bottom - top);
    },
  )
    .filter((value) => {
      return (
        value > 0 &&
        value <= height &&
        !atomic.some((rect) => {
          return rect.top + 0.5 < value && rect.bottom - 0.5 > value;
        })
      );
    })
    .sort((a, b) => {
      return a - b;
    });
  const lineBoundaries = atomic
    .map((rect) => {
      return Math.ceil(rect.bottom);
    })
    .filter((value) => {
      return (
        value > 0 &&
        value <= height &&
        !atomic.some((rect) => {
          return rect.top + 0.5 < value && rect.bottom - 0.5 > value;
        })
      );
    })
    .sort((a, b) => {
      return a - b;
    });
  return { preferred, lineBoundaries };
}

/** Rasterization happens before the Worker: DOM and browser layout cannot cross it. */
export async function renderHtmlPreviewImages(
  block: HtmlPreviewBlock,
  imageUrls: ReadonlyMap<string, string>,
  baseUrl: string,
  signal: AbortSignal,
): Promise<PdfRasterImage[]> {
  const template = createHtmlPreviewTemplate(block, baseUrl);
  const replacements = new Map<string, string>();
  for (const reference of template.images) {
    replacements.set(
      reference,
      await htmlPreviewImageData(imageUrls.get(reference) ?? reference, signal),
    );
    signal.throwIfAborted();
  }
  const frame = document.createElement("iframe");
  frame.setAttribute("sandbox", "allow-same-origin");
  frame.setAttribute("aria-hidden", "true");
  frame.tabIndex = -1;
  frame.width = String(PRINT_WIDTH);
  // The export viewport must match the raster width even when the host has a
  // responsive iframe rule; otherwise computed grid columns are clipped.
  frame.style.width = `${PRINT_WIDTH}px`;
  frame.height = "1";
  frame.className = "pointer-events-none fixed -left-[10000px] top-0 border-0";
  const remove = () => {
    return frame.remove();
  };
  signal.addEventListener("abort", remove, { once: true });
  document.body.append(frame);
  const render = async (): Promise<PdfRasterImage[]> => {
    const prepared = createHtmlPreviewTemplate(block, baseUrl, replacements);
    const root = await loadHtmlPreviewFrame(frame, prepared.html, signal);
    signal.throwIfAborted();
    for (const details of root.querySelectorAll("details")) {
      details.open = true;
    }
    measureHtmlPreviewFrame(frame);
    const height = Math.max(
      1,
      Math.ceil(
        Math.max(root.getBoundingClientRect().height, root.scrollHeight),
      ),
    );
    if (
      height < 1 ||
      height > 16_000 ||
      PRINT_WIDTH * height * 4 > MAX_CANVAS_PIXELS
    ) {
      throw new Error("HTML preview is too large to export");
    }
    const canvas = await toCanvas(root, {
      width: PRINT_WIDTH,
      height,
      pixelRatio: 2,
      skipFonts: true,
      backgroundColor: "#ffffff",
    });
    signal.throwIfAborted();
    const { preferred, lineBoundaries } = pageBoundaries(root, height);
    const images: PdfRasterImage[] = [];
    let offset = 0;
    while (offset < height) {
      const limit = Math.min(height, offset + PRINT_HEIGHT);
      const end =
        limit === height
          ? height
          : (preferred
              .filter((value) => {
                return value > offset && value <= limit;
              })
              .at(-1) ??
            lineBoundaries
              .filter((value) => {
                return value > offset && value <= limit;
              })
              .at(-1) ??
            preferred.find((value) => {
              return value > limit;
            }) ??
            height);
      const page = document.createElement("canvas");
      page.width = canvas.width;
      page.height = Math.max(1, (end - offset) * 2);
      const context = page.getContext("2d");
      if (!context) {
        throw new Error("HTML preview canvas is unavailable");
      }
      context.drawImage(
        canvas,
        0,
        offset * 2,
        canvas.width,
        page.height,
        0,
        0,
        page.width,
        page.height,
      );
      images.push({
        dataUrl: page.toDataURL("image/png"),
        width: PRINT_WIDTH,
        height: end - offset,
      });
      page.width = 0;
      page.height = 0;
      offset = end;
    }
    canvas.width = 0;
    canvas.height = 0;
    return images;
  };
  const [rendering] = await Promise.allSettled([render()]);
  signal.removeEventListener("abort", remove);
  frame.remove();
  if (rendering.status === "rejected") {
    throw rendering.reason;
  }
  return rendering.value;
}
