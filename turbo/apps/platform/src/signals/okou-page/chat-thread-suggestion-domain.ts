import type { RemoteDeviceConnectionKind } from "@okouai/api-contracts/contracts/remote-devices";
import type { Project } from "@okouai/api-contracts/validators/projects";
import type { AgentSessionRow } from "../agent-device.ts";

export interface ChatThreadSuggestionRange {
  readonly start: number;
  readonly end: number;
  readonly query: string;
}

export type ComposerChatThreadSuggestion =
  | {
      readonly kind?: undefined;
      readonly id: string;
      readonly title: string;
      readonly sourceProject?: Project;
    }
  | {
      readonly kind: "local_agent";
      readonly id: string;
      readonly title: string;
      readonly agent: AgentSessionRow["agent"];
      readonly deviceId: string;
      readonly computer: string;
      readonly provider: string;
      readonly searchText: string;
    }
  | {
      readonly kind: "remote_device";
      readonly id: string;
      readonly title: string;
      readonly deviceKind?: RemoteDeviceConnectionKind;
    }
  | {
      readonly kind: "artifact";
      readonly id: string;
      readonly title: string;
      readonly sourceChatThread: {
        readonly id: string;
        readonly title: string | null;
      };
    }
  | {
      readonly kind: "workspace_file";
      readonly id: string;
      readonly title: string;
      readonly workspaceId: string;
      readonly path: string;
      readonly entryKind: "file" | "directory";
    };

/**
 * Matches kept from each suggestion source: @ mention chats, agents, computers and
 * artifacts, and slash search workflows.
 */
export const SUGGESTIONS_PER_SOURCE = 3;

/** Existing row budget for files, chats, devices and artifacts. */
export const MAX_MENTION_SUGGESTIONS = 9;

/**
 * Keeps up to `limit` items whose title contains the query, ignoring case.
 * Titles that start with the query rank above titles that contain it later;
 * items of the same rank keep their input order.
 */
export function rankMentionMatches<
  T extends { readonly title: string; readonly searchText?: string },
>(items: Iterable<T>, query: string, limit: number): T[] {
  const needle = query.toLowerCase();
  const prefixMatches: T[] = [];
  const innerMatches: T[] = [];
  for (const item of items) {
    const position = (item.searchText ?? item.title.toLowerCase()).indexOf(
      needle,
    );
    if (position === 0) {
      prefixMatches.push(item);
      if (prefixMatches.length === limit) {
        break;
      }
    } else if (position > 0 && innerMatches.length < limit) {
      innerMatches.push(item);
    }
  }
  return [...prefixMatches, ...innerMatches].slice(0, limit);
}

interface ChatThreadMentionTextSegment {
  readonly type: "text";
  readonly text: string;
}

interface ChatThreadMentionSegment {
  readonly type: "mention";
  readonly threadId: string;
  readonly title: string;
}

type ChatThreadLineSegment =
  ChatThreadMentionTextSegment | ChatThreadMentionSegment;

// Matches `[title](/chats/<uuid>)` where the title backslash-escapes
// `\`, `[` and `]` (the characters escaped by serializeChatThreadMention).
const CHAT_THREAD_MENTION_PATTERN =
  /\[((?:\\[\\[\]]|[^[\]\\])+)\]\(\/chats\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\)/g;

export function serializeChatThreadMention(
  threadId: string,
  title: string,
): string {
  const escapedTitle = title.replace(/[\\[\]]/g, String.raw`\$&`);
  return `[${escapedTitle}](/chats/${threadId})`;
}

export function splitChatThreadMentionSegments(
  line: string,
): readonly ChatThreadLineSegment[] {
  const segments: ChatThreadLineSegment[] = [];
  let lastIndex = 0;
  for (const match of line.matchAll(CHAT_THREAD_MENTION_PATTERN)) {
    const index = match.index ?? 0;
    if (index > lastIndex) {
      segments.push({ type: "text", text: line.slice(lastIndex, index) });
    }
    segments.push({
      type: "mention",
      threadId: match[2] ?? "",
      title: (match[1] ?? "").replace(/\\([\\[\]])/g, "$1"),
    });
    lastIndex = index + match[0].length;
  }
  if (lastIndex < line.length) {
    segments.push({ type: "text", text: line.slice(lastIndex) });
  }
  return segments;
}

export function findActiveChatThreadSuggestionRange(
  value: string,
  caretIndex: number,
): ChatThreadSuggestionRange | null {
  if (caretIndex < 0 || caretIndex > value.length) {
    return null;
  }

  const beforeCaret = value.slice(0, caretIndex);
  // The editor represents each inline atom with an opaque object replacement
  // character. An editable mention query cannot cross that document boundary.
  const match = /(?:^|\s)@([^\s\uFFFC]*)$/u.exec(beforeCaret);
  if (!match) {
    return null;
  }

  const query = match[1] ?? "";
  const atOffset = match[0].lastIndexOf("@");
  const start = beforeCaret.length - match[0].length + atOffset;
  return { start, end: caretIndex, query };
}
