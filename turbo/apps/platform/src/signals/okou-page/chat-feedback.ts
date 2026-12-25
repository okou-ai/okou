import { command, computed, state, type Command, type Computed } from "ccstate";
import type { SuggestionContext } from "@okouai/api-contracts/contracts/suggestion-context";
import type { UserMessagePart } from "@okouai/api-contracts/contracts/chat-threads";

export type FeedbackSource = NonNullable<
  Extract<UserMessagePart, { type: "feedback" }>["source"]
>;

export interface FeedbackRange {
  /** UTF-16 code-unit offset, compatible with JavaScript String.slice. */
  readonly start: number;
  /** Exclusive UTF-16 code-unit offset. */
  readonly end: number;
}

export interface FeedbackInput {
  readonly thumbnail?: string;
  readonly quote: string;
  readonly eventId?: string;
  readonly range?: FeedbackRange;
  readonly source?: FeedbackSource;
  readonly suggestionContext?: SuggestionContext;
}

// A quoted passage together with the note the user is writing about it. Every
// fragment is a peer: there is no separate "draft" — each row owns its note and
// edits it in place, so the tray reads as one continuous stack of comments.
export interface FeedbackItem {
  readonly id: number;
  readonly quote: string;
  readonly note: string;
  readonly eventId?: string;
  readonly range?: FeedbackRange;
  readonly source?: FeedbackSource;
  readonly suggestionContext?: SuggestionContext;
}

export interface ComposerFeedbackSignals {
  readonly items$: Computed<readonly FeedbackItem[]>;
  readonly active$: Computed<boolean>;
  readonly add$: Command<number, [FeedbackInput]>;
  readonly remove$: Command<void, [number]>;
}

interface FeedbackEditorAdapter {
  insertItem(item: FeedbackItem, thumbnail?: string): void;
  removeItem(id: number): void;
}

// Internal model shared by the Composer editor and the thread interaction
// that creates feedback. Only `signals` is exposed on ComposerSignals.
export interface ComposerFeedbackModel {
  readonly signals: ComposerFeedbackSignals;
  readonly items$: Computed<readonly FeedbackItem[]>;
  readonly active$: Computed<boolean>;
  readonly replaceFromEditor$: Command<void, [readonly FeedbackItem[]]>;
  connectEditor(editor: FeedbackEditorAdapter): void;
}

export function createComposerFeedbackModel(): ComposerFeedbackModel {
  const itemsState$ = state<readonly FeedbackItem[]>([]);
  const nextIdState$ = state(1);
  let editor: FeedbackEditorAdapter = {
    insertItem() {},
    removeItem() {},
  };
  const items$ = computed((get) => {
    return get(itemsState$);
  });
  const active$ = computed((get) => {
    return get(itemsState$).length > 0;
  });
  const replaceFromEditor$ = command(
    ({ get, set }, items: readonly FeedbackItem[]) => {
      set(itemsState$, items);
      set(
        nextIdState$,
        items.reduce((nextId, item) => {
          return Math.max(nextId, item.id + 1);
        }, get(nextIdState$)),
      );
    },
  );
  const add$ = command(({ get, set }, input: FeedbackInput): number => {
    const id = get(nextIdState$);
    const item: FeedbackItem = {
      id,
      quote: input.quote,
      note: "",
      ...(input.eventId !== undefined && input.range !== undefined
        ? { eventId: input.eventId, range: input.range }
        : {}),
      ...(input.source ? { source: input.source } : {}),
      ...(input.suggestionContext
        ? { suggestionContext: input.suggestionContext }
        : {}),
    };
    set(nextIdState$, id + 1);
    set(itemsState$, (items) => {
      return [...items, item];
    });
    editor.insertItem(item, input.thumbnail);
    return id;
  });
  const remove$ = command(({ get, set }, id: number) => {
    set(
      itemsState$,
      get(itemsState$).filter((item) => {
        return item.id !== id;
      }),
    );
    editor.removeItem(id);
  });

  return {
    signals: { items$, active$, add$, remove$ },
    items$,
    active$,
    replaceFromEditor$,
    connectEditor(nextEditor) {
      editor = nextEditor;
    },
  };
}

// Compose every selected fragment into a single follow-up turn. A passage can
// carry a comment, but the reference itself remains meaningful without one.
export function formatFeedbackPrompt(
  items: readonly Pick<FeedbackItem, "quote" | "note" | "source">[],
  chatRunSourceTitle?: string,
): string {
  const firstSource = items[0]?.source;
  const commonSource =
    firstSource !== undefined &&
    items.every((item) => {
      if (firstSource.type === "artifact") {
        return (
          item.source?.type === "artifact" &&
          item.source.fileId === firstSource.fileId &&
          item.source.filenameSnapshot === firstSource.filenameSnapshot &&
          item.source.artifactId === firstSource.artifactId
        );
      }
      return (
        item.source?.type === "mail" &&
        item.source.id === firstSource.id &&
        item.source.status === firstSource.status &&
        item.source.sentId === firstSource.sentId
      );
    })
      ? firstSource
      : null;
  const hasSourceContext = items.some((item) => {
    return item.source !== undefined;
  });
  const sourceLabel = (source: FeedbackSource) => {
    if (source.type === "artifact") {
      return `a file "${source.filenameSnapshot}" (file ID: ${source.fileId})`;
    }
    return source.status === "draft"
      ? `an email draft (mail draft ID: ${source.id})`
      : `a sent email (mail ID: ${source.id}${source.sentId ? `, sent ID: ${source.sentId}` : ""})`;
  };
  const blocks = items.map((item) => {
    const quoted = item.quote
      .split("\n")
      .map((line) => {
        return `> ${line}`;
      })
      .join("\n");
    const source =
      commonSource === null && item.source
        ? `Source: ${sourceLabel(item.source)}\n\n`
        : "";
    const note = item.note.trim();
    return note.length === 0
      ? `${source}${quoted}`
      : `${source}${quoted}\n\n${note}`;
  });
  const intro = chatRunSourceTitle
    ? items.length === 1
      ? `The user forwarded this from the chat "${chatRunSourceTitle}":`
      : `The user forwarded ${items.length} parts from the chat "${chatRunSourceTitle}":`
    : commonSource
      ? items.length === 1
        ? `The user quoted this part of ${sourceLabel(commonSource)}:`
        : `The user quoted ${items.length} parts of ${sourceLabel(commonSource)}:`
      : hasSourceContext
        ? `The user quoted ${items.length} selected ${items.length === 1 ? "passage" : "passages"}:`
        : items.length === 1
          ? "The user quoted this part of your reply:"
          : `The user quoted ${items.length} parts of your reply:`;
  const commonSourceContext =
    chatRunSourceTitle && commonSource
      ? `Source: ${sourceLabel(commonSource)}\n\n`
      : "";
  return `${intro}\n\n${commonSourceContext}${blocks.join("\n\n---\n\n")}`;
}
