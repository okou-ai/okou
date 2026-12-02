import { posix } from "node:path";
import { crc32, inflateRawSync } from "node:zlib";
import { SaxesParser, type SaxesTagNS } from "saxes";
import type { PresentationInspection } from "@okouai/api-contracts/contracts/presentation-inspection";
import { safeSync } from "../utils";

export const MAX_PRESENTATION_INSPECTION_BYTES = 32 * 1024 * 1024;
const MAX_XML_BYTES = 2 * 1024 * 1024;
const MAX_TOTAL_XML_BYTES = 16 * 1024 * 1024;
const MAX_ENTRIES = 4096;
const PRESENTATION = Object.freeze([
  "http://schemas.openxmlformats.org/presentationml/2006/main",
  "http://purl.oclc.org/ooxml/presentationml/main",
]);
const DRAWING = Object.freeze([
  "http://schemas.openxmlformats.org/drawingml/2006/main",
  "http://purl.oclc.org/ooxml/drawingml/main",
]);
const DOCUMENT_RELATIONSHIPS = Object.freeze([
  "http://schemas.openxmlformats.org/officeDocument/2006/relationships",
  "http://purl.oclc.org/ooxml/officeDocument/relationships",
]);
const PACKAGE_RELATIONSHIPS =
  "http://schemas.openxmlformats.org/package/2006/relationships";

class UninspectablePresentation extends Error {
  constructor() {
    // Never include XML or speaker text in an error.
    super("Presentation content cannot be inspected safely");
  }
}

function requireContent(condition: unknown): asserts condition {
  if (!condition) {
    throw new UninspectablePresentation();
  }
}

interface ZipPart {
  readonly data: Buffer;
  readonly size: number;
  readonly compression: number;
  readonly checksum: number;
}

function validPartName(name: string): boolean {
  return (
    !name.startsWith("/") &&
    !name.startsWith("../") &&
    !name.includes("\\") &&
    !name.includes("\0") &&
    posix.normalize(name) === name
  );
}

function zipPart(
  bytes: Buffer,
  cursor: number,
  end: number,
  directory: number,
) {
  requireContent(
    cursor + 46 <= end && bytes.readUInt32LE(cursor) === 0x02_01_4b_50,
  );
  const flags = bytes.readUInt16LE(cursor + 8);
  const compression = bytes.readUInt16LE(cursor + 10);
  const compressed = bytes.readUInt32LE(cursor + 20);
  const size = bytes.readUInt32LE(cursor + 24);
  const nameLength = bytes.readUInt16LE(cursor + 28);
  const next =
    cursor +
    46 +
    nameLength +
    bytes.readUInt16LE(cursor + 30) +
    bytes.readUInt16LE(cursor + 32);
  const local = bytes.readUInt32LE(cursor + 42);
  requireContent(
    next <= end &&
      nameLength > 0 &&
      (flags & 0x20_41) === 0 &&
      (compression === 0 || compression === 8) &&
      bytes.readUInt16LE(cursor + 34) === 0 &&
      local + 30 <= directory &&
      bytes.readUInt32LE(local) === 0x04_03_4b_50,
  );
  const name = decodeXmlBytes(
    bytes.subarray(cursor + 46, cursor + 46 + nameLength),
  );
  const dataStart =
    local +
    30 +
    bytes.readUInt16LE(local + 26) +
    bytes.readUInt16LE(local + 28);
  requireContent(
    validPartName(name) &&
      bytes.readUInt16LE(local + 6) === flags &&
      bytes.readUInt16LE(local + 8) === compression &&
      bytes.readUInt16LE(local + 26) === nameLength &&
      bytes
        .subarray(local + 30, local + 30 + nameLength)
        .equals(bytes.subarray(cursor + 46, cursor + 46 + nameLength)) &&
      dataStart + compressed <= directory &&
      (compression !== 0 || compressed === size),
  );
  return {
    name,
    next,
    part: {
      data: bytes.subarray(dataStart, dataStart + compressed),
      size,
      compression,
      checksum: bytes.readUInt32LE(cursor + 16),
    },
  };
}

