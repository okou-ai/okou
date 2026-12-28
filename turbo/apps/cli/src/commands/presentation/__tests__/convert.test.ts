/**
 * Tests for okou presentation convert.
 *
 * Mocks only the external binaries (agent-browser and the npm/tar fetch of the
 * renderer bundle). Command parsing, artifact transfer,
 * and coverage grading run unchanged. Browser layout and renderer fidelity need
 * real-browser comparisons using the focused HTML fixtures beside this test.
 */
import {
  existsSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "fs";
import { tmpdir } from "os";
import { join } from "path";
import { Script } from "vm";
import { crc32, inflateRawSync } from "zlib";

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { capturedRunToken } from "../../../test/fixtures/captured-run-token";
import { presentationCommand } from "../index";

/** Named here rather than imported, so the published address stays pinned. */
const RENDERER_BUNDLE = "dom-to-pptx.bundle.js";
const RENDERER_CDN = `https://cdn.jsdelivr.net/npm/dom-to-pptx@2.1.2/dist/${RENDERER_BUNDLE}`;

/** Slide XML representing the renderer's artifact, including its text policy. */
function slideXml(texts: readonly string[]): string {
  const runs = texts
    .map((text) => {
      return (
        `<a:p><a:r><a:rPr lang="en-US" sz="7680" dirty="0">` +
        `<a:latin typeface="Lexend"/><a:ea typeface="Lexend"/>` +
        `</a:rPr><a:t>${text}</a:t></a:r></a:p>`
      );
    })
    .join("");
  return (
    `<?xml version="1.0" encoding="UTF-8"?><p:sld xmlns:a="a" xmlns:p="p" xmlns:r="r"><p:cSld><p:spTree>` +
    `<p:sp><p:spPr><a:xfrm><a:off x="0" y="86"/><a:ext cx="100" cy="100"/></a:xfrm></p:spPr>` +
    `<p:txBody><a:bodyPr wrap="square" lIns="0" rIns="0"><a:spAutoFit/></a:bodyPr>` +
    `${runs}</p:txBody></p:sp>` +
    `</p:spTree></p:cSld></p:sld>`
  );
}

/**
 * A renderer artifact constructed independently of the command. Include a
 * directory entry and stored contents to verify unrelated package parts survive
 * geometry corrections, not just the slide strings the verifier reads.
 */
function storedZip(entries: readonly (readonly [string, string])[]): Buffer {
  const locals: Buffer[] = [];
  const central: Buffer[] = [];
  let offset = 0;
  for (const [name, text] of entries) {
    const rawName = Buffer.from(name, "utf8");
    const content = Buffer.from(text, "utf8");
    const local = Buffer.alloc(30);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);
    local.writeUInt32LE(crc32(content), 14);
    local.writeUInt32LE(content.length, 18);
    local.writeUInt32LE(content.length, 22);
    local.writeUInt16LE(rawName.length, 26);
    locals.push(local, rawName, content);

    const entry = Buffer.alloc(46);
    entry.writeUInt32LE(0x02014b50, 0);
    entry.writeUInt16LE(20, 4);
    entry.writeUInt16LE(20, 6);
    entry.writeUInt32LE(crc32(content), 16);
    entry.writeUInt32LE(content.length, 20);
    entry.writeUInt32LE(content.length, 24);
    entry.writeUInt16LE(rawName.length, 28);
    entry.writeUInt32LE(offset, 42);
    central.push(entry, rawName);
    offset += local.length + rawName.length + content.length;
  }
  const directory = Buffer.concat(central);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(entries.length, 8);
  end.writeUInt16LE(entries.length, 10);
  end.writeUInt32LE(directory.length, 12);
  end.writeUInt32LE(offset, 16);
  return Buffer.concat([...locals, directory, end]);
}

/** Reads a produced deck the way a consumer would, without the command's writer. */
function readZip(archive: Buffer): Map<string, string> {
  const out = new Map<string, string>();
  const end = archive.lastIndexOf(Buffer.from([0x50, 0x4b, 0x05, 0x06]));
  const count = archive.readUInt16LE(end + 10);
  let offset = archive.readUInt32LE(end + 16);
  for (let index = 0; index < count; index += 1) {
    const method = archive.readUInt16LE(offset + 10);
    const compressedSize = archive.readUInt32LE(offset + 20);
    const nameLength = archive.readUInt16LE(offset + 28);
    const extraLength = archive.readUInt16LE(offset + 30);
    const commentLength = archive.readUInt16LE(offset + 32);
    const localOffset = archive.readUInt32LE(offset + 42);
    const name = archive
      .subarray(offset + 46, offset + 46 + nameLength)
      .toString("utf8");
    const start =
      localOffset +
      30 +
      archive.readUInt16LE(localOffset + 26) +
      archive.readUInt16LE(localOffset + 28);
    const raw = archive.subarray(start, start + compressedSize);
    out.set(name, (method === 8 ? inflateRawSync(raw) : raw).toString("utf8"));
    offset += 46 + nameLength + extraLength + commentLength;
  }
  return out;
}

const state = {
  /** Text the fake page reports, which the produced deck must account for. */
  pageTexts: ["Hello deck", "Second line"] as string[],
  /** Text the fake renderer writes into the deck; differs to force a shortfall. */
  deckTexts: undefined as string[] | undefined,
  sourcePages: undefined as string[][] | undefined,
  clippedSource: [] as { original: string; visible: string }[][],
  unsupported: [] as {
    page: number;
    tag: string;
    images: number;
    feature?: string;
    reason?: string;
  }[],
  deckPages: undefined as string[][] | undefined,
  slideXml: undefined as string[] | undefined,
  textBoxes: [] as {
    x: number;
    y: number;
    w: number;
    h: number;
    eastAsianFont: string;
    complexFont: string;
    strike: boolean;
    underlineColor: string;
    underlineWidth: number;
  }[],
  tables: [] as {
    x: number;
    y: number;
    w: number;
    h: number;
    rows: number[];
    fills: string[][];
  }[],
  orderedLists: [] as {
    x: number;
    y: number;
    w: number;
    h: number;
    numbers: number[];
    markers: {
      color: string;
      font: string;
      size: number;
      gap: number;
      offset: number;
      leading: number;
    }[];
  }[],
  roundedTextShapes: [] as {
    rendered: { x: number; y: number; w: number; h: number };
    measured: { x: number; y: number; w: number; h: number };
    singleLine: boolean;
  }[],
  /** Every expression the command evaluated in the page, in order. */
  evaluated: [] as string[],
  openedUrls: [] as string[],
  slideCount: 2,
  /** Base64 the fake page holds for the chunked transfer. */
  transferable: "",
  nativePaint: {} as Record<string, unknown>,
  snapshotFailure: false,
};

