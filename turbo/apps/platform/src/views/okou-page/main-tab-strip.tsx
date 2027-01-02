import type { DragEvent, ReactNode } from "react";
import { useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  PanelAction,
  ScrollArea,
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

export function TabCloseButton({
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
  readonly close: (id: string) => void;
  readonly renderName: (tab: T, selected: boolean) => ReactNode;
  readonly move: (from: string, to: string) => void;
  readonly iconAction?: ReactNode;
  readonly rename?: () => void;
}

export function MainTabStrip<
  T extends {
    readonly id: string;
    readonly title: string;
    readonly description?: string;
  },
>({
  tabs,
  activeId,
  label,
  activate,
  close,
  renderName,
  move,
  iconAction,
  rename,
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
          className="scroll-px-6 data-has-overflow-x:overscroll-x-contain data-overflow-x-start:mask-l-from-[calc(100%-1.25rem)] data-overflow-x-end:mask-r-from-[calc(100%-1.25rem)]"
        >
          {/* Base UI sizes the content to its titles. Fit the row instead, so
              titles shorten before it scrolls. */}
          <ScrollArea.Content style={{ minWidth: 0 }}>
            <TabsList
              variant="plain"
              aria-label={label}
              className="h-11 w-full justify-start"
            >
              {tabs.map((tab) => {
                const selected = tab.id === activeId;
                return (
                  <div
                    key={tab.id}
                    ref={selected ? reveal : undefined}
                    className="group/tab relative flex h-full min-w-25 max-w-72 shrink items-center py-1.5 @max-[35rem]/chat-header:max-w-40"
                    {...dragHandlers(tab.id, move)}
                    onAuxClick={(event) => {
                      if (event.button === 1) {
                        close(tab.id);
                      }
                    }}
                  >
                    <TabsTrigger
                      value={tab.id}
                      data-tab-id={tab.id}
                      title={tab.title}
                      aria-label={tab.title}
                      aria-description={tab.description}
                      className="w-full justify-start px-2 pr-8 text-[13px] before:absolute before:inset-0 focus-visible:ring-inset"
                      onDoubleClick={selected ? rename : undefined}
                      onKeyDown={(event) => {
                        if (event.key === "Delete") {
                          event.preventDefault();
                          focusAfterTabClose(tab.id, event.currentTarget);
                          close(tab.id);
                        }
                      }}
                    >
                      {renderName(tab, selected)}
                    </TabsTrigger>
                    {/* The icon stays inside the tab. Its edit button is a sibling. */}
                    {selected && iconAction}
                    <TabCloseButton
                      title={tab.title}
                      selected={selected}
                      onClose={(trigger) => {
                        focusAfterTabClose(tab.id, trigger);
                        close(tab.id);
                      }}
                    />
                  </div>
                );
              })}
            </TabsList>
          </ScrollArea.Content>
        </ScrollArea.Viewport>
      </ScrollArea.Root>
    </Tabs>
  );
}
