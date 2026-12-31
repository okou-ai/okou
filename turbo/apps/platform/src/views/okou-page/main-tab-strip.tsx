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
import { X } from "lucide-react";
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
  selected,
  onClose,
}: {
  readonly title: string;
  readonly selected: boolean;
  readonly onClose: (trigger: HTMLElement) => void;
}) {
  const { t } = useTranslation();
  return (
    <span className="absolute top-1/2 right-1 flex -translate-y-1/2 items-center">
      <PanelAction
        className={cn(
          "size-6 text-muted-foreground hover:text-foreground",
          !selected &&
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
  readonly renderName: (tab: T) => ReactNode;
  readonly move: (from: string, to: string) => void;
  readonly activeTitle?: ReactNode;
}

export function MainTabStrip<
  T extends { readonly id: string; readonly title: string },
>({
  tabs,
  activeId,
  label,
  activate,
  close,
  renderName,
  move,
  activeTitle,
}: TabProps<T>) {
  const reveal = useSet(revealViewTab$);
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
      className="min-w-0 @max-[26rem]/chat-header:hidden"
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
                const selected = tab.id === activeId;
                return (
                  <div
                    key={tab.id}
                    ref={selected ? reveal : undefined}
                    className="group/tab relative flex h-full min-w-0 max-w-72 shrink items-center py-1.5 @max-[35rem]/chat-header:max-w-40"
                    {...dragHandlers(tab.id, move)}
                    onAuxClick={(event) => {
                      if (event.button === 1) {
                        close(tab.id, neighbor);
                      }
                    }}
                  >
                    <TabsTrigger
                      value={tab.id}
                      data-tab-id={tab.id}
                      title={tab.title}
                      aria-label={tab.title}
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