/** Only the ordinary single-disk ZIP used by PPTX; ZIP64/encrypted packages are unknown. */
function zipParts(bytes: Buffer): Map<string, ZipPart> {
  requireContent(
    bytes.length >= 22 && bytes.length <= MAX_PRESENTATION_INSPECTION_BYTES,
  );
  let end = bytes.length - 22;
  while (
    end >= Math.max(0, bytes.length - 65_557) &&
    !(
      bytes.readUInt32LE(end) === 0x06_05_4b_50 &&
      end + 22 + bytes.readUInt16LE(end + 20) === bytes.length
    )
  ) {
    end -= 1;
  }
  requireContent(end >= Math.max(0, bytes.length - 65_557));
  const count = bytes.readUInt16LE(end + 10);
  let cursor = bytes.readUInt32LE(end + 16);
  const directory = cursor;
  requireContent(
    bytes.readUInt16LE(end + 4) === 0 &&
      bytes.readUInt16LE(end + 6) === 0 &&
      bytes.readUInt16LE(end + 8) === count &&
      count > 0 &&
      count <= MAX_ENTRIES &&
      directory + bytes.readUInt32LE(end + 12) === end,
  );
  const parts = new Map<string, ZipPart>();
  for (let i = 0; i < count; i += 1) {
    const entry = zipPart(bytes, cursor, end, directory);
    requireContent(!parts.has(entry.name));
    parts.set(entry.name, entry.part);
    cursor = entry.next;
  }
  requireContent(cursor === end);
  return parts;
}

function decodeXmlBytes(bytes: Uint8Array): string {
  const encoding =
    bytes[0] === 0xff && bytes[1] === 0xfe
      ? "utf-16le"
      : bytes[0] === 0xfe && bytes[1] === 0xff
        ? "utf-16be"
        : "utf8";
  const decoded = safeSync(() => {
    return new TextDecoder(encoding, { fatal: true }).decode(bytes);
  });
  requireContent("ok" in decoded);
  return decoded.ok;
}

interface XmlNode {
  readonly tag: SaxesTagNS;
  readonly children: XmlNode[];
  hasText: boolean;
  // Only animation property names are retained. Speaker text is never retained.
  property: string;
}

function is(
  node: XmlNode,
  namespaces: readonly string[],
  local: string,
): boolean {
  return namespaces.includes(node.tag.uri) && node.tag.local === local;
}

function children(
  node: XmlNode,
  namespaces: readonly string[],
  local: string,
): XmlNode[] {
  return node.children.filter((item) => {
    return is(item, namespaces, local);
  });
}

function child(
  node: XmlNode,
  namespaces: readonly string[],
  local: string,
): XmlNode | undefined {
  return node.children.find((item) => {
    return is(item, namespaces, local);
  });
}

function attribute(
  node: XmlNode,
  local: string,
  namespaces: readonly string[] = [""],
): string | undefined {
  return Object.values(node.tag.attributes).find((item) => {
    return item.local === local && namespaces.includes(item.uri);
  })?.value;
}

function readXml(bytes: Buffer): XmlNode {
  const parser = new SaxesParser({ xmlns: true });
  const stack: XmlNode[] = [];
  let root: XmlNode | undefined;
  let nodes = 0;
  parser.on("doctype", () => {
    requireContent(false);
  });
  parser.on("error", () => {
    requireContent(false);
  });
  parser.on("opentag", (tag) => {
    nodes += 1;
    requireContent(
      stack.length < 64 &&
        nodes <= 100_000 &&
        !(
          tag.uri ===
            "http://schemas.openxmlformats.org/markup-compatibility/2006" &&
          tag.local === "AlternateContent"
        ),
    );
    const node: XmlNode = { tag, children: [], hasText: false, property: "" };
    const parent = stack.at(-1);
    if (parent) {
      parent.children.push(node);
    } else {
      root = node;
    }
    stack.push(node);
  });
  const text = (value: string) => {
    const current = stack.at(-1);
    if (current) {
      current.hasText ||= /[^\s\p{Cf}]/u.test(value);
      if (is(current, PRESENTATION, "attrName")) {
        current.property += value;
      }
    }
  };
  parser.on("text", text);
  parser.on("cdata", text);
  parser.on("closetag", () => {
    stack.pop();
  });
  parser.write(decodeXmlBytes(bytes)).close();
  requireContent(root);
  return root;
}

function xmlReader(parts: ReadonlyMap<string, ZipPart>) {
  let total = 0;
  return (name: string): XmlNode => {
    const part = parts.get(name);
    requireContent(part && part.size <= MAX_XML_BYTES);
    total += part.size;
    requireContent(total <= MAX_TOTAL_XML_BYTES);
    const expanded = safeSync(() => {
      return part.compression === 0
        ? part.data
        : inflateRawSync(part.data, {
            maxOutputLength: Math.max(1, part.size),
          });
    });
    if (!("ok" in expanded)) {
      const error = expanded.error;
      if (
        error instanceof Error &&
        "code" in error &&
        ["Z_DATA_ERROR", "Z_BUF_ERROR", "ERR_BUFFER_TOO_LARGE"].includes(
          String(error.code),
        )
      ) {
        throw new UninspectablePresentation();
      }
      throw error;
    }
    requireContent(
      expanded.ok.length === part.size && crc32(expanded.ok) === part.checksum,
    );
    return readXml(expanded.ok);
  };
}

interface Relationship {
  readonly target: string | undefined;
  readonly mode: string | undefined;
}

