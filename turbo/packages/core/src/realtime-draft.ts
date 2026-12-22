import { createHash } from "node:crypto";
import * as Y from "yjs";
import { diffArrays } from "diff";
import {
  persistedAttachmentSchema,
  suggestionPresetSchema,
  userMessageInputDocumentSchema,
} from "@okouai/api-contracts/validators/chat-threads";
import type {
  ChatThreadDraftRequest,
  UserMessageInputPart,
} from "@okouai/api-contracts/contracts/chat-threads";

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

// Rich parts are anchors. Reconcile the text between them separately so
// even replacing a long paragraph cannot reinsert an unchanged reference.
type Quote = Extract<UserMessageInputPart, { type: "feedback" }>;
type Embed = { part: string } | Y.Text;
type Span = { insert: string | Embed };
type Anchor = { index: number; key: string; quote?: Quote; editor?: Y.Text };
type Change = { offset: number; remove: number; insert: string[] };

function readPart(insert: string | Embed): UserMessageInputPart {
  if (typeof insert === "string") return { type: "text", text: insert };
  if (insert instanceof Y.Text)
    return {
      ...JSON.parse(insert.getAttribute("header")),
      note: readParts(insert),
    };
  return JSON.parse(insert.part);
}

function readParts(body: Y.Text) {
  const spans: Span[] = body.toDelta();
  return spans.map(({ insert }) => {
    return readPart(insert);
  });
}

