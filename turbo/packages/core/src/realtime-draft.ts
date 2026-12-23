import {
  readStoredFilePart,
  readStoredDraftFiles,
} from "@okouai/api-contracts/contracts/stored-message-parts";
import * as Y from "yjs";
import { diffArrays } from "diff";
import {
  persistedAttachmentSchema,
  suggestionPresetSchema,
  userMessageInputDocumentSchema,
} from "@okouai/api-contracts/validators/chat-threads";
import type { ChatThreadDraftRequest } from "@okouai/api-contracts/contracts/chat-threads";

export type DraftContent = Pick<
  ChatThreadDraftRequest,
  "draftUserMessage" | "draftAttachments" | "suggestionPreset"
>;

function openDraft(bytes: Uint8Array) {
  const doc = new Y.Doc();
  Y.applyUpdate(doc, bytes);
  return doc;
}

export function emptyDraft() {
  return Y.encodeStateAsUpdate(new Y.Doc());
}

// A Unicode scalar is a text token. Longer tokens represent indivisible rich
// parts, including mentions, references, feedback and voice clips.
function tokens(content: DraftContent) {
  return (
    content.draftUserMessage?.parts.flatMap((part) => {
      return part.type === "text"
        ? Array.from(part.text)
        : [JSON.stringify(part)];
    }) ?? []
  );
}

function bodyTokens(body: Y.Text): string[] {
  const spans: { insert: string | { part: string } }[] = body.toDelta();
  return spans.flatMap(({ insert }) => {
    return typeof insert === "string" ? Array.from(insert) : [insert.part];
  });
}

function isPart(token: string) {
  return token.length > 2;
}

function width(tokens: string[]) {
  return tokens.reduce((total, token) => {
    return total + (isPart(token) ? 1 : token.length);
  }, 0);
}

function replaceBody(body: Y.Text, next: string[]) {
  const old = bodyTokens(body);
  // Bound work for a large paste. The edit script is local to the binding,
  // never sent over the network.
  let start = 0;
  while (start < old.length && old[start] === next[start]) {
    start++;
  }
  let end = 0;
  while (
    end < Math.min(old.length, next.length) - start &&
    old.at(-1 - end) === next.at(-1 - end)
  ) {
    end++;
  }
  const before = old.slice(start, old.length - end);
  const after = next.slice(start, next.length - end);
  const edits = diffArrays(before, after, { maxEditLength: 512 }) ?? [
    { removed: true, added: false, value: before },
    { added: true, removed: false, value: after },
  ];
  let offset = width(old.slice(0, start));
  for (const edit of edits) {
    if (edit.removed) {
      body.delete(offset, width(edit.value));
    } else if (edit.added) {
      let text = "";
      for (const token of edit.value) {
        if (!isPart(token)) {
          text += token;
          continue;
        }
        if (text) body.insert(offset, text);
        offset += text.length;
        text = "";
        body.insertEmbed(offset, { part: token });
        offset++;
      }
      if (text) body.insert(offset, text);
      offset += text.length;
    } else {
      offset += width(edit.value);
    }
  }
}

// The client branch starts from precisely the full state that populated its
// editor. Never translate a stale editor snapshot against the latest server text.
export function editDraft(
  base: Uint8Array,
  content: DraftContent,
  writer: number,
) {
  const doc = openDraft(base);
  doc.clientID = writer;
  doc.transact(() => {
    replaceBody(doc.getText("body"), tokens(content));
    const metadata = doc.getMap<string>("metadata");
    const values = new Map<string, string>();
    for (const file of content.draftAttachments ?? [])
      values.set("file:" + file.id, JSON.stringify(file));
    if (content.suggestionPreset)
      values.set("preset", JSON.stringify(content.suggestionPreset));
    for (const key of metadata.keys())
      if (!values.has(key)) metadata.delete(key);
    for (const [key, value] of values)
      if (metadata.get(key) !== value) metadata.set(key, value);
  });
  return Y.encodeStateAsUpdate(doc);
}

export function mergeDraft(
  current: Uint8Array,
  branch: Uint8Array,
  apiBase: string,
) {
  const doc = openDraft(current);
  Y.applyUpdate(doc, branch);
  const parts: unknown[] = [];
  let text = "";
  for (const token of bodyTokens(doc.getText("body"))) {
    if (isPart(token)) {
      if (text) parts.push({ type: "text", text });
      text = "";
      parts.push(JSON.parse(token));
    } else text += token;
  }
  if (text) parts.push({ type: "text", text });
  const message = parts.length
    ? userMessageInputDocumentSchema.parse({
        version: 1,
        parts: parts.map(readStoredFilePart),
      })
    : null;
  const metadata = doc.getMap<string>("metadata");
  const preset = metadata.get("preset");
  const attachments = readStoredDraftFiles(
    parts,
    (id) => {
      const raw = metadata.get("file:" + id);
      return raw ? persistedAttachmentSchema.parse(JSON.parse(raw)) : undefined;
    },
    apiBase,
  );
  const content: DraftContent = {
    draftUserMessage: message,
    draftAttachments: message && attachments.length ? attachments : null,
    ...(message && preset
      ? { suggestionPreset: suggestionPresetSchema.parse(JSON.parse(preset)) }
      : {}),
  };
  return { bytes: Y.encodeStateAsUpdate(doc), content };
}
