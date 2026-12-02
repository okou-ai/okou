import type { ComponentProps, Ref } from "react";
import { cn, PopoverContent } from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { Folder, Package } from "lucide-react";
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

function suggestionGroup(suggestion: ComposerChatThreadSuggestion) {
  return suggestion.kind === "artifact"
    ? "artifact"
    : suggestion.project
      ? "project"
      : "chat";
}

function ComposerMentionSuggestionItem({
  suggestion,
  selected,
  onSelect,
}: {
  readonly suggestion: ComposerChatThreadSuggestion;
  readonly selected: boolean;
  readonly onSelect: () => void;
}) {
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
      {suggestion.kind === "artifact" ? (
        <Package
          size={20}
          className="shrink-0 text-muted-foreground"
          aria-hidden="true"
        />
      ) : suggestion.project ? (
        <Folder
          size={20}
          className="shrink-0 text-muted-foreground"
          aria-hidden="true"
        />
      ) : null}
      <span className="min-w-0 flex-1 truncate text-sm text-popover-foreground">
        {suggestion.title}
      </span>
      {suggestion.kind === "artifact" && suggestion.sourceChatThread?.title ? (
        <span className="max-w-1/2 truncate text-xs text-muted-foreground">
          {suggestion.sourceChatThread.title}
        </span>
      ) : null}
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
  const { t } = useTranslation();
  const threadSection = chatThreads.length > 0 && (
    <div key="threads">
      {chatThreads.map((chatThread, index) => {
        const selected = index === selectedIndex;
        const previousSuggestion = chatThreads[index - 1];
        return (
          <div key={`${suggestionGroup(chatThread)}:${chatThread.id}`}>
            {(!previousSuggestion ||
              suggestionGroup(chatThread) !==
                suggestionGroup(previousSuggestion)) && (
              <div className="px-1 pt-2 pb-1 text-xs font-medium text-muted-foreground">
                {chatThread.kind === "artifact"
                  ? t(($) => {
                      return $.artifacts.title;
                    })
                  : chatThread.project
                    ? t(($) => {
                        return $.projects.projects;
                      })
                    : t(($) => {
                        return $.chat.composer.threadSuggestions;
                      })}
              </div>
            )}
            <ComposerMentionSuggestionItem
              suggestion={chatThread}
              selected={selected}
              onSelect={() => {
                onSelectChatThread(chatThread);
              }}
            />
          </div>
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