// A Unicode scalar has one or two code units. Longer tokens are JSON embeds.
function insertTokens(body: Y.Text, offset: number, added: string[]) {
  let text = "";
  for (const token of added) {
    if (token.length <= 2) {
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
}

function appendParts(body: Y.Text, parts: UserMessageInputPart[]) {
  for (const part of parts) {
    if (part.type === "text") body.insert(body.length, part.text);
    else body.insertEmbed(body.length, { part: JSON.stringify(part) });
  }
}

// A draft seeded from JSONB can have a different key order than the same
// document from the API, including objects inside a template or quote.
function partKey(part: UserMessageInputPart) {
  return JSON.stringify(part, (_key, value: unknown) => {
    if (!value || typeof value !== "object" || Array.isArray(value))
      return value;
    const fields = value as Record<string, unknown>;
    return Object.fromEntries(
      Object.keys(fields)
        .sort()
        .map((key) => {
          return [key, fields[key]];
        }),
    );
  });
}

function quoteHeader(quote: Quote) {
  return partKey({ ...quote, note: [] });
}

// Each occurrence owns its note. Bind the initial embed to a nested Y.Text
// before either branch edits it, including removal of the whole quote.
// The Yjs item ID is stable when the quote moves or its label repeats.
function bindNote(doc: Y.Doc, body: Y.Text, offset: number, part: Quote) {
  const position = Y.createRelativePositionFromTypeIndex(body, offset);
  const writer = doc.clientID;
  // Keep the deterministic initialization separate from 32-bit API writers.
  doc.clientID =
    2 ** 32 +
    createHash("sha256")
      .update(Y.encodeRelativePosition(position))
      .digest()
      .readUIntBE(0, 6);
  const editor = new Y.Text();
  body.delete(offset, 1);
  body.insertEmbed(offset, editor);
  editor.setAttribute("header", quoteHeader(part));
  appendParts(editor, part.note);
  doc.clientID = writer;
  return editor;
}

// A client may group uploads on either side of the editor. Both sequences
// use the original Y.Text offsets, but neither participates in the other's diff.
class Sequence {
  tokens: string[] = [];
  positions: number[] = [];
  anchors: Anchor[] = [];
  counts = new Map<string, number>();
  end = 0;

  add(part: UserMessageInputPart, offset?: number, editor?: Y.Text) {
    if (part.type === "text") {
      for (const char of part.text) {
        this.tokens.push(char);
        if (offset !== undefined) {
          this.positions.push(offset);
          offset += char.length;
        }
      }
    } else {
      const value = partKey(part);
      const quote = part.type === "feedback" ? part : undefined;
      const key = quote ? quoteHeader(quote) : value;
      this.anchors.push({ index: this.tokens.length, key, quote, editor });
      if (quote) this.counts.set(key, (this.counts.get(key) ?? 0) + 1);
      this.tokens.push(value);
      if (offset !== undefined) this.positions.push(offset++);
    }
    if (offset !== undefined) this.end = offset;
  }
}

function changes(base: Sequence, next: Sequence, doc: Y.Doc) {
  const edits: Change[] = [];
  let baseStart = 0;
  let nextStart = 0;
  function gap(end: number, to: number) {
    let index = baseStart;
    let from = nextStart;
    baseStart = end + 1;
    nextStart = to + 1;
    // Trim both ends before bounding the diff. A long paste must not
    // replace the surrounding text that another device is editing.
    while (
      index < end &&
      from < to &&
      base.tokens[index] === next.tokens[from]
    ) {
      index++;
      from++;
    }
    if (index === end && from === to) return;
    while (
      index < end &&
      from < to &&
      base.tokens[end - 1] === next.tokens[to - 1]
    ) {
      end--;
      to--;
    }
    const old = base.tokens.slice(index, end);
    const updated = next.tokens.slice(from, to);
    const delta = diffArrays(old, updated, { maxEditLength: 512 }) ?? [
      { removed: true, added: false, value: old },
      { added: true, removed: false, value: updated },
    ];
    for (const edit of delta) {
      if (edit.added) {
        edits.push({
          offset: base.positions[index] ?? base.end,
          remove: 0,
          insert: edit.value,
        });
      } else if (edit.removed) {
        for (const token of edit.value) {
          const offset = base.positions[index++];
          if (offset === undefined) throw new Error("Missing draft position");
          const last = edits.at(-1);
          const width = token.length <= 2 ? token.length : 1;
          if (last && last.offset + last.remove === offset)
            last.remove += width;
          else edits.push({ offset, remove: width, insert: [] });
        }
      } else index += edit.value.length;
    }
  }
  const diff = diffArrays(base.anchors, next.anchors, {
    maxEditLength: 512,
    comparator: (a, b) => {
      if (a.key !== b.key) return false;
      // If identical quotes are inserted or removed, keep exact note matches.
      return (
        !a.quote ||
        base.counts.get(a.key) === next.counts.get(b.key) ||
        base.tokens[a.index] === next.tokens[b.index]
      );
    },
  });
  let cursor = 0;
  for (const edit of diff ?? []) {
    if (edit.added) continue;
    if (edit.removed) {
      cursor += edit.value.length;
      continue;
    }
    for (const anchor of edit.value) {
      const previous = base.anchors[cursor++];
      if (!previous) throw new Error("Missing draft anchor");
      gap(previous.index, anchor.index);
      if (
        previous.editor &&
        anchor.quote &&
        base.tokens[previous.index] !== next.tokens[anchor.index]
      )
        replaceBody(doc, previous.editor, anchor.quote.note);
    }
  }
  gap(base.tokens.length, next.tokens.length);
  return edits;
}

function replaceBody(doc: Y.Doc, body: Y.Text, parts: UserMessageInputPart[]) {
  if (!body.length) return appendParts(body, parts);
  const base = new Sequence();
  const files = new Sequence();
  const spans: Span[] = body.toDelta();
  let offset = 0;
  for (const { insert } of spans) {
    const part = readPart(insert);
    const editor =
      part.type === "feedback"
        ? insert instanceof Y.Text
          ? insert
          : bindNote(doc, body, offset, part)
        : undefined;
    const target = part.type === "file" ? files : base;
    target.add(part, offset, editor);
    offset = target.end;
  }
  // New uploads append after the body, even when typing in the same edit.
  files.end = body.length;
  const next = new Sequence();
  const uploads = new Sequence();
  for (const part of parts) (part.type === "file" ? uploads : next).add(part);
  const edits = [...changes(files, uploads, doc), ...changes(base, next, doc)];
  // Work backwards so offsets always refer to the signed baseline.
  edits.sort((a, b) => {
    return b.offset - a.offset || b.remove - a.remove;
  });
  for (const edit of edits) {
    if (edit.remove) body.delete(edit.offset, edit.remove);
    if (edit.insert.length) insertTokens(body, edit.offset, edit.insert);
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
    replaceBody(
      doc,
      doc.getText("body"),
      content.draftUserMessage?.parts ?? [],
    );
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

export function mergeDraft(current: Uint8Array, branch: Uint8Array) {
  const doc = openDraft(current);
  Y.applyUpdate(doc, branch);
  const parts = readParts(doc.getText("body"));
  const message = parts.length
    ? userMessageInputDocumentSchema.parse({ version: 1, parts })
    : null;
  const metadata = doc.getMap<string>("metadata");
  const preset = metadata.get("preset");
  // Android restores each file by its position in the message.
  const fileIds =
    message?.parts.flatMap((part) => {
      return part.type === "file" ? [part.fileId] : [];
    }) ?? [];
  const attachments = fileIds.flatMap((id) => {
    const raw = metadata.get("file:" + id);
    return raw ? [persistedAttachmentSchema.parse(JSON.parse(raw))] : [];
  });
  const content: DraftContent = {
    draftUserMessage: message,
    draftAttachments: message && attachments.length ? attachments : null,
    ...(message && preset
      ? { suggestionPreset: suggestionPresetSchema.parse(JSON.parse(preset)) }
      : {}),
  };
  return { bytes: Y.encodeStateAsUpdate(doc), content };
}
