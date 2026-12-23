import type {
  FeedbackNotePart,
  UserMessagePart,
  PersistedAttachment,
} from "./chat-threads";

export const externalMessageSourceKinds = [
  "slack",
  "discord",
  "wechat",
  "feishu",
  "lark",
  "teams",
  "telegram",
  "github",
  "agentphone",
] as const;

const messageSourceKinds = new Set<string>([
  ...externalMessageSourceKinds,
  "mcp",
]);

const notePartTypes = {
  artifact: true,
  text: true,
  chat_thread: true,
  project: true,
  remote_device: true,
  template: true,
  workspace_file: true,
  workspace_skill: true,
} satisfies Record<FeedbackNotePart["type"], true>;

const messagePartTypes = {
  ...notePartTypes,
  chat_fork: true,
  additional_info: true,
  automation: true,
  feedback: true,
  file: true,
  voice: true,
  model: true,
  source: true,
} satisfies Record<UserMessagePart["type"], true>;

function keepStoredPart(
  value: unknown,
  types: Readonly<Record<string, true>>,
): boolean {
  // Keep malformed parts for normal validation. Only unknown discriminants are skipped.
  return (
    typeof value !== "object" ||
    value === null ||
    !("type" in value) ||
    typeof value.type !== "string" ||
    Object.hasOwn(types, value.type)
  );
}

function isFilePart(
  part: unknown,
): part is Extract<UserMessagePart, { type: "file" }> {
  return (
    typeof part === "object" &&
    part !== null &&
    "type" in part &&
    part.type === "file" &&
    "fileId" in part &&
    typeof part.fileId === "string" &&
    "filenameSnapshot" in part &&
    typeof part.filenameSnapshot === "string" &&
    "contentType" in part &&
    typeof part.contentType === "string"
  );
}

// A historical PNG may contain redactions. Use its upload identity everywhere,
// including shares. Only unfinished drafts lack a rendered image.
export function readStoredFilePart(part: unknown) {
  if (!isFilePart(part)) return part;
  const { type, fileId, filenameSnapshot, contentType } = part;
  if (!("annotatedFileId" in part)) {
    return "annotations" in part
      ? { type, fileId, filenameSnapshot, contentType }
      : part;
  }
  if (typeof part.annotatedFileId !== "string" || !part.annotatedFileId)
    return part;
  const dot = filenameSnapshot.lastIndexOf(".");
  const stem = dot > 0 ? filenameSnapshot.slice(0, dot) : filenameSnapshot;
  return {
    type,
    fileId: part.annotatedFileId,
    filenameSnapshot: `${stem}.annotated.png`,
    contentType: "image/png",
  };
}

// Stored draft metadata is keyed by the original upload. Keep message order,
// but never carry the original URL or byte count over to a rendered image.
export function readStoredDraftFiles(
  parts: readonly unknown[],
  lookup: (id: string) => PersistedAttachment | undefined,
  apiBase: string,
) {
  const files: PersistedAttachment[] = [];
  for (const part of parts) {
    if (!isFilePart(part)) continue;
    const file = lookup(part.fileId);
    if (!file) continue;
    const image = readStoredFilePart(part);
    if (!isFilePart(image) || image.fileId === part.fileId) {
      files.push(file);
      continue;
    }
    const url = new URL("/api/web/file-url", apiBase);
    url.searchParams.set("file_id", image.fileId);
    files.push({
      id: image.fileId,
      filename: image.filenameSnapshot,
      contentType: image.contentType,
      size: 0,
      url: url.href,
    });
  }
  return files;
}

/** Project append-only records using the part kinds the current reader supports. */
export function readStoredMessageParts(value: unknown): unknown {
  if (
    typeof value !== "object" ||
    value === null ||
    !("parts" in value) ||
    !Array.isArray(value.parts)
  ) {
    return value;
  }
  const parts: unknown[] = value.parts;
  return {
    ...value,
    parts: parts
      .filter((part) => {
        if (
          typeof part === "object" &&
          part !== null &&
          "type" in part &&
          part.type === "source" &&
          "kind" in part &&
          typeof part.kind === "string"
        ) {
          return messageSourceKinds.has(part.kind);
        }
        return keepStoredPart(part, messagePartTypes);
      })
      .map((part: unknown) => {
        if (
          typeof part !== "object" ||
          part === null ||
          !("type" in part) ||
          part.type !== "feedback" ||
          !("note" in part) ||
          !Array.isArray(part.note)
        ) {
          return readStoredFilePart(part);
        }
        return {
          ...part,
          note: part.note.filter((note: unknown) => {
            return keepStoredPart(note, notePartTypes);
          }),
        };
      }),
  };
}
