import type { ComponentProps, Ref } from "react";
import { useTranslation } from "react-i18next";
import { cn, PopoverContent, Skeleton } from "@okouai/ui";
import { FileText, Folder, Laptop, MessageCircle, Package } from "lucide-react";
import type { ComposerChatThreadSuggestion } from "../../signals/okou-page/chat-thread-suggestion-domain.ts";
import { ProjectIcon } from "../projects/project-icon.tsx";
import { SLASH_ROW_MARKED } from "./slash-template-panel.tsx";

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
  if (suggestion.kind === "remote_device") {
    return suggestion.kind;
  }
  if (suggestion.kind === "artifact") {
    return "artifact";
  }
  if (suggestion.kind === "workspace_file") {
    return suggestion.entryKind === "directory" ? "directory" : "file";
  }
  return suggestion.project ? "project" : "chat";
}

// Ranked rows interleave sources, so each row carries its own type icon.
const SUGGESTION_ICONS = {
  remote_device: Laptop,
  artifact: Package,
  directory: Folder,
  file: FileText,
  project: Folder,
  chat: MessageCircle,
} as const;

// The slash menu's row geometry, so both composer menus read as one family.
const MENTION_ROW_CLASS =
  "flex w-full items-center gap-2 rounded-lg px-2 py-1.5 text-left transition-colors";

/** The chat an artifact came from, so artifacts with the same title can be told apart. */
function ArtifactSource({
  suggestion,
}: {
  readonly suggestion: ComposerChatThreadSuggestion;
}) {
  const title =
    suggestion.kind === "artifact" ? suggestion.sourceChatThread?.title : null;
  if (!title) {
    return null;
  }
  return (
    <span className="flex min-w-0 max-w-[40%] shrink-0 items-center gap-1 text-xs text-muted-foreground">
      <MessageCircle size={12} className="shrink-0" aria-hidden="true" />
      <span className="min-w-0 truncate">{title}</span>
    </span>
  );
}

function ComposerMentionSuggestionItem({
  suggestion,
  selected,
  onSelect,
  onHighlight,
}: {
  readonly suggestion: ComposerChatThreadSuggestion;
  readonly selected: boolean;
  readonly onSelect: () => void;
  readonly onHighlight: () => void;
}) {
  const Icon = SUGGESTION_ICONS[suggestionKind(suggestion)];
  const project =
    suggestion.kind === undefined ? suggestion.sourceProject : undefined;
  return (
    <button
      ref={selected ? scrollSelectedSuggestionIntoView : undefined}
      type="button"
      role="option"
      aria-selected={selected}
      data-active={selected ? "true" : undefined}
      className={cn(
        MENTION_ROW_CLASS,
        selected ? SLASH_ROW_MARKED : "hover:bg-state-hover",
      )}
      // The pointer moves the same selection the arrow keys move, so only one
      // row is ever highlighted and Enter takes the row that looks selected.
      // Moving, not entering: a row scrolled under a still pointer keeps the
      // keyboard's selection.
      onMouseMove={() => {
        if (!selected) {
          onHighlight();
        }
      }}
      onClick={onSelect}
    >
      <Icon
        size={16}
        className="shrink-0 text-muted-foreground"
        aria-hidden="true"
      />
      <span
        className={cn(
          "min-w-0 truncate text-sm text-popover-foreground",
          !project && "flex-1",
          suggestion.kind === "workspace_file" && "font-mono text-xs",
        )}
      >
        {suggestion.title}
      </span>
      {project && (
        <span className="flex min-w-0 max-w-[46%] shrink-0 items-center gap-1.5 text-xs text-muted-foreground">
          <span
            aria-hidden="true"
            className="flex size-4 shrink-0 scale-[0.875] items-center"
          >
            <ProjectIcon project={project} />
          </span>
          <span className="min-w-0 truncate">{project.name}</span>
        </span>
      )}
      <ArtifactSource suggestion={suggestion} />
    </button>
  );
}

/** Holds the first artifact row's place while the Project's artifacts load. */
function ArtifactSuggestionPlaceholder() {
  return (
    <div
      aria-hidden="true"
      data-testid="chat-thread-suggestion-loading"
      className="flex h-8 w-full items-center gap-2 px-2"
    >
      <Skeleton className="size-4 shrink-0 rounded" />
      <Skeleton className="h-3 w-44 max-w-[60%] rounded" />
    </div>
  );
}

export function ComposerMentionSuggestionMenu({
  menuRef,
  anchor,
  chatThreads,
  loading,
  selectedIndex,
  onSelectChatThread,
  onHighlight,
}: {
  readonly menuRef: Ref<HTMLDivElement>;
  readonly anchor?: ComponentProps<typeof PopoverContent>["anchor"];
  readonly chatThreads: readonly ComposerChatThreadSuggestion[];
  /** Project artifacts are still loading below the rows already shown. */
  readonly loading: boolean;
  readonly selectedIndex: number;
  readonly onSelectChatThread: (
    chatThread: ComposerChatThreadSuggestion,
  ) => void;
  readonly onHighlight: (index: number) => void;
}) {
  const { t } = useTranslation();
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
      <div className="min-h-0 flex-1 overflow-y-auto px-1.5 pb-1.5 [scroll-padding-block:6px]">
        {chatThreads.length > 0 || loading ? (
          <div role="listbox" className="pt-1.5">
            {chatThreads.map((chatThread, index) => {
              return (
                <ComposerMentionSuggestionItem
                  key={`${suggestionKind(chatThread)}:${chatThread.id}`}
                  suggestion={chatThread}
                  selected={index === selectedIndex}
                  onSelect={() => {
                    onSelectChatThread(chatThread);
                  }}
                  onHighlight={() => {
                    onHighlight(index);
                  }}
                />
              );
            })}
            {loading && <ArtifactSuggestionPlaceholder />}
          </div>
        ) : (
          <div
            role="status"
            className="mt-1.5 flex h-8 items-center px-2 text-sm text-muted-foreground"
          >
            {t(($) => {
              return $.sidebar.noResults;
            })}
          </div>
        )}
      </div>
    </PopoverContent>
  );
}
