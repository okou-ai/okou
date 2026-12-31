import type { FeedbackNotePart, UserMessagePart } from "./chat-threads";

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
  local_agent: true,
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

// A legacy reference contains no name. Preserve the chip text without
// guessing which live session it once identified. Remove after old writers
// drain and retained messages and drafts are migrated or expire.
function readStoredReference(part: unknown): unknown {
  if (
    typeof part === "object" &&
    part !== null &&
    "type" in part &&
    part.type === "local_agent" &&
    "instanceId" in part &&
    !("name" in part)
  ) {
    return { type: "text", text: "@Agent" };
  }
  return part;
}

// Use the rendered upload for sent images so crops and redactions stay intact.
function readEventFile(part: unknown): unknown {
  if (
    typeof part !== "object" ||
    part === null ||
    !("type" in part) ||
    part.type !== "file" ||
    !("annotatedFileId" in part) ||
    typeof part.annotatedFileId !== "string" ||
    !part.annotatedFileId ||
    !("filenameSnapshot" in part) ||
    typeof part.filenameSnapshot !== "string"
  ) {
    return part;
  }
  const name = part.filenameSnapshot;
  const dot = name.lastIndexOf(".");
  const stem = dot > 0 ? name.slice(0, dot) : name;
  return {
    type: "file",
    fileId: part.annotatedFileId,
    filenameSnapshot: `${stem}.annotated.png`,
    contentType: "image/png",
  };
}

/** Project stored records using the part kinds the current reader supports. */
export function readStoredMessageParts(
  value: unknown,
  source: "event" | "draft",
): unknown {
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
          return readStoredReference(
            source === "event" ? readEventFile(part) : part,
          );
        }
        return {
          ...part,
          note: part.note
            .filter((note: unknown) => {
              return keepStoredPart(note, notePartTypes);
            })
            .map(readStoredReference),
        };
      }),
  };
}
