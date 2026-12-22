import { resolveAudioUploadContentType } from "@okouai/core/upload-content-type";

/**
 * Map filename extensions to canonical MIME types.
 *
 * Used to fill in the `Content-Type` header on uploaded files when the
 * client does not provide one.
 */
const EXT_MIMETYPE_MAP: Readonly<Record<string, string>> = {
  png: "image/png",
  jpg: "image/jpeg",
  jpeg: "image/jpeg",
  gif: "image/gif",
  webp: "image/webp",
  avif: "image/avif",
  svg: "image/svg+xml",
  bmp: "image/bmp",
  heic: "image/heic",
  heif: "image/heif",
  tif: "image/tiff",
  tiff: "image/tiff",
  psd: "image/vnd.adobe.photoshop",
  mp4: "video/mp4",
  webm: "video/webm",
  mov: "video/quicktime",
  pdf: "application/pdf",
  txt: "text/plain",
  csv: "text/csv",
  md: "text/markdown",
  html: "text/html",
  htm: "text/html",
  har: "application/json",
  json: "application/json",
  xml: "application/xml",
  yaml: "application/yaml",
  yml: "application/yaml",
  tsv: "text/tab-separated-values",
  doc: "application/msword",
  docx: "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
  docm: "application/vnd.ms-word.document.macroenabled.12",
  dotm: "application/vnd.ms-word.template.macroenabled.12",
  dotx: "application/vnd.openxmlformats-officedocument.wordprocessingml.template",
  odt: "application/vnd.oasis.opendocument.text",
  rtf: "application/rtf",
  xls: "application/vnd.ms-excel",
  xlsx: "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
  xlsb: "application/vnd.ms-excel.sheet.binary.macroenabled.12",
  xlsm: "application/vnd.ms-excel.sheet.macroenabled.12",
  xltm: "application/vnd.ms-excel.template.macroenabled.12",
  xltx: "application/vnd.openxmlformats-officedocument.spreadsheetml.template",
  ods: "application/vnd.oasis.opendocument.spreadsheet",
  ppt: "application/vnd.ms-powerpoint",
  pptx: "application/vnd.openxmlformats-officedocument.presentationml.presentation",
  potm: "application/vnd.ms-powerpoint.template.macroenabled.12",
  potx: "application/vnd.openxmlformats-officedocument.presentationml.template",
  odp: "application/vnd.oasis.opendocument.presentation",
  ppsx: "application/vnd.openxmlformats-officedocument.presentationml.slideshow",
  ppsm: "application/vnd.ms-powerpoint.slideshow.macroenabled.12",
  pptm: "application/vnd.ms-powerpoint.presentation.macroenabled.12",
  zip: "application/zip",
  rar: "application/vnd.rar",
  "7z": "application/x-7z-compressed",
  tar: "application/x-tar",
  gz: "application/gzip",
  tgz: "application/gzip",
  bz2: "application/x-bzip2",
  xz: "application/x-xz",
  pages: "application/vnd.apple.pages",
  numbers: "application/vnd.apple.numbers",
  key: "application/vnd.apple.keynote",
  parquet: "application/vnd.apache.parquet",
  sqlite: "application/vnd.sqlite3",
  sqlite3: "application/vnd.sqlite3",
  db: "application/vnd.sqlite3",
  epub: "application/epub+zip",
  ai: "application/postscript",
};

export function inferMimetype(filename: string): string {
  const ext = filename.split(".").pop()?.toLowerCase();
  const contentType = EXT_MIMETYPE_MAP[ext ?? ""];
  return typeof contentType === "string"
    ? contentType
    : resolveAudioUploadContentType(filename, "application/octet-stream");
}

const ARTIFACT_FORMAT_BY_MIME: Readonly<Record<string, string>> = {
  ...Object.fromEntries(
    Object.entries(EXT_MIMETYPE_MAP).map(([extension, mime]) => {
      return [mime, extension];
    }),
  ),
  // Use one label for each MIME type shared by several extensions.
  "text/html": "html",
  "application/json": "json",
  "application/yaml": "yaml",
  "application/gzip": "gz",
  "application/vnd.sqlite3": "sqlite",
  "image/jpeg": "jpeg",
  "image/tiff": "tiff",
  "audio/aac": "aac",
  "audio/flac": "flac",
  "audio/mp4": "m4a",
  "audio/mpeg": "mp3",
  "audio/ogg": "ogg",
  "audio/opus": "opus",
  "audio/wav": "wav",
  "audio/wave": "wav",
};

/** Prefer a known suffix over a generic upload type. Never return untrusted text. */
export function inferArtifactFormat(
  filename: string,
  contentType?: string | null,
): string {
  const dot = filename.lastIndexOf(".");
  if (dot > 0) {
    const extension = filename.slice(dot + 1).toLowerCase();
    if (extension === "markdown") {
      return "md";
    }
    if (extension === "har" || extension === "tgz") {
      return extension;
    }
    const format = ARTIFACT_FORMAT_BY_MIME[inferMimetype(filename)];
    if (format) {
      return format;
    }
  }
  const mime = contentType?.split(";", 1)[0]?.trim().toLowerCase();
  const format = ARTIFACT_FORMAT_BY_MIME[mime ?? ""];
  return typeof format === "string" ? format : "other";
}