function relationships(
  source: string,
  kind: "officeDocument" | "slide" | "notesSlide",
  parts: ReadonlyMap<string, ZipPart>,
  read: (name: string) => XmlNode,
): Map<string, Relationship> {
  const name = source
    ? posix.join(
        posix.dirname(source),
        "_rels",
        `${posix.basename(source)}.rels`,
      )
    : "_rels/.rels";
  if (!parts.has(name)) {
    requireContent(source);
    return new Map();
  }
  const root = read(name);
  requireContent(
    root.tag.uri === PACKAGE_RELATIONSHIPS &&
      root.tag.local === "Relationships",
  );
  const result = new Map<string, Relationship>();
  for (const item of root.children) {
    requireContent(
      item.tag.uri === PACKAGE_RELATIONSHIPS &&
        item.tag.local === "Relationship",
    );
    const type = attribute(item, "Type");
    // Images, hyperlinks, layouts and notes masters are not inspection inputs.
    if (
      !DOCUMENT_RELATIONSHIPS.some((namespace) => {
        return type === `${namespace}/${kind}`;
      })
    ) {
      continue;
    }
    const id = attribute(item, "Id");
    requireContent(id && !result.has(id));
    result.set(id, {
      target: attribute(item, "Target"),
      mode: attribute(item, "TargetMode"),
    });
  }
  return result;
}

