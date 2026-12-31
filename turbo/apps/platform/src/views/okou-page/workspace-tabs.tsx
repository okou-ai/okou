import type { DragEvent, ReactNode } from "react";
import { useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  PanelAction,
  ScrollArea,
  ScrollBar,
  Tabs,
  TabsList,
  TabsTrigger,
  cn,
} from "@okouai/ui";
import { Pin, X } from "lucide-react";
import {
  focusAfterTabClose,
  revealViewTab$,
} from "../../signals/view-router.ts";

const TAB_DRAG_TYPE = "application/x-okou-main-tab";

function dragHandlers(id: string, move: (from: string, to: string) => void) {
  return {
    draggable: true,
    onDragStart(event: DragEvent) {
      event.dataTransfer.effectAllowed = "move";
      event.dataTransfer.setData(TAB_DRAG_TYPE, id);
    },
    onDragOver(event: DragEvent) {
      if (event.dataTransfer.types.includes(TAB_DRAG_TYPE)) {
        event.preventDefault();
      }
    },
    onDrop(event: DragEvent) {
      const from = event.dataTransfer.getData(TAB_DRAG_TYPE);
      if (from) {
        event.preventDefault();
        move(from, id);
      }
    },
  };
}

function TabCloseButton({
  title,
  pinned,
  selected,
  onClose,
}: {
  readonly title: string;
  readonly pinned: boolean | undefined;
  readonly selected: boolean;
  readonly onClose: (trigger: HTMLElement) => void;
}) {
  const { t } = useTranslation();
  return (
    <span className="absolute top-1/2 right-1 flex -translate-y-1/2 items-center">
      {pinned && (
        <Pin
          aria-hidden
          className="pointer-events-none absolute size-3.5 justify-self-center fill-current text-muted-foreground group-focus-within/tab:hidden group-hover/tab:hidden pointer-coarse:hidden left-1"
        />
      )}
      <PanelAction
        className={cn(
          "size-6 text-muted-foreground hover:text-foreground",
          (pinned || !selected) &&
            "pointer-fine:opacity-0 pointer-fine:group-hover/tab:opacity-100 pointer-fine:group-focus-within/tab:opacity-100",
        )}
        aria-label={t(
          ($) => {
            return $.artifacts.actions.closeNamed;
          },
          { title },
        )}
        onClick={(event) => {
          onClose(event.currentTarget);
        }}
      >
        <X />
      </PanelAction>
    </span>
  );
}

interface TabProps<T> {
  readonly tabs: readonly T[];
  readonly activeId: string;
  readonly label: string;
  readonly activate: (tab: T) => void;
  readonly close: (id: string, neighbor: T) => void;
  readonly placement: "main" | "panel";
  readonly renderName: (tab: T) => ReactNode;
  readonly pinned?: (tab: T) => boolean;
  readonly move?: (from: string, to: string) => void;
  readonly activeTitle?: ReactNode;
}

export function WorkspaceTabs<
  T extends { readonly id: string; readonly title: string },
>({
  tabs,
  activeId,
  label,
  activate,
  close,
  placement,
  renderName,
  pinned: isPinned,
  move,
  activeTitle,
}: TabProps<T>) {
  const reveal = useSet(revealViewTab$);
  const main = placement === "main";
  return (
    <Tabs
      value={activeId}
      onValueChange={(id) => {
        const next = tabs.find((tab) => {
          return tab.id === id;
        });
        if (next && next.id !== activeId) {
          activate(next);
        }
      }}
      className={
        main
          ? "min-w-0 @max-[26rem]/chat-header:hidden"
          : "shrink-0 border-b border-border bg-background px-2"
      }
    >
      {/* The Mac window's drag strip covers this row. Exclude the tabs. */}
      <ScrollArea.Root className="overflow-clip mac-control:[app-region:no-drag]">
        <ScrollArea.Viewport
          focusable={false}
          className="data-has-overflow-x:overscroll-x-contain"
        >
          <ScrollArea.Content>
            <TabsList
              variant="plain"
              aria-label={label}
              className="h-11 w-max justify-start"
            >
              {tabs.map((tab, index) => {
                const neighbor = tabs[index + 1] ?? tabs[index - 1];
                const pinned = isPinned?.(tab);
                const selected = tab.id === activeId;
                return (
                  <div
                    key={tab.id}
                    ref={selected ? reveal : undefined}
                    className={cn(
                      "group/tab relative h-full shrink py-1.5",
                      main
                        ? "flex items-center min-w-0 max-w-72 @max-[35rem]/chat-header:max-w-40"
                        : "min-w-24 max-w-48",
                    )}
                    {...(move && dragHandlers(tab.id, move))}
                    onAuxClick={(event) => {
                      if (main && event.button === 1) {
                        close(tab.id, neighbor);
                      }
                    }}
                  >
                    <TabsTrigger
                      value={tab.id}
                      data-tab-id={tab.id}
                      title={main ? tab.title : undefined}
                      aria-label={main ? tab.title : undefined}
                      className={cn(
                        "w-full justify-start px-2 pr-8 text-[13px] before:absolute before:inset-0 focus-visible:ring-inset",
                        selected && activeTitle && "absolute inset-x-0 h-8",
                      )}
                      onKeyDown={(event) => {
                        if (event.key === "Delete") {
                          event.preventDefault();
                          focusAfterTabClose(tab.id, event.currentTarget);
                          close(tab.id, neighbor);
                        }
                      }}
                    >
                      {selected && activeTitle ? null : renderName(tab)}
                    </TabsTrigger>
                    {selected && activeTitle && (
                      // The editable chat title owns an emoji button. Keep it
                      // alongside the tab trigger to avoid nested controls.
                      <div className="relative flex min-w-0 items-center pl-1 pr-8">
                        {activeTitle}
                      </div>
                    )}
                    <TabCloseButton
                      title={tab.title}
                      pinned={pinned}
                      selected={selected}
                      onClose={(trigger) => {
                        focusAfterTabClose(tab.id, trigger);
                        close(tab.id, neighbor);
                      }}
                    />
                  </div>
                );
              })}
            </TabsList>
          </ScrollArea.Content>
        </ScrollArea.Viewport>
        <ScrollBar orientation="horizontal" />
      </ScrollArea.Root>
    </Tabs>
  );
}
