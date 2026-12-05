import type { ComponentProps, Ref } from "react";
import { cn, PopoverContent } from "@okouai/ui";
import { Folder, MessageCircle, Package } from "lucide-react";
import type { ComposerChatThreadSuggestion } from "../../signals/okou-page/chat-thread-suggestion-domain.ts";

function scrollSelectedSuggestionIntoView(
  option: HTMLButtonElement | null,
): void {
  if (!option) {
    return;
  }
  window.requestAnimationFrame(() => {
    if (typeof option.scrollIntoView === "function") {
      option.scrollIntoView({ block: "nearest" });
    }
  });
}

function suggestionKind(suggestion: ComposerChatThreadSuggestion) {
  return suggestion.kind === "artifact"
    ? "artifact"
    : suggestion.project
      ? "project"
      : "chat";
}

// Ranked rows interleave sources, so each row carries its own type icon.
const SUGGESTION_ICONS = {
  artifact: Package,
  project: Folder,
  chat: MessageCircle,
} as const;

function ComposerMentionSuggestionItem({
  suggestion,
  selected,
  onSelect,
}: {
  readonly suggestion: ComposerChatThreadSuggestion;
  readonly selected: boolean;
  readonly onSelect: () => void;
}) {
  const Icon = SUGGESTION_ICONS[suggestionKind(suggestion)];
  return (
    <button
      ref={selected ? scrollSelectedSuggestionIntoView : undefined}
      type="button"
      data-active={selected ? "true" : undefined}
      className={cn(
        "flex w-full items-center gap-2 rounded px-2 py-1.5 text-left transition-colors",
        selected ? "bg-accent" : "hover:bg-state-hover",
      )}
      onClick={onSelect}
    >
      <Icon
        size={20}
        className="shrink-0 text-muted-foreground"
        aria-hidden="true"
      />
      <span className="min-w-0 flex-1 truncate text-sm text-popover-foreground">
        {suggestion.title}
      </span>
    </button>
  );
}

export function ComposerMentionSuggestionMenu({
  menuRef,
  anchor,
  chatThreads,
  selectedIndex,
  onSelectChatThread,
}: {
  readonly menuRef: Ref<HTMLDivElement>;
  readonly anchor?: ComponentProps<typeof PopoverContent>["anchor"];
  readonly chatThreads: readonly ComposerChatThreadSuggestion[];
  readonly selectedIndex: number;
  readonly onSelectChatThread: (
    chatThread: ComposerChatThreadSuggestion,
  ) => void;
}) {
  const threadSection = chatThreads.length > 0 && (
    <div key="threads" className="pt-1.5">
      {chatThreads.map((chatThread, index) => {
        return (
          <ComposerMentionSuggestionItem
            key={`${suggestionKind(chatThread)}:${chatThread.id}`}
            suggestion={chatThread}
            selected={index === selectedIndex}
            onSelect={() => {
              onSelectChatThread(chatThread);
            }}
          />
        );
      })}
    </div>
  );
  return (
    <PopoverContent
      ref={menuRef}
      anchor={anchor}
      // Composer-anchored menus always open above the composer, on the home
      // page as in a chat, and never flip below it.
      side="top"
      align="start"
      sideOffset={8}
      collisionAvoidance={{ side: "none" }}
      initialFocus={false}
      finalFocus={false}
      className="flex max-h-[min(16rem,var(--available-height))] w-(--anchor-width) flex-col overflow-hidden p-0 md:max-h-[min(20rem,var(--available-height))]"
      data-testid="chat-thread-suggestion-menu"
    >
      <div className="min-h-0 flex-1 overflow-y-auto px-1.5 pb-1.5">
        {threadSection}
      </div>
    </PopoverContent>
  );
}