function relationshipTarget(
  source: string,
  relationship: Relationship,
  parts: ReadonlyMap<string, ZipPart>,
): string {
  const { target, mode } = relationship;
  requireContent(target && (!mode || mode === "Internal"));
  const decoded = safeSync(() => {
    return decodeURIComponent(target);
  });
  requireContent(
    "ok" in decoded &&
      !decoded.ok.includes("\0") &&
      !/[\\?#]/u.test(decoded.ok) &&
      !decoded.ok.startsWith("//") &&
      !/^[a-z][a-z\d+.-]*:/iu.test(decoded.ok),
  );
  const resolved = posix.normalize(
    decoded.ok.startsWith("/")
      ? decoded.ok.slice(1)
      : posix.join(posix.dirname(source), decoded.ok),
  );
  requireContent(
    resolved !== ".." &&
      !resolved.startsWith("../") &&
      parts.has(resolved) &&
      !resolved.endsWith("/"),
  );
  return resolved;
}

function notesPresent(root: XmlNode): boolean {
  requireContent(is(root, PRESENTATION, "notes"));
  const tree = child(root, PRESENTATION, "cSld")?.children.find((node) => {
    return is(node, PRESENTATION, "spTree");
  });
  requireContent(tree);
  return children(tree, PRESENTATION, "sp").some((shape) => {
    const nonvisual = child(shape, PRESENTATION, "nvSpPr");
    const properties = nonvisual && child(nonvisual, PRESENTATION, "nvPr");
    const placeholder = properties && child(properties, PRESENTATION, "ph");
    if (!placeholder || attribute(placeholder, "type") !== "body") {
      return false;
    }
    const body = child(shape, PRESENTATION, "txBody");
    return (
      body &&
      children(body, DRAWING, "p").some((paragraph) => {
        return paragraph.children.some((run) => {
          // Automatic slide/date fields are notes chrome, even in a body placeholder.
          const authoredField =
            is(run, DRAWING, "fld") &&
            !/^(?:slidenum|datetime\d*|date|time)$/iu.test(
              attribute(run, "type") ?? "",
            );
          return (
            (is(run, DRAWING, "r") || authoredField) &&
            children(run, DRAWING, "t").some((text) => {
              return text.hasText;
            })
          );
        });
      })
    );
  });
}

const DRAWABLES: Readonly<Record<string, string>> = {
  sp: "nvSpPr",
  pic: "nvPicPr",
  graphicFrame: "nvGraphicFramePr",
  cxnSp: "nvCxnSpPr",
  grpSp: "nvGrpSpPr",
};
const VISUAL_BEHAVIORS = Object.freeze([
  "anim",
  "animClr",
  "animEffect",
  "animMotion",
  "animRot",
  "animScale",
]);

function isEffect(node: XmlNode | undefined): boolean {
  return (
    node !== undefined &&
    is(node, PRESENTATION, "cTn") &&
    (["clickEffect", "withEffect", "afterEffect"].includes(
      attribute(node, "nodeType") ?? "",
    ) ||
      ["entr", "exit", "emph", "path"].includes(
        attribute(node, "presetClass") ?? "",
      ))
  );
}

function visibilityAnimation(node: XmlNode, inEffect: boolean): boolean {
  if (!is(node, PRESENTATION, "set")) {
    return false;
  }
  const behavior = child(node, PRESENTATION, "cBhvr");
  if (
    !behavior ||
    !(inEffect || isEffect(child(behavior, PRESENTATION, "cTn")))
  ) {
    return false;
  }
  const names = child(behavior, PRESENTATION, "attrNameLst");
  const to = child(node, PRESENTATION, "to");
  const value = to && child(to, PRESENTATION, "strVal");
  return (
    names !== undefined &&
    value !== undefined &&
    children(names, PRESENTATION, "attrName").some((name) => {
      return name.property.trim() === "style.visibility";
    }) &&
    ["visible", "hidden"].includes(attribute(value, "val") ?? "")
  );
}

function slideContent(root: XmlNode): {
  readonly animations: boolean;
  readonly transitions: boolean;
} {
  requireContent(is(root, PRESENTATION, "sld"));
  const common = child(root, PRESENTATION, "cSld");
  const tree = common && child(common, PRESENTATION, "spTree");
  requireContent(tree);
  const shapes = new Set<string>();
  const visitShapes = (node: XmlNode) => {
    const nonvisualName = PRESENTATION.includes(node.tag.uri)
      ? DRAWABLES[node.tag.local]
      : undefined;
    if (nonvisualName) {
      const nonvisual = child(node, PRESENTATION, nonvisualName);
      const properties = nonvisual && child(nonvisual, PRESENTATION, "cNvPr");
      const id = properties && attribute(properties, "id");
      if (id && /^\d+$/u.test(id)) {
        shapes.add(id);
      }
    }
    for (const item of node.children) {
      visitShapes(item);
    }
  };
  const timing = child(root, PRESENTATION, "timing");
  if (!timing) {
    return {
      animations: false,
      transitions: !!child(root, PRESENTATION, "transition"),
    };
  }
  visitShapes(tree);
  let animations = false;
  const visitTiming = (node: XmlNode, inEffect: boolean) => {
    const effect = inEffect || isEffect(node);
    if (PRESENTATION.includes(node.tag.uri)) {
      if (
        VISUAL_BEHAVIORS.includes(node.tag.local) ||
        visibilityAnimation(node, effect)
      ) {
        const behavior = child(node, PRESENTATION, "cBhvr");
        const target = behavior && child(behavior, PRESENTATION, "tgtEl");
        const shape = target && child(target, PRESENTATION, "spTgt");
        const id = shape && attribute(shape, "spid");
        requireContent(id && shapes.has(id));
        animations = true;
      }
    }
    for (const item of node.children) {
      visitTiming(item, effect);
    }
  };
  visitTiming(timing, false);
  return { animations, transitions: !!child(root, PRESENTATION, "transition") };
}

function inspect(bytes: Buffer): PresentationInspection {
  const parts = zipParts(bytes);
  const read = xmlReader(parts);
  const packageLinks = relationships("", "officeDocument", parts, read);
  const documents = [...packageLinks.values()];
  requireContent(documents.length === 1);
  const presentationPart = relationshipTarget("", documents[0]!, parts);
  const presentation = read(presentationPart);
  requireContent(is(presentation, PRESENTATION, "presentation"));
  const links = relationships(presentationPart, "slide", parts, read);
  const list = child(presentation, PRESENTATION, "sldIdLst");
  const slides = list ? children(list, PRESENTATION, "sldId") : [];
  requireContent(slides.length > 0);
  const seen = new Set<string>();
  const result: PresentationInspection = {
    slideCount: slides.length,
    slidesWithNotes: 0,
    slidesWithElementAnimations: 0,
    slidesWithTransitions: 0,
  };
  for (const slide of slides) {
    const id = attribute(slide, "id", DOCUMENT_RELATIONSHIPS);
    const link = id && links.get(id);
    requireContent(link);
    const slidePart = relationshipTarget(presentationPart, link, parts);
    requireContent(!seen.has(slidePart));
    seen.add(slidePart);
    const content = slideContent(read(slidePart));
    const slideLinks = relationships(slidePart, "notesSlide", parts, read);
    const notes = [...slideLinks.values()];
    requireContent(notes.length <= 1);
    const note = notes[0];
    if (note) {
      if (notesPresent(read(relationshipTarget(slidePart, note, parts)))) {
        result.slidesWithNotes += 1;
      }
    }
    if (content.animations) {
      result.slidesWithElementAnimations += 1;
    }
    if (content.transitions) {
      result.slidesWithTransitions += 1;
    }
  }
  return result;
}

/** Unknown content never becomes a false zero. Operational failures are not handled here. */
export function inspectPresentation(
  bytes: Buffer,
): PresentationInspection | null {
  const result = safeSync(() => {
    return inspect(bytes);
  });
  if ("ok" in result) {
    return result.ok;
  }
  if (result.error instanceof UninspectablePresentation) {
    return null;
  }
  throw result.error;
}
