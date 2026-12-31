import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { messageArtifactKey } from "./attachment-url.ts";
import type { ChatThreadArtifactFile } from "@okouai/api-contracts/contracts/chat-threads";
import type { TFunction } from "i18next";
import type enUSCommon from "../../i18n/locales/en-US/common.json";
import { i18n } from "../../i18n/index.ts";
import { officeFilePreviewKind } from "./office-file-preview.ts";

type ArtifactDisplayKind =
  | "markdown"
  | "text"
  | "json"
  | "csv"
  | "html"
  | "pdf"
  | "image"
  | "video"
  | "audio"
  | "file";

type ArtifactTitleMetadata = Pick<
  ChatThreadArtifactFile,
  | "aliasUrl"
  | "artifactKind"
  | "contentType"
  | "createdAt"
  | "filename"
  | "size"
>;

export interface ArtifactTitleLink {
  readonly href: string;
  readonly label: string;
}

type ArtifactTitleKind =
  | "presentation"
  | "hosted-site"
  | "code"
  | "document"
  | "data"
  | "image"
  | "video"
  | "audio"
  | "file";

function fileExtension(filename: string): string | null {
  const extension = filename.split(".").pop();
  if (!extension || extension === filename) {
    return null;
  }
  return extension.toUpperCase();
}

function contentTypeFormat(contentType: string): string | null {
  const subtype = contentType.split("/")[1]?.split(";")[0]?.trim();
  if (!subtype) {
    return null;
  }
  if (subtype === "jpeg") {
    return "JPG";
  }
  if (subtype === "plain") {
    return "TXT";
  }
  if (subtype === "mpeg") {
    return "MP3";
  }
  return subtype.toUpperCase();
}

function isPresentationExtension(extension: string): boolean {
  switch (extension) {
    case "KEY":
    case "ODP":
    case "PPT":
    case "PPTX": {
      return true;
    }
    default: {
      return false;
    }
  }
}

function isCodeExtension(extension: string): boolean {
  switch (extension) {
    case "CSS":
    case "GO":
    case "HTML":
    case "JS":
    case "JSX":
    case "PY":
    case "RB":
    case "RS":
    case "TS":
    case "TSX": {
      return true;
    }
    default: {
      return false;
    }
  }
}

function artifactFormat(meta: ArtifactTitleMetadata): string | null {
  return fileExtension(meta.filename) ?? contentTypeFormat(meta.contentType);
}

type ArtifactByteUnit = "byte" | "kilobyte" | "megabyte" | "gigabyte";

/** Formatters for artifact subtitles, from `byteFormats$` and `monthDayTimeFormat$`. */
export interface ArtifactSubtitleFormats {
  readonly bytes: Readonly<
    Record<
      ArtifactByteUnit,
      {
        readonly whole: Intl.NumberFormat;
        readonly oneDecimal: Intl.NumberFormat;
      }
    >
  >;
  readonly generatedTime: Intl.DateTimeFormat;
}

export function formatArtifactBytes(
  bytes: number,
  formats: ArtifactSubtitleFormats["bytes"],
): string {
  const units = ["byte", "kilobyte", "megabyte", "gigabyte"] as const;
  let value = bytes;
  let unitIndex = 0;
  while (value >= 1024 && unitIndex < units.length - 1) {
    value = value / 1024;
    unitIndex += 1;
  }
  const unitFormats = formats[units[unitIndex]];
  return (
    value >= 10 || unitIndex === 0 ? unitFormats.whole : unitFormats.oneDecimal
  ).format(value);
}

function artifactTitleKind(
  kind: ArtifactDisplayKind,
  filename: string,
  artifactKind: ArtifactTitleMetadata["artifactKind"],
): ArtifactTitleKind {
  if (artifactKind === "presentation-html") {
    return "presentation";
  }
  const officePreviewKind = officeFilePreviewKind(filename);
  if (officePreviewKind === "document") {
    return "document";
  }
  if (officePreviewKind === "spreadsheet") {
    return "data";
  }
  if (officePreviewKind === "presentation") {
    return "presentation";
  }
  const extension = fileExtension(filename);
  if (extension && isPresentationExtension(extension)) {
    return "presentation";
  }
  if (extension && isCodeExtension(extension)) {
    return kind === "html" ? "hosted-site" : "code";
  }

  switch (kind) {
    case "markdown":
    case "pdf":
    case "text": {
      return "document";
    }
    case "json":
    case "csv": {
      return "data";
    }
    case "html": {
      return "hosted-site";
    }
    case "image": {
      return "image";
    }
    case "video": {
      return "video";
    }
    case "audio": {
      return "audio";
    }
    case "file": {
      return "file";
    }
  }
}

/** The title and gallery differ in granularity but share the same kind labels. */
export function artifactKindTitle(
  kind:
    | ArtifactTitleKind
    | "avatar"
    | "shared-thread"
    | "markdown"
    | "text"
    | "spreadsheet",
  t: TFunction<"common"> = i18n.t,
): string {
  if (kind === "hosted-site") {
    return translateKind(t, "hostedSite");
  }
  if (kind === "shared-thread") {
    return translateKind(t, "sharedConversation");
  }
  return translateKind(t, kind);
}

function translateKind(
  t: TFunction<"common">,
  label: keyof typeof enUSCommon.artifacts.kinds,
) {
  return t(($) => {
    return $.artifacts.kinds[label];
  });
}

