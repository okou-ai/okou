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
          return part;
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