function deckBase64(): string {
  const document = (index: number): string | undefined => {
    const value = state.slideXml?.[index];
    if (value === undefined || value.includes("<p:sld ")) return value;
    return slideXml([]).replace(
      /<p:spTree>[\s\S]*?<\/p:spTree>/u,
      `<p:spTree>${value}</p:spTree>`,
    );
  };
  const texts = state.deckTexts ?? state.pageTexts;
  const entries: (readonly [string, string])[] = [
    ["[Content_Types].xml", "<Types/>"],
    ["ppt/media/", ""],
    [
      "ppt/presentation.xml",
      '<p:presentation xmlns:p="p"><p:sldSz cx="12192000" cy="6858000"/></p:presentation>',
    ],
    [
      "ppt/slides/slide1.xml",
      document(0) ?? slideXml(state.deckPages?.[0] ?? texts.slice(0, 1)),
    ],
    [
      "ppt/slides/slide2.xml",
      document(1) ?? slideXml(state.deckPages?.[1] ?? texts.slice(1)),
    ],
  ];
  return storedZip(entries).toString("base64");
}

/** Answers the page scripts the command evaluates, in the order it evaluates them. */
function fakeEval(expression: string): string {
  // The external browser rejects malformed injected code before evaluating it.
  new Script(expression);
  state.evaluated.push(expression);
  // agent-browser prints the evaluated value JSON-encoded, and the page scripts
  // already stringify their result, so a string answer is encoded twice.
  const encoded = (value: unknown): string => {
    return JSON.stringify(JSON.stringify(value));
  };

  // Ordered most specific first: the selector probe also queries and reads
  // `.length`, so a looser branch above it would answer for both.
  if (expression.includes("scored.sort")) return encoded(".stage");
  if (expression.includes("No visible slide supplies")) return "0";
  if (expression.includes("data-okou-capture-")) return "1";
  if (expression.includes("const d = getComputedStyle(node).d"))
    return encoded([]);
  if (expression.includes("window.__okouRestoreLayout =")) {
    return encoded({
      pages: (
        state.sourcePages ?? [
          state.pageTexts.slice(0, 1),
          state.pageTexts.slice(1),
        ]
      ).map((texts, index) => {
        return {
          width: 1600,
          height: 900,
          texts,
          clippedSource: state.clippedSource[index],
          tables: state.tables,
          orderedLists: index === 0 ? state.orderedLists : [],
          textBoxes: state.textBoxes,
          roundedTextShapes: index === 0 ? state.roundedTextShapes : [],
        };
      }),
      activated: 0,
      fragmented: 0,
    });
  }
  if (expression.includes("exportToPptx")) {
    state.transferable = deckBase64();
    return encoded({
      slides: state.slideCount,
      unsupported: state.unsupported,
      nativePaint: state.nativePaint,
      length: state.transferable.length,
    });
  }
  const slice = /__okouPptx\.slice\((\d+),(\d+)\)/u.exec(expression);
  if (slice) {
    return encoded(
      state.transferable.slice(Number(slice[1]), Number(slice[2])),
    );
  }
  // awaitSlides reads a count, and the remaining scripts return a plain 1.
  if (
    expression.includes("querySelectorAll(") &&
    expression.includes(".length")
  ) {
    return String(state.slideCount);
  }
  return "1";
}

vi.mock("child_process", () => {
  return {
    execFileSync: vi.fn(
      (
        command: string,
        args: readonly string[],
        options?: { cwd?: string },
      ) => {
        if (command === "agent-browser") {
          const verb = args[args.indexOf("--allow-file-access") + 1];
          if (verb === "eval") {
            return fakeEval(args[args.length - 1] ?? "");
          }
          if (verb === "open") {
            state.openedUrls.push(args[args.length - 1] ?? "");
          }
          return "";
        }
        if (command === process.execPath) {
          if (state.snapshotFailure)
            throw new Error(
              "wss://private-layout-endpoint?secret=secret-value",
            );
          return "[]";
        }
        if (command === "npm") {
          // `npm pack` writes a tarball the command then unpacks.
          writeFileSync(join(options?.cwd ?? ".", "renderer.tgz"), "tarball");
          return "";
        }
        if (command === "tar") {
          const target = args[args.indexOf("-C") + 1] ?? ".";
          writeFileSync(
            join(target, "dom-to-pptx.bundle.js"),
            [
              "      if (result) {\n        if (result.items) {",
              "items.push(bgItem);",
              "async function elementToCanvasImage(node, widthPx, heightPx) {",
              "async function capturePseudoElementCanvas(node, pseudoType, widthPx, heightPx) {",
              "const elements = Array.isArray(target) ? target : [target];",
              "async function fontToEot(typeOrSubsets, fontBufferOrWasmUrl, wasmUrl) {",
              "fontFace: style.fontFamily.split(',')[0].replace(/['\"]/g, ''),",
              "bold: parseInt(style.fontWeight) >= 600,",
              "italic: style.fontStyle === 'italic',",
              "console.warn(`Failed to embed font family: ${fontCfg.name}`, e);",
              "const result = prepareRenderItem(node,",
              "if (node.nodeType === 1) {\n      const beforeStyle",
              "if (node.nodeType === 1) {\n      const afterStyle",
              "if ((nodeTag === 'ul' || nodeTag === 'ol') && !isComplexHierarchy(node))",
              "return compareKeys(a.zIndex, b.zIndex);",
              "item.options.objectName = transportVal;",
              "cNvPr.setAttribute('name', shapeName);",
              "collect(root, []);",
              "${intTableNum * slide._slideNum + 1}",
              "strSlideXml += ' </a:outerShdw>';",
              "console.warn(`[pptx-normalizer] ${relativePath} has parser errors, skipping.`);\n          continue;",
              ...[
                "blur || 8",
                "offset || 4",
                "angle || 270",
                "opacity || 0.75",
              ].flatMap((value) => {
                return [
                  "slideItemObj.options.shadow." + value,
                  "slideItemObj.options.shadow." + value,
                ];
              }),
              "else if (opts.hyperlink) {\n          runProps += ' u=\"sng\"';",
            ].join("\n"),
          );
          return "";
        }
        throw new Error(`unexpected command: ${command}`);
      },
    ),
  };
});

const errorSpy = vi.spyOn(console, "error").mockImplementation(() => {});

function stderr(): string {
  return errorSpy.mock.calls
    .map((call) => {
      return String(call[0]);
    })
    .join("\n");
}

let workDir = "";
let cacheHome = "";
let deckPath = "";
let outPath = "";

async function convert(args: readonly string[]): Promise<void> {
  await presentationCommand.parseAsync(
    ["convert", "--input", deckPath, "--out", outPath, ...args],
    { from: "user" },
  );
}