/**
 * Fullscreen exists to make a picture bigger. An audio player has no picture,
 * so offering the control there only produces a larger empty stage.
 */
export function artifactSupportsFullscreen(
  kind: ArtifactDisplayKind,
  active = false,
): boolean {
  // A preview expanded before metadata arrived must always offer Exit.
  return active || kind !== "audio";
}

// A link can be rendered before the authorized detail resolves. Avoid showing
// a route token as the provisional name, including on restored panel tabs.
export function currentCatalogTitle(
  titles: ReadonlyMap<string, ArtifactSummary>,
  detail: Pick<ArtifactSummary, "title" | "id" | "updatedAt">,
) {
  const row = titles.get(detail.id);
  // Either the live detail or the directory delta may arrive first.
  return row && Date.parse(row.updatedAt) > Date.parse(detail.updatedAt)
    ? row.title
    : detail.title;
}

export function artifactDisplayTitle(
  titles: ReadonlyMap<string, ArtifactSummary>,
  source: {
    readonly url: string;
    readonly filename: string;
    readonly kind: ArtifactDisplayKind;
  },
  detail?: {
    readonly artifactId?: string;
    readonly title?: string;
    readonly filename?: string;
  },
) {
  const { url, filename, kind } = source;
  const current = detail?.artifactId
    ? titles.get(detail.artifactId)
    : titles.get(messageArtifactKey(url));
  if (current) {
    return current.title;
  }
  if (detail?.title) {
    return detail.title;
  }
  const name = detail?.filename ?? filename;
  const ref = parseArtifactReference(
    url,
    typeof location === "undefined" ? undefined : location.origin,
  );
  if (
    (ref && (name === ref.hash + ref.extension || name === url)) ||
    /^(?:exec-[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}|image-[a-f0-9]{8})(?:[.][a-z0-9]+)?$/iu.test(
      name,
    )
  ) {
    return artifactFallbackSubtitle(kind, name);
  }
  return name;
}

export function artifactFallbackSubtitle(
  kind: ArtifactDisplayKind,
  filename: string,
): string {
  return artifactKindTitle(artifactTitleKind(kind, filename, undefined));
}

export function hostedSiteLink(
  aliasUrl: string | undefined,
): ArtifactTitleLink | null {
  if (!aliasUrl || !URL.canParse(aliasUrl)) {
    return null;
  }
  const url = new URL(aliasUrl);
  if (url.protocol !== "https:" && url.protocol !== "http:") {
    return null;
  }
  const path = url.pathname === "/" ? "" : url.pathname;
  return { href: url.href, label: `${url.host}${path}` };
}

/**
 * A public site's title links to its live address. The display name remains
 * independent of the URL; private sites have no public title link.
 */
export function artifactTitleLink(
  kind: ArtifactDisplayKind,
  meta: ArtifactTitleMetadata,
): ArtifactTitleLink | null {
  return artifactTitleKind(kind, meta.filename, meta.artifactKind) ===
    "hosted-site"
    ? hostedSiteLink(meta.aliasUrl)
    : null;
}

export function hostedSiteSubtitle(
  meta: Pick<ArtifactTitleMetadata, "aliasUrl" | "createdAt">,
  generatedTime: Intl.DateTimeFormat,
): string {
  const updated = i18n.t(
    ($) => {
      return $.artifacts.metadata.updated;
    },
    {
      date: generatedTime.format(new Date(meta.createdAt)),
    },
  );
  // The artifact is recorded when the site is published, so its creation time
  // is when this version went live. Byte size says nothing useful about a site.
  return hostedSiteLink(meta.aliasUrl)
    ? updated
    : [artifactKindTitle("hosted-site"), updated].join(" · ");
}

export function artifactTitleSubtitle(
  kind: ArtifactDisplayKind,
  meta: ArtifactTitleMetadata,
  formats: ArtifactSubtitleFormats,
): string {
  const titleKind = artifactTitleKind(kind, meta.filename, meta.artifactKind);
  if (titleKind === "hosted-site") {
    return hostedSiteSubtitle(meta, formats.generatedTime);
  }
  const parts = [artifactKindTitle(titleKind)];
  const format = artifactFormat(meta);
  if (format) {
    parts.push(format);
  }
  parts.push(formatArtifactBytes(meta.size, formats.bytes));
  parts.push(
    i18n.t(
      ($) => {
        return $.artifacts.metadata.generated;
      },
      {
        date: formats.generatedTime.format(new Date(meta.createdAt)),
      },
    ),
  );
  return parts.join(" · ");
}

/**
 * The one-line subtitle under a compact preview, such as the link hover card.
 * Its thumbnail or file icon already says what kind of artifact it is, and
 * everything in a chat is generated, so the line keeps only what tells two
 * files apart: format, size and time. A site keeps its "Updated" label,
 * because a site changes after it is published.
 */
export function artifactCompactSubtitle(
  kind: ArtifactDisplayKind,
  meta: ArtifactTitleMetadata,
  formats: ArtifactSubtitleFormats,
): string {
  const date = formats.generatedTime.format(new Date(meta.createdAt));
  if (
    artifactTitleKind(kind, meta.filename, meta.artifactKind) === "hosted-site"
  ) {
    return i18n.t(
      ($) => {
        return $.artifacts.metadata.updated;
      },
      { date },
    );
  }
  const format = artifactFormat(meta);
  return [
    ...(format ? [format] : []),
    formatArtifactBytes(meta.size, formats.bytes),
    date,
  ].join(" · ");
}
