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
type Anchor = {
  index: number;
  key: string;
  quote?: Quote;
  editor?: Y.Text;
  earliest?: number;
};
type Occurrence = { anchor: Anchor; quote: Quote; value: string };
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
  quotes = new Map<string, Occurrence[]>();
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
      const anchor = { index: this.tokens.length, key, quote, editor };
      this.anchors.push(anchor);
      if (quote) {
        const group = this.quotes.get(key) ?? [];
        group.push({ anchor, quote, value });
        this.quotes.set(key, group);
      }
      this.tokens.push(value);
      if (offset !== undefined) this.positions.push(offset++);
    }
    if (offset !== undefined) this.end = offset;
  }
}

const MAX_EDIT_LENGTH = 512;

function* matchedAnchors(
  base: Sequence,
  next: Sequence,
): Generator<[Anchor, Anchor]> {
  alignRepeatedQuotes(base, next);
  const diff = diffArrays(base.anchors, next.anchors, {
    maxEditLength: MAX_EDIT_LENGTH,
    comparator: (a, b) => {
      return a.key === b.key && a.index >= (b.earliest ?? 0);
    },
  });
  let cursor = 0;
  for (const edit of diff ?? []) {
    if (edit.added) continue;
    if (edit.removed) {
      cursor += edit.value.length;
      continue;
    }
    for (const item of edit.value) {
      const previous = base.anchors[cursor++];
      if (!previous) throw new Error("Missing draft anchor");
      yield [previous, item];
    }
  }
}

// Only content unique to one occurrence in each snapshot can identify
// that quote. When clearing one note and filling another, the empty value
// can move without either quote being removed.
function noteIndex(group: Occurrence[], matchEmpty: boolean) {
  const unique = new Map<string, Anchor | undefined>();
  function register(key: string, anchor: Anchor) {
    if (!unique.has(key)) unique.set(key, anchor);
    else if (unique.get(key) !== anchor) unique.set(key, undefined);
  }
  const notes = group.map(({ anchor, quote, value }) => {
    if (matchEmpty || quote.note.length) register(value, anchor);
    let text = "";
    for (const part of quote.note) {
      if (part.type === "text") text += part.text;
      else register(partKey(part), anchor);
    }
    return { anchor, text };
  });
  return { unique, notes };
}

// Typing can split a text run or add text on both sides of a reference.
// Require all the original text to survive in order.
function retainsText(edited: string, original: string) {
  if (edited.length === original.length) return edited === original;
  let start = 0;
  for (const char of original) {
    const index = edited.indexOf(char, start);
    if (index < 0) return false;
    start = index + char.length;
  }
  return true;
}

type Note = { anchor: Anchor; text: string };

// Both editors append quotes. The i-th original can move earlier only
// through deletions within the anchor diff budget.
function textSurvivor(
  original: string,
  notes: Note[],
  start: number,
  end: number,
) {
  let survivor: number | undefined;
  for (let j = Math.max(start, end - MAX_EDIT_LENGTH); j <= end; j++) {
    const note = notes[j];
    if (!note) break;
    if (original.length > note.text.length || !retainsText(note.text, original))
      continue;
    if (survivor !== undefined) return undefined;
    survivor = j;
  }
  return survivor;
}

function alignRepeatedQuotes(base: Sequence, next: Sequence) {
  for (const [key, before] of base.quotes) {
    const after = next.quotes.get(key);
    if (!after || before.length === 1) continue;
    const fewer = after.length < before.length;
    const old = noteIndex(before, fewer);
    const updated = noteIndex(after, fewer);
    const identified = new Set<Anchor>();
    for (const [value, anchor] of updated.unique) {
      const previous = old.unique.get(value);
      if (anchor && previous && anchor.earliest === undefined) {
        anchor.earliest = previous.index;
        identified.add(previous);
      }
    }

    // Several notes can reference the same resource. Use the longest
    // retained text with a single possible destination.
    const matches = new Map<number, Note>();
    let first = 0;
    for (const [i, note] of old.notes.entries()) {
      if (!note.text || identified.has(note.anchor)) continue;
      const position = textSurvivor(note.text, updated.notes, first, i);
      if (position === undefined) continue;
      // The next original can be a better match here, but cannot move earlier.
      first = position;
      if (note.text.length > (matches.get(position)?.text.length ?? 0))
        matches.set(position, note);
    }
    let start = 0;
    for (const [i, { anchor }] of after.entries()) {
      const position = anchor.earliest ?? matches.get(i)?.anchor.index;
      anchor.earliest = Math.max(start, position ?? 0);
      start = anchor.earliest + 1;
    }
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
    const delta = diffArrays(old, updated, {
      maxEditLength: MAX_EDIT_LENGTH,
    }) ?? [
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
  for (const [previous, anchor] of matchedAnchors(base, next)) {
    gap(previous.index, anchor.index);
    if (
      previous.editor &&
      anchor.quote &&
      base.tokens[previous.index] !== next.tokens[anchor.index]
    )
      replaceBody(doc, previous.editor, anchor.quote.note);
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
