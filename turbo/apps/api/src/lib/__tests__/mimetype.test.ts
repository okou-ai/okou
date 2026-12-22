import { expect, test } from "vitest";

import { inferArtifactFormat } from "../mimetype";

test.each([
  ["draft.final.DOCX", "application/octet-stream", "docx"],
  ["report", "Application/PDF; version=1.7", "pdf"],
  ["notes.md", "text/plain", "md"],
  ["notes.markdown", null, "md"],
  ["notes", "text/markdown; charset=utf-8", "md"],
  ["slides.pptx", "application/zip", "pptx"],
  ["image.jpg", null, "jpeg"],
  ["recording.mp3", "application/octet-stream", "mp3"],
  ["archive.tgz", "application/gzip", "tgz"],
  ["download.private-suffix", "application/x-private", "other"],
] as const)(
  "classifies %s with type %s as %s",
  (filename, contentType, format) => {
    expect(inferArtifactFormat(filename, contentType)).toBe(format);
  },
);