describe("okou presentation convert", () => {
  beforeEach(() => {
    workDir = mkdtempSync(join(tmpdir(), "okou-convert-"));
    cacheHome = mkdtempSync(join(tmpdir(), "okou-convert-cache-"));
    deckPath = join(workDir, "deck.html");
    outPath = join(workDir, "out.pptx");
    writeFileSync(deckPath, "<html></html>");
    vi.stubEnv("OKOU_TOKEN", capturedRunToken());
    vi.stubEnv("XDG_CACHE_HOME", cacheHome);
    vi.spyOn(console, "log").mockImplementation(() => {});
    errorSpy.mockClear();
    state.pageTexts = ["Hello deck", "Second line"];
    state.deckTexts = undefined;
    state.sourcePages = undefined;
    state.clippedSource = [[], []];
    state.unsupported = [];
    state.nativePaint = {};
    state.snapshotFailure = false;
    state.deckPages = undefined;
    state.slideXml = undefined;
    state.textBoxes = [];
    state.tables = [];
    state.orderedLists = [];
    state.roundedTextShapes = [];
    state.evaluated = [];
    state.openedUrls = [];
    state.slideCount = 2;
    state.transferable = "";
  });

  afterEach(() => {
    rmSync(workDir, { force: true, recursive: true });
    rmSync(cacheHome, { force: true, recursive: true });
    vi.unstubAllEnvs();
    errorSpy.mockClear();
  });

  it("rejects a slide width that is not a positive number", async () => {
    await expect(convert(["--width", "0"])).rejects.toThrow(
      /positive number|process\.exit/u,
    );
  });

  it("reports clipped source text on its measured page", async () => {
    const clipped = {
      original: "Second line continues beyond the visible frame",
      visible: "Second line",
    };
    state.clippedSource = [[], [clipped]];

    await convert(["--json"]);

    const output: unknown = JSON.parse(
      String(vi.mocked(console.log).mock.calls.at(-1)?.[0]),
    );
    expect(output).toMatchObject({
      layout: { clippedSource: [{ page: 2, texts: [clipped] }] },
    });
    expect(existsSync(outPath)).toBe(true);
  });

  it("rejects incomplete clipping measurements before writing a deck", async () => {
    state.clippedSource = [];

    await expect(convert([])).rejects.toThrow(/process\.exit/u);

    expect(stderr()).toContain("clippedSource");
    expect(existsSync(outPath)).toBe(false);
  });

  it("holds measured geometry fixed without shrinking text or changing unrelated parts", async () => {
    await convert([]);
    const parts = readZip(readFileSync(outPath));
    expect(parts.get("[Content_Types].xml")).toBe("<Types/>");
    expect(parts.get("ppt/media/")).toBe("");
    expect(parts.get("ppt/slides/slide1.xml")).toBe(
      slideXml(["Hello deck"]).replace("<a:spAutoFit/>", "<a:noAutofit/>"),
    );
    expect(parts.get("ppt/slides/slide2.xml")).toBe(
      slideXml(["Second line"]).replace("<a:spAutoFit/>", "<a:noAutofit/>"),
    );
  });

  it.each([
    { rotation: 0, singleLine: false },
    { rotation: 480_000, singleLine: true },
    { rotation: -1_500_000, singleLine: false },
  ])(
    "separates rounded native paint at rotation $rotation and preserves measured singleLine=$singleLine",
    async ({ rotation, singleLine }) => {
      state.pageTexts = ["Rotated inline pill", "Second line"];
      const scale = (13.333 * 914_400) / 1600;
      const offsetY = (7.5 * 914_400 - 900 * scale) / 2;
      const rendered = {
        x: 944_023 / scale,
        y: (5_090_118 - offsetY) / scale,
        w: 1_729_697 / scale,
        h: 365_751 / scale,
      };
      const measured = {
        x: rendered.x + (rendered.w - 226.78125) / 2,
        y: rendered.y + (rendered.h - 48) / 2,
        w: 226.78125,
        h: 48,
      };
      state.roundedTextShapes = [{ rendered, measured, singleLine }];
      const transform = `<a:xfrm rot="${rotation.toString()}"><a:off x="944023" y="5090118"/><a:ext cx="1729697" cy="365751"/></a:xfrm>`;
      const measuredTransform = `<a:xfrm rot="${rotation.toString()}"><a:off x="${Math.round(measured.x * scale).toString()}" y="${Math.round(offsetY + measured.y * scale).toString()}"/><a:ext cx="${Math.round(measured.w * scale).toString()}" cy="${Math.round(measured.h * scale).toString()}"/></a:xfrm>`;
      const body =
        '<p:txBody><a:bodyPr wrap="square" lIns="167636" tIns="76198" rIns="167636" bIns="76198"><a:spAutoFit/></a:bodyPr>' +
        '<a:lstStyle/><a:p><a:r><a:rPr sz="1440"><a:solidFill><a:srgbClr val="1D4ED8"/></a:solidFill><a:hlinkClick r:id="rId3"/></a:rPr>' +
        "<a:t>Rotated inline pill</a:t></a:r></a:p></p:txBody>";
      const paint =
        `<p:spPr>${transform}<a:prstGeom prst="roundRect"><a:avLst><a:gd name="adj" fmla="val 50000"/></a:avLst></a:prstGeom>` +
        '<a:solidFill><a:srgbClr val="DBEAFE"/></a:solidFill><a:ln w="12700"><a:solidFill><a:srgbClr val="14243E"/></a:solidFill></a:ln>' +
        '<a:effectLst><a:outerShdw blurRad="12700" dist="12700" dir="2700000"><a:srgbClr val="000000"/></a:outerShdw></a:effectLst></p:spPr>';
      const metadata =
        '<p:nvSpPr><p:cNvPr id="9" name="Editable pill" descr="Source label"><a:hlinkClick r:id="rId4"/></p:cNvPr><p:cNvSpPr/><p:nvPr/></p:nvSpPr>';
      state.slideXml = [
        `<p:sld xmlns:a="a" xmlns:p="p" xmlns:r="r"><p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/></p:nvGrpSpPr>` +
          `<p:sp>${metadata}${paint}${body}</p:sp>` +
          '<p:pic><p:nvPicPr><p:cNvPr id="30" name="Existing image"/></p:nvPicPr></p:pic>' +
          "</p:spTree></p:cSld></p:sld>",
        slideXml(["Second line"]),
      ];
      await convert(["--verify"]);
      const xml = readZip(readFileSync(outPath)).get("ppt/slides/slide1.xml");
      expect(xml).toBeDefined();
      const shapes = [...(xml ?? "").matchAll(/<p:sp\b[\s\S]*?<\/p:sp>/gu)].map(
        (match) => {
          return match[0];
        },
      );
      expect(shapes).toHaveLength(2);
      const [background, foreground] = shapes;
      expect(background).toContain('id="31" name="Rounded background 31"');
      expect(background).toContain(paint.replace(transform, measuredTransform));
      expect(background).not.toContain("<p:txBody>");
      expect(background).not.toContain("Source label");
      expect(background).not.toContain("hlinkClick");
      expect(foreground).toContain(metadata);
      expect(foreground).toContain(measuredTransform);
      expect(foreground).toContain(
        body
          .replace("<a:spAutoFit/>", "<a:noAutofit/>")
          .replace('wrap="square"', `wrap="${singleLine ? "none" : "square"}"`),
      );
      expect(foreground).toContain('prst="rect"');
      expect(foreground).toContain(
        "<a:noFill/><a:ln><a:noFill/></a:ln><a:effectLst/>",
      );
      expect(foreground).not.toContain('val="DBEAFE"');
      expect(foreground).not.toContain("outerShdw");
      expect(xml?.match(/<a:t>Rotated inline pill<\/a:t>/gu)).toHaveLength(1);
      expect(xml?.match(/<p:cNvPr\b[^>]*\bid="\d+"/gu)).toHaveLength(4);
      expect(readZip(readFileSync(outPath)).get("[Content_Types].xml")).toBe(
        "<Types/>",
      );
    },
  );

  it("retains multiline paragraphs and unique identities when splitting multiple rounded shapes", async () => {
    state.pageTexts = ["First line", "Second line"];
    state.sourcePages = [
      ["First line", "Second line", "Additional label"],
      ["Second line"],
    ];
    const rounded = (id: number, texts: readonly string[]): string => {
      return (
        `<p:sp><p:nvSpPr><p:cNvPr id="${id.toString()}" name="Rounded text"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>` +
        '<p:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="1000" cy="1000"/></a:xfrm>' +
        '<a:prstGeom prst="roundRect"><a:avLst/></a:prstGeom></p:spPr>' +
        '<p:txBody><a:bodyPr wrap="square" lIns="0" tIns="0" rIns="0" bIns="0"><a:spAutoFit/></a:bodyPr>' +
        texts
          .map((text) => {
            return `<a:p><a:r><a:t>${text}</a:t></a:r></a:p>`;
          })
          .join("") +
        "</p:txBody></p:sp>"
      );
    };
    state.slideXml = [
      `<p:sld xmlns:a="a" xmlns:p="p" xmlns:r="r"><p:cSld><p:spTree>${rounded(7, ["First line", "Second line"])}${rounded(21, ["Additional label"])}</p:spTree></p:cSld></p:sld>`,
      slideXml(["Second line"]),
    ];
    await convert(["--verify"]);
    const xml = readZip(readFileSync(outPath)).get("ppt/slides/slide1.xml");
    const ids = [...(xml ?? "").matchAll(/<p:cNvPr\b[^>]*\bid="(\d+)"/gu)].map(
      (match) => {
        return match[1];
      },
    );
    expect(ids).toEqual(["22", "7", "23", "21"]);
    expect(new Set(ids).size).toBe(4);
    expect(xml?.match(/<a:bodyPr wrap="square"/gu)).toHaveLength(2);
    expect(xml?.match(/<a:p>/gu)).toHaveLength(3);
    expect(xml?.match(/<a:t>/gu)).toHaveLength(3);
  });

  it("preserves ordered-list start and explicit item values", async () => {
    state.slideXml = [
      slideXml(["Eight", "Twelve", "Thirteen"])
        .replaceAll(
          "<a:p>",
          '<a:p><a:pPr><a:buAutoNum type="arabicPeriod" startAt="1"/></a:pPr>',
        )
        .replace(
          '<a:bodyPr wrap="square">',
          '<a:bodyPr wrap="square" lIns="0">',
        ),
      slideXml(["Second line"]),
    ];
    state.orderedLists = [
      {
        x: 0,
        y: 0,
        w: 100,
        h: 100,
        numbers: [8, 12, 13],
        markers: [8, 12, 13].map(() => {
          return {
            color: "2563EB",
            font: "Liberation Sans",
            size: 32,
            gap: 30,
            offset: 0,
            leading: 0,
          };
        }),
      },
    ];
    await convert([]);
    const xml = readZip(readFileSync(outPath)).get("ppt/slides/slide1.xml");
    expect(xml).toContain('startAt="8"');
    expect(xml).toContain('startAt="12"');
    expect(xml).toContain('startAt="13"');
    expect(xml).toContain('<a:buClr><a:srgbClr val="2563EB"/></a:buClr>');
    expect(xml).toContain('<a:buFont typeface="Liberation Sans"/>');
    expect(xml).toContain('marL="228594" indent="-228594"');
  });

  it("rejects ordered-list geometry with a mismatched paragraph count", async () => {
    state.slideXml = [
      slideXml(["Eight"]).replace(
        "<a:p>",
        '<a:p><a:pPr><a:buAutoNum type="arabicPeriod" startAt="1"/></a:pPr>',
      ),
      slideXml(["Second line"]),
    ];
    state.orderedLists = [
      {
        x: 0,
        y: 0,
        w: 100,
        h: 100,
        numbers: [8, 9],
        markers: [8, 9].map(() => {
          return {
            color: "2563EB",
            font: "Liberation Sans",
            size: 32,
            gap: 30,
            offset: 0,
            leading: 0,
          };
        }),
      },
    ];
    await expect(convert([])).rejects.toThrow(/process\.exit/u);
    expect(stderr()).toContain("paragraphs disagree with browser items");
  });

  it("reads the cached renderer into a local deck", async () => {
    await convert([]);

    expect(state.evaluated.join("")).toContain(
      `file://${join(cacheHome, "okou", "presentation-convert", "native-v3", RENDERER_BUNDLE)}`,
    );
  });

  it("serves the renderer over the network to a hosted deck", async () => {
    await presentationCommand.parseAsync(
      ["convert", "--input", "https://example.com/deck", "--out", outPath],
      { from: "user" },
    );

    // A browser refuses a file:// script from a network origin, so a hosted
    // deck has to be handed the published artifact instead of this cache.
    const evaluated = state.evaluated.join("");
    expect(evaluated).toContain(RENDERER_CDN);
    expect(evaluated).not.toContain("file://");
    // Nothing on this machine is needed, so nothing is fetched into the cache.
    expect(
      existsSync(
        join(
          cacheHome,
          "okou",
          "presentation-convert",
          "native-v3",
          RENDERER_BUNDLE,
        ),
      ),
    ).toBe(false);
  });

  it("passes verification when every source string reaches the deck", async () => {
    await expect(convert(["--verify"])).resolves.toBeUndefined();
    const output = vi.mocked(console.log).mock.calls.flat().join("\n");
    expect(output).toContain("Presentation converted");
    expect(output).toContain(`okou web upload-file -f ${outPath}`);
  });

  it("reports unsupported image exports and retains the native source text diagnostic", async () => {
    state.unsupported = [{ page: 1, tag: "DIV", images: 1 }];
    state.deckPages = [[], ["Second line"]];
    await expect(convert(["--verify", "--json"])).rejects.toThrow(
      /process\.exit/u,
    );
    const output = String(vi.mocked(console.log).mock.calls[0]?.[0]);
    expect(JSON.parse(output)).toMatchObject({
      verify: { sourceStrings: 2, matchedStrings: 1, scope: "native-text" },
      unsupported: [{ page: 1, tag: "DIV", images: 1 }],
    });
    expect(existsSync(outPath)).toBe(true);
  });

  it("requires separate native characters for a title and its repeated single-character label", async () => {
    state.sourcePages = [["Heading includes Q", "Q"], []];
    state.deckPages = [["Heading includes Q"], []];
    await expect(convert(["--verify", "--json"])).rejects.toThrow(
      /process\.exit/u,
    );
    const output = String(vi.mocked(console.log).mock.calls[0]?.[0]);
    expect(JSON.parse(output)).toMatchObject({
      verify: { missing: ["Page 1: Q"], matchedStrings: 1, sourceStrings: 2 },
    });
  });

  it("matches whole entries before their prefixes when native drawing order differs", async () => {
    state.sourcePages = [["A", "AB"], []];
    state.deckPages = [["AB", "A"], []];
    await expect(convert(["--verify"])).resolves.toBeUndefined();
  });

  it.each(["Hellodeck", "hello deck"])(
    "rejects lost whitespace or changed case: %s",
    async (rendered) => {
      state.sourcePages = [["Hello deck"], []];
      state.deckPages = [[rendered], []];
      await expect(convert(["--verify", "--json"])).rejects.toThrow(
        /process\.exit/u,
      );
      expect(String(vi.mocked(console.log).mock.calls.at(-1)?.[0])).toContain(
        "Page 1: Hello deck",
      );
    },
  );

  it("sanitizes browser protocol failures and restores the borrowed page", async () => {
    state.snapshotFailure = true;
    await expect(convert(["--session", "existing"])).rejects.toThrow(
      /process\.exit/u,
    );
    expect(stderr()).toContain("Cannot capture the selected browser");
    expect(stderr()).not.toContain("secret-value");
    expect(state.evaluated.at(-1)).toBe("window.__okouRestoreLayout?.()");
  });

  it("writes native paint by object identity without changing custom paths or border fills", async () => {
    const path =
      '<a:custGeom><a:pathLst><a:path w="100" h="100"><a:moveTo><a:pt x="0" y="0"/></a:moveTo><a:lnTo><a:pt x="100" y="100"/></a:lnTo></a:path></a:pathLst></a:custGeom>';
    const border =
      '<a:ln w="12700"><a:solidFill><a:srgbClr val="123456"/></a:solidFill></a:ln>';
    const paint =
      '<p:sp><p:nvSpPr><p:cNvPr id="2" name="gradient-owner"/></p:nvSpPr><p:spPr>' +
      path +
      '<a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill>' +
      border +
      "</p:spPr></p:sp>";
    state.slideXml = [
      paint +
        paint
          .replace('name="gradient-owner"', 'name="same-position-unrelated"')
          .replace('id="2"', 'id="3"'),
      slideXml([]),
    ];
    state.nativePaint = {
      "1": {
        "gradient-owner": {
          fill: {
            kind: "linear",
            angle: 45,
            stops: [
              { position: 0, color: "2563EB", alpha: 1 },
              { position: 1, color: "F43F5E", alpha: 0.5 },
            ],
          },
        },
      },
    };
    await convert([]);
    const slide =
      readZip(readFileSync(outPath)).get("ppt/slides/slide1.xml") ?? "";
    const shapes = slide.match(/<p:sp>[\s\S]*?<\/p:sp>/gu) ?? [];
    expect(shapes).toHaveLength(2);
    expect(shapes[0]).toContain(path);
    expect(shapes[0]).toContain(border);
    expect(shapes[0]).toContain("</a:custGeom><a:gradFill");
    expect(shapes[0]).toContain("</a:gradFill><a:ln");
    expect(shapes[1]).not.toContain("<a:gradFill");
    expect(shapes[1]).toContain('val="FFFFFF"');
  });

  it("rejects duplicate generated text even at full source coverage", async () => {
    state.sourcePages = [["01", "Plan"], []];
    state.deckPages = [["01", "Plan", "01"], []];
    await expect(convert(["--verify", "--json"])).rejects.toThrow(
      /process\.exit/u,
    );
    expect(stderr()).toContain("Unexpected native text");
    expect(String(vi.mocked(console.log).mock.calls.at(-1)?.[0])).toContain(
      '"unexpected":["Page 1: 01"]',
    );
  });

  it("groups measured equation glyphs with unique identities and native coordinates", async () => {
    const shape = (id: number, text: string) => {
      return `<p:sp><p:nvSpPr><p:cNvPr id="${id}" name="math-${id}"/></p:nvSpPr><p:spPr><a:xfrm><a:off x="100" y="200"/><a:ext cx="1000" cy="500"/></a:xfrm></p:spPr><p:txBody><a:bodyPr/><a:lstStyle/><a:p><a:r><a:t>${text}</a:t></a:r></a:p></p:txBody></p:sp>`;
    };
    state.slideXml = [shape(2, "x") + shape(3, "2"), slideXml([])];
    state.nativePaint = {
      "1": { "math-2": { mathGroup: 7 }, "math-3": { mathGroup: 7 } },
    };
    await convert([]);
    const slide =
      readZip(readFileSync(outPath)).get("ppt/slides/slide1.xml") ?? "";
    expect(slide).toContain('<p:cNvPr id="4" name="okou-equation-7"');
    expect(slide).toContain(
      '<a:chOff x="100" y="200"/><a:chExt cx="1000" cy="500"/>',
    );
    expect(slide.match(/name="math-2"/gu)).toHaveLength(1);
    expect(slide.match(/name="math-3"/gu)).toHaveLength(1);
    expect(slide).toContain("<a:t>x</a:t>");
    expect(slide).toContain("<a:t>2</a:t>");
  });

  it("keeps separate shadow layers editable with their paint, cutouts and order", async () => {
    const path =
      '<a:custGeom><a:pathLst><a:path w="1000" h="500"><a:moveTo><a:pt x="0" y="0"/></a:moveTo><a:lnTo><a:pt x="1000" y="0"/></a:lnTo><a:lnTo><a:pt x="1000" y="500"/></a:lnTo><a:close/><a:moveTo><a:pt x="50" y="50"/></a:moveTo><a:lnTo><a:pt x="50" y="450"/></a:lnTo><a:lnTo><a:pt x="950" y="450"/></a:lnTo><a:close/></a:path></a:pathLst></a:custGeom>';
    const shape = (id: number) => {
      return `<p:sp><p:nvSpPr><p:cNvPr id="${id}" name="shadow-${id}"/></p:nvSpPr><p:spPr><a:xfrm><a:off x="${id * 100}" y="200"/><a:ext cx="1000" cy="500"/></a:xfrm>${path}<a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill></p:spPr></p:sp>`;
    };
    state.slideXml = [shape(2) + shape(3) + shape(4), slideXml([])];
    state.nativePaint = {
      "1": {
        "shadow-2": {
          shadowGroup: 1,
          fill: {
            kind: "solid",
            stops: [{ position: 0, color: "C7D2FE", alpha: 0.3 }],
          },
        },
        "shadow-3": {
          shadowGroup: 1,
          fill: {
            kind: "solid",
            stops: [{ position: 0, color: "C7D2FE", alpha: 0.5 }],
          },
        },
        "shadow-4": {
          shadowGroup: 2,
          fill: {
            kind: "solid",
            stops: [{ position: 0, color: "14B8A6", alpha: 1 }],
          },
        },
      },
    };
    await convert([]);
    const slide =
      readZip(readFileSync(outPath)).get("ppt/slides/slide1.xml") ?? "";
    const groups = slide.match(/<p:grpSp>[\s\S]*?<\/p:grpSp>/gu) ?? [];
    expect(groups).toHaveLength(2);
    expect(groups[0]).toContain('id="5" name="okou-shadow-1"');
    expect(groups[0]).toContain(
      '<a:chOff x="200" y="200"/><a:chExt cx="1100" cy="500"/>',
    );
    expect(groups[0]).toContain(
      '<a:srgbClr val="C7D2FE"><a:alpha val="30000"/>',
    );
    expect(groups[0]).toContain(
      '<a:srgbClr val="C7D2FE"><a:alpha val="50000"/>',
    );
    expect(groups[0]?.split(path)).toHaveLength(3);
    expect(groups[1]).toContain('id="6" name="okou-shadow-2"');
    expect(groups[1]).toContain(
      '<a:srgbClr val="14B8A6"><a:alpha val="100000"/>',
    );
    expect(groups[1]).toContain(path);
    expect(slide).not.toContain("<p:pic");
  });

  it("groups SVG paths and text without pictures and retains native stroke paint", async () => {
    const path =
      '<a:custGeom><a:pathLst><a:path w="1000" h="500"><a:moveTo><a:pt x="0" y="0"/></a:moveTo><a:cubicBezTo><a:pt x="100" y="0"/><a:pt x="900" y="500"/><a:pt x="1000" y="500"/></a:cubicBezTo></a:path></a:pathLst></a:custGeom>';
    const shape = (id: number, body: string) => {
      return `<p:sp><p:nvSpPr><p:cNvPr id="${id}" name="svg-${id}"/></p:nvSpPr><p:spPr><a:xfrm><a:off x="${id * 100}" y="200"/><a:ext cx="1000" cy="500"/></a:xfrm>${path}<a:noFill/><a:ln w="0"><a:noFill/></a:ln></p:spPr>${body}</p:sp>`;
    };
    state.sourcePages = [["Editable label"], []];
    state.slideXml = [
      shape(2, "") +
        shape(
          3,
          "<p:txBody><a:bodyPr/><a:lstStyle/><a:p><a:r><a:t>Editable label</a:t></a:r></a:p></p:txBody>",
        ),
      slideXml([]),
    ];
    state.nativePaint = {
      "1": {
        "svg-2": {
          svgGroup: 8,
          svgStroke: {
            color: "2563EB",
            alpha: 0.5,
            width: 4,
            cap: "round",
            join: "round",
            miterLimit: 4,
          },
        },
        "svg-3": { svgGroup: 8 },
      },
    };
    await convert(["--verify"]);
    const slide =
      readZip(readFileSync(outPath)).get("ppt/slides/slide1.xml") ?? "";
    expect(slide).toContain('<p:cNvPr id="4" name="okou-svg-8"');
    expect(slide).toContain('descr="Editable SVG shapes and text"');
    expect(slide).toContain(
      '<a:chOff x="200" y="200"/><a:chExt cx="1100" cy="500"/>',
    );
    expect(slide).toContain(
      '<a:ln w="30479" cap="rnd"><a:solidFill><a:srgbClr val="2563EB"><a:alpha val="50000"/></a:srgbClr></a:solidFill><a:prstDash val="solid"/><a:round/></a:ln>',
    );
    expect(slide.match(/<a:cubicBezTo>/gu)).toHaveLength(2);
    expect(slide).toContain("<a:t>Editable label</a:t>");
    expect(slide).not.toContain("<p:pic");
  });

  it("reports source SVG retained as a picture and fails native verification for its text", async () => {
    state.sourcePages = [["SVG label"], []];
    state.slideXml = [
      '<p:pic><p:nvPicPr><p:cNvPr id="2" name="Source SVG"/></p:nvPicPr></p:pic>',
      slideXml([]),
    ];
    state.unsupported = [
      {
        page: 1,
        tag: "svg",
        images: 0,
        feature: "svg-vector-image",
        reason:
          "Retained source SVG as a vector picture; native component editing is unavailable: SVG paint server",
      },
    ];
    await expect(convert(["--verify", "--json"])).rejects.toThrow(
      /process\.exit/u,
    );
    const output = String(vi.mocked(console.log).mock.calls[0]?.[0]);
    expect(JSON.parse(output)).toMatchObject({
      verify: { missing: ["Page 1: SVG label"], matchedStrings: 0 },
      unsupported: [{ feature: "svg-vector-image" }],
    });
    expect(
      readZip(readFileSync(outPath)).get("ppt/slides/slide1.xml"),
    ).toContain('name="Source SVG"');
  });

  it.each([
    {
      cap: "butt",
      join: "miter",
      expected: 'cap="flat"',
      ending: '<a:miter lim="400000"/>',
    },
    {
      cap: "square",
      join: "bevel",
      expected: 'cap="sq"',
      ending: "<a:bevel/>",
    },
  ])(
    "preserves SVG $cap caps and $join joins on a self-closing line",
    async ({ cap, join, expected, ending }) => {
      state.slideXml = [
        '<p:sp><p:nvSpPr><p:cNvPr id="2" name="outline"/></p:nvSpPr><p:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="1000" cy="500"/></a:xfrm><a:ln/></p:spPr></p:sp>',
        slideXml([]),
      ];
      state.nativePaint = {
        "1": {
          outline: {
            svgStroke: {
              color: "000000",
              alpha: 1,
              width: 2,
              cap,
              join,
              miterLimit: 4,
            },
          },
        },
      };
      await convert([]);
      const slide =
        readZip(readFileSync(outPath)).get("ppt/slides/slide1.xml") ?? "";
      expect(slide).toContain(expected);
      expect(slide).toContain(ending);
      expect(slide).not.toContain("<a:ln/>");
    },
  );

  it("writes source-image crop and grayscale for self-closing blip nodes", async () => {
    state.slideXml = [
      '<p:pic><p:nvPicPr><p:cNvPr id="2" name="source"/></p:nvPicPr><p:blipFill><a:blip r:embed="rId1"/><a:stretch><a:fillRect/></a:stretch></p:blipFill></p:pic>',
      slideXml([]),
    ];
    state.nativePaint = {
      "1": { source: { grayscale: true, crop: [0.25, 0, 0.25, 0] } },
    };
    await convert([]);
    const slide =
      readZip(readFileSync(outPath)).get("ppt/slides/slide1.xml") ?? "";
    expect(slide).toContain(
      '<a:blip r:embed="rId1"><a:grayscl/></a:blip><a:srcRect l="25000" t="0" r="25000" b="0"/>',
    );
    expect(slide).toContain("<a:stretch><a:fillRect/></a:stretch>");
  });

  it("preserves physical path coordinates while matching a CSS radial extent", async () => {
    state.slideXml = [
      '<p:sp><p:nvSpPr><p:cNvPr id="2" name="radial"/></p:nvSpPr><p:spPr><a:xfrm><a:off x="100" y="200"/><a:ext cx="1000" cy="500"/></a:xfrm><a:custGeom><a:pathLst><a:path w="1000" h="500"><a:moveTo><a:pt x="0" y="0"/></a:moveTo><a:lnTo><a:pt x="1000" y="500"/></a:lnTo></a:path></a:pathLst></a:custGeom></p:spPr></p:sp>',
      slideXml([]),
    ];
    state.nativePaint = {
      "1": {
        radial: {
          fill: {
            kind: "radial",
            center: [0.5, 0.5],
            radius: [1, 1],
            stops: [
              { position: 0, color: "FFFFFF", alpha: 1 },
              { position: 1, color: "000000", alpha: 1 },
            ],
          },
        },
      },
    };
    await convert([]);
    const slide =
      readZip(readFileSync(outPath)).get("ppt/slides/slide1.xml") ?? "";
    const off = /<a:off x="(-?\d+)" y="(-?\d+)"/u.exec(slide);
    const point = /<a:moveTo><a:pt x="(-?\d+)" y="(-?\d+)"/u.exec(slide);
    expect(Number(off?.[1]) + Number(point?.[1])).toBe(100);
    expect(Number(off?.[2]) + Number(point?.[2])).toBe(200);
    expect(slide).toContain('<a:ext cx="1414" cy="707"/>');
    expect(slide).toContain(
      '<a:fillToRect l="50000" t="50000" r="50000" b="50000"/>',
    );
    expect(slide).not.toContain("<p:pic");
  });

  it("rejects malformed presentation XML before writing a package", async () => {
    state.slideXml = [
      slideXml(["Label"]).replace("<a:xfrm>", "<a:innerShdw>"),
      slideXml([]),
    ];
    await expect(convert([])).rejects.toThrow(/process\.exit/u);
    expect(stderr()).toContain("Invalid presentation XML");
    expect(existsSync(outPath)).toBe(false);
  });

  it("rejects duplicate slide object identities before writing a package", async () => {
    state.slideXml = [
      slideXml(["Hello deck"]).replace(
        "<p:spPr>",
        '<p:nvSpPr><p:cNvPr id="2"/><p:cNvPr id="2"/></p:nvSpPr><p:spPr>',
      ),
      slideXml([]),
    ];
    await expect(convert([])).rejects.toThrow(/process\.exit/u);
    expect(stderr()).toContain("duplicate native object IDs");
    expect(existsSync(outPath)).toBe(false);
  });

  it("treats discretionary break markers as layout rather than missing letters", async () => {
    state.sourcePages = [["inter\u00adnational and zero\u200bwidth"], []];
    state.deckPages = [["international and zerowidth"], []];
    await expect(convert(["--verify"])).resolves.toBeUndefined();
  });

  it("passes verification when a string is split across runs", async () => {
    state.pageTexts = ["一个完整的句子"];
    state.deckPages = [["一个完整的", "句子"], []];
    state.slideCount = 2;
    await expect(convert(["--verify"])).resolves.toBeUndefined();
  });

  it("fails verification when the deck loses a source string", async () => {
    state.pageTexts = ["Kept heading", "Lost heading"];
    state.deckTexts = ["Kept heading", ""];
    await expect(convert(["--verify"])).rejects.toThrow(/process\.exit/u);
    expect(stderr()).toContain("coverage");
    expect(
      readZip(readFileSync(outPath)).get("ppt/slides/slide1.xml"),
    ).toContain("Kept heading");
  });

  it("does not let a matching title on another page conceal a blank page", async () => {
    state.sourcePages = [["Repeated title"], ["Repeated title"]];
    state.deckPages = [["Repeated title"], []];
    await expect(convert(["--verify", "--json"])).rejects.toThrow(
      /process\.exit/u,
    );
    expect(String(vi.mocked(console.log).mock.calls.at(-1)?.[0])).toContain(
      "Page 2: Repeated title",
    );
  });

  it("requires repeated occurrences on the same page", async () => {
    state.sourcePages = [["Repeated", "Repeated"], []];
    state.deckPages = [["Repeated"], []];
    await expect(convert(["--verify", "--json"])).rejects.toThrow(
      /process\.exit/u,
    );
    expect(String(vi.mocked(console.log).mock.calls.at(-1)?.[0])).toContain(
      "Page 1: Repeated",
    );
  });

  it("verifies visible single-character labels", async () => {
    state.sourcePages = [["Q"], []];
    state.deckPages = [[], []];
    await expect(convert(["--verify", "--json"])).rejects.toThrow(
      /process\.exit/u,
    );
    expect(String(vi.mocked(console.log).mock.calls.at(-1)?.[0])).toContain(
      "Page 1: Q",
    );
  });

  it("does not count fully transparent glyph fills as preserved native text", async () => {
    state.sourcePages = [["INVISIBLE"], []];
    state.slideXml = [
      slideXml(["INVISIBLE"]).replace(
        "<a:latin",
        '<a:solidFill><a:srgbClr val="000000"><a:alpha val="0"/></a:srgbClr></a:solidFill><a:latin',
      ),
      slideXml([]),
    ];
    await expect(convert(["--verify", "--json"])).rejects.toThrow(
      /process\.exit/u,
    );
    const output = String(vi.mocked(console.log).mock.calls.at(-1)?.[0]);
    expect(output).toContain("Page 1: INVISIBLE");
    expect(output).toContain('"scope":"native-text"');
    expect(output).toContain('"visualComparison":"not-performed"');
  });

  it("keeps per-frame script fonts and decorations without changing Latin typefaces", async () => {
    state.textBoxes = [
      {
        x: 0,
        y: 0,
        w: 100,
        h: 100,
        eastAsianFont: "Noto Sans CJK JP",
        complexFont: "",
        strike: true,
        underlineColor: "FF0000",
        underlineWidth: 2,
      },
    ];
    await convert([]);
    const slide =
      readZip(readFileSync(outPath)).get("ppt/slides/slide1.xml") ?? "";
    expect(slide).toContain('<a:latin typeface="Lexend"/>');
    expect(slide).toContain('<a:ea typeface="Noto Sans CJK JP"/>');
    expect(slide).toContain('strike="sngStrike"');
    expect(slide).toContain('wrap="none"');
    expect(slide).toContain('<a:uFill><a:solidFill><a:srgbClr val="FF0000"/>');
    expect(slide.indexOf("<a:uFill>")).toBeLessThan(slide.indexOf("<a:latin"));
    expect(slide).toContain('sz="7680"');
  });

  it("retains resolved embedded script fonts by object identity", async () => {
    state.slideXml = [
      slideXml(["Hello deck"]).replace(
        "<p:sp>",
        '<p:sp><p:nvSpPr><p:cNvPr id="2" name="okou-object-0"/></p:nvSpPr>',
      ),
      slideXml(["Second line"]),
    ];
    state.textBoxes = [
      {
        x: 0,
        y: 0,
        w: 100,
        h: 100,
        eastAsianFont: "Unembedded CSS fallback",
        complexFont: "",
        strike: false,
        underlineColor: "",
        underlineWidth: 0,
      },
    ];
    state.nativePaint = { "1": { "okou-object-0": { resolvedFonts: true } } };

    await convert([]);

    const entries = readZip(readFileSync(outPath));
    expect(entries.get("ppt/slides/slide1.xml")).toContain(
      '<a:ea typeface="Lexend"/>',
    );
    expect(entries.get("ppt/slides/slide1.xml")).not.toContain(
      "Unembedded CSS fallback",
    );
    expect(entries.get("ppt/slides/slide2.xml")).toContain(
      '<a:ea typeface="Unembedded CSS fallback"/>',
    );
  });

  it("retains canonical font provenance on the final shape without replacing embedded fonts", async () => {
    state.slideXml = [
      slideXml(["Hello deck"]).replace(
        "<p:sp>",
        '<p:sp><p:nvSpPr><p:cNvPr id="2" name="okou-object-0"/></p:nvSpPr>',
      ),
      slideXml(["Second line"]),
    ];
    state.nativePaint = {
      "1": {
        "okou-object-0": {
          resolvedFonts: true,
          textSource: {
            line: "owner-1-line-0",
            runs: [
              {
                text: "Hello deck",
                family:
                  "A complete family name longer than eighteen characters",
                weight: 500,
                italic: true,
              },
            ],
          },
        },
      },
    };
    await convert([]);
    const slide =
      readZip(readFileSync(outPath)).get("ppt/slides/slide1.xml") ?? "";
    expect(slide).toContain('<a:latin typeface="Lexend"/>');
    expect(slide).toContain(
      'uri="https://okou.ai/presentation/text-source/v1"',
    );
    expect(slide).toContain(
      '<okou:run family="A complete family name longer than eighteen characters" weight="500" italic="1">Hello deck</okou:run>',
    );
    expect(slide).toContain('line="owner-1-line-0"');
  });

  it("uses measured table row heights and fills without deleting border paint", async () => {
    const cell =
      '<a:tc><a:tcPr><a:lnL><a:solidFill><a:srgbClr val="123456"/></a:solidFill></a:lnL><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill></a:tcPr></a:tc>';
    const table = `<p:graphicFrame><p:xfrm><a:off x="0" y="0"/><a:ext cx="914400" cy="1"/></p:xfrm><a:tbl><a:tr h="0">${cell}</a:tr><a:tr h="0">${cell}</a:tr></a:tbl></p:graphicFrame>`;
    state.slideXml = [table, table];
    state.tables = [
      { x: 0, y: 0, w: 100, h: 60, rows: [20, 40], fills: [["ABCDEF"], [""]] },
    ];
    await convert([]);
    const slide =
      readZip(readFileSync(outPath)).get("ppt/slides/slide1.xml") ?? "";
    expect(slide).toContain('<a:tr h="182880">');
    expect(slide).toContain('<a:tr h="365760">');
    expect(slide).toContain('cy="548640"');
    expect(slide).toContain('<a:lnL><a:solidFill><a:srgbClr val="123456"/>');
    expect(slide).toContain('<a:solidFill><a:srgbClr val="ABCDEF"/>');
  });

  it("restores the borrowed page even when measured geometry disagrees", async () => {
    state.tables = [{ x: 0, y: 0, w: 100, h: 60, rows: [20, 40], fills: [] }];
    await expect(convert([])).rejects.toThrow(/process\.exit/u);
    expect(stderr()).toContain("Measured table was omitted");
    expect(state.evaluated.at(-1)).toBe("window.__okouRestoreLayout?.()");
  });

  it("waits for an explicit selector instead of the built-in candidates", async () => {
    await convert(["--selector", ".audit-page"]);

    expect(state.evaluated).toContain(
      'document.querySelectorAll(".audit-page").length',
    );
    expect(
      state.evaluated.some((script) => {
        return script.includes("scored.sort");
      }),
    ).toBe(false);
  });

  it("encodes spaces and hash characters in local file URLs", async () => {
    deckPath = join(workDir, "deck #tag.html");
    writeFileSync(deckPath, "<html></html>");
    await convert([]);

    expect(state.openedUrls.at(-1)).toContain("deck%20%23tag.html");
    expect(state.openedUrls.at(-1)).not.toContain("#");
  });

  it("reminds operators to visually verify converted slides with screenshot before uploading", async () => {
    const logSpy = vi.spyOn(console, "log").mockImplementation(() => {});
    try {
      await convert([]);
      const output = logSpy.mock.calls.flat().join("\n");
      expect(output).toContain(
        `okou presentation screenshot --input ${outPath} --out <preview-dir>`,
      );
      expect(output).toContain(`okou web upload-file -f ${outPath}`);
    } finally {
      logSpy.mockRestore();
    }

    const convertSubcommand = presentationCommand.commands.find((cmd) => {
      return cmd.name() === "convert";
    });
    let helpOutput = "";
    const stdoutSpy = vi
      .spyOn(process.stdout, "write")
      .mockImplementation((chunk) => {
        helpOutput += String(chunk);
        return true;
      });
    try {
      convertSubcommand?.outputHelp();
    } finally {
      stdoutSpy.mockRestore();
    }
    expect(helpOutput).toContain("Do not rely on CLI conversion alone.");
  });
});
