import { command, computed, state } from "ccstate";
import { animationFrame } from "signal-timers";
import { chatThreadEmojiDataUrl as emojiGroupsUrl } from "../../data/chat-thread-emoji-url.ts";
import { fetchResource } from "../../lib/resource-fetch.ts";
import { resetSignal } from "../utils.ts";

export interface ChatThreadEmojiItem {
  emoji: string;
  name: string;
}

interface ChatThreadEmojiGroup {
  name: string;
  emojis: ChatThreadEmojiItem[];
}

function isChatThreadEmojiGroups(
  value: unknown,
): value is ChatThreadEmojiGroup[] {
  return (
    Array.isArray(value) &&
    value.every((group: unknown) => {
      return (
        typeof group === "object" &&
        group !== null &&
        "name" in group &&
        typeof group.name === "string" &&
        "emojis" in group &&
        Array.isArray(group.emojis)
      );
    })
  );
}

// The full emoji dataset is ~150KB, so only the emoji picker fetches its
// content-addressed CDN asset instead of including it in the App build.
export const chatThreadEmojiGroups$ = computed(
  async (): Promise<ChatThreadEmojiGroup[]> => {
    const response = await fetchResource(
      new URL(emojiGroupsUrl, location.href),
      {},
    );
    if (!response.ok) {
      throw new Error(
        `Failed to load emoji data (HTTP ${String(response.status)})`,
      );
    }
    const groups: unknown = await response.json();
    if (!isChatThreadEmojiGroups(groups)) {
      throw new Error("Invalid emoji data");
    }
    return groups;
  },
);

const internalChatThreadEmojiQuery$ = state("");

export const chatThreadEmojiQuery$ = computed((get) => {
  return get(internalChatThreadEmojiQuery$);
});

export const setChatThreadEmojiQuery$ = command(({ set }, value: string) => {
  set(internalChatThreadEmojiQuery$, value);
});

// Which category the rail highlights. Normally it follows the feed, so it names
// whichever section title is currently pinned to the top.
const internalChatThreadEmojiActiveCategory$ = state<string | null>(null);

export const chatThreadEmojiActiveCategory$ = computed((get) => {
  return get(internalChatThreadEmojiActiveCategory$);
});

// The feed reports the pinned category on every scroll event, so ignore the
// repeats: without this the rail would re-render the whole emoji grid at scroll
// frequency instead of only when the category actually changes.
export const setChatThreadEmojiActiveCategory$ = command(
  ({ get, set }, value: string | null) => {
    if (get(internalChatThreadEmojiActiveCategory$) === value) {
      return;
    }
    set(internalChatThreadEmojiActiveCategory$, value);
  },
);

// A click-to-jump smooth scroll travels over every category in between, which
// would flicker the rail through all of them. Hold the requested category here
// so the feed stops driving the highlight until it lands.
const internalChatThreadEmojiPendingJump$ = state<string | null>(null);

export const chatThreadEmojiPendingJump$ = computed((get) => {
  return get(internalChatThreadEmojiPendingJump$);
});

export const setChatThreadEmojiPendingJump$ = command(
  ({ set }, value: string | null) => {
    set(internalChatThreadEmojiPendingJump$, value);
  },
);

// The emoji the pointer or keyboard is currently on, named in the preview bar
// under the grid. Held in a signal so pointing at a new emoji re-renders that
// bar alone rather than the whole grid it sits under.
const internalChatThreadEmojiPreview$ = state<ChatThreadEmojiItem | null>(null);

export const chatThreadEmojiPreview$ = computed((get) => {
  return get(internalChatThreadEmojiPreview$);
});

export const setChatThreadEmojiPreview$ = command(
  ({ get, set }, value: ChatThreadEmojiItem | null) => {
    // Pointing at one emoji fires repeatedly as the pointer moves across it.
    if (get(internalChatThreadEmojiPreview$)?.emoji === value?.emoji) {
      return;
    }
    set(internalChatThreadEmojiPreview$, value);
  },
);

export function chatThreadEmojiSectionId(key: string): string {
  return `chat-thread-emoji-section-${encodeURIComponent(key)}`;
}

// Where the feed lands when it jumps to a section. A short final category
// cannot scroll all the way to its own offset, so clamp to the last reachable
// position: the jump and the arrival check have to agree on the same number.
export function chatThreadEmojiScrollTarget(
  feed: HTMLElement,
  section: HTMLElement,
): number {
  return Math.min(section.offsetTop, feed.scrollHeight - feed.clientHeight);
}

// Returns whether the feed will actually move. A jump that scrolls nowhere
// emits no scroll event, so the caller must not wait for one.
function scrollChatThreadEmojiCategoryIntoView(key: string): boolean {
  const section = document.getElementById(chatThreadEmojiSectionId(key));
  const feed = section?.closest<HTMLElement>("[data-chat-thread-emoji-feed]");
  if (!section || !feed || typeof feed.scrollTo !== "function") {
    return false;
  }
  const top = chatThreadEmojiScrollTarget(feed, section);
  if (Math.abs(top - feed.scrollTop) <= 1) {
    return false;
  }
  feed.scrollTo({ top, behavior: "smooth" });
  return true;
}

const resetEmojiCategoryJump$ = resetSignal();

export const cancelChatThreadEmojiCategoryJump$ = command(({ set }) => {
  set(resetEmojiCategoryJump$);
});

export const resetChatThreadEmojiPicker$ = command(({ set }) => {
  set(resetEmojiCategoryJump$);
  set(internalChatThreadEmojiQuery$, "");
  set(internalChatThreadEmojiActiveCategory$, null);
  set(internalChatThreadEmojiPendingJump$, null);
  set(internalChatThreadEmojiPreview$, null);
});

export const jumpToChatThreadEmojiCategory$ = command(
  ({ get, set }, key: string, pageSignal: AbortSignal) => {
    if (pageSignal.aborted) {
      return;
    }
    const jumpSignal = set(resetEmojiCategoryJump$, pageSignal);
    if (get(internalChatThreadEmojiQuery$).trim().length > 0) {
      set(internalChatThreadEmojiQuery$, "");
    }
    set(setChatThreadEmojiActiveCategory$, key);
    // The sections may only mount once the query clears, so scroll on the next
    // frame rather than against the pre-clear layout. Only hold the highlight
    // when the feed really moves — otherwise no scroll event would arrive to
    // release the hold and the rail would stop following the feed for good.
    animationFrame(
      () => {
        set(
          internalChatThreadEmojiPendingJump$,
          scrollChatThreadEmojiCategoryIntoView(key) ? key : null,
        );
      },
      { signal: jumpSignal },
    );
  },
);

export function filterChatThreadEmojiGroups(
  groups: ChatThreadEmojiGroup[],
  query: string,
): ChatThreadEmojiItem[] {
  const normalized = query.trim().toLowerCase();
  if (!normalized) {
    return [];
  }
  const matches: ChatThreadEmojiItem[] = [];
  for (const group of groups) {
    for (const item of group.emojis) {
      if (item.name.includes(normalized)) {
        matches.push(item);
      }
    }
  }
  return matches;
}
