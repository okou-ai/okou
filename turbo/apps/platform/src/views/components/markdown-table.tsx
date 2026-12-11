import { useRef, useState, type ComponentPropsWithoutRef } from "react";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Download, List, Loader2, Maximize2, Table2, X } from "lucide-react";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  BrandGoogleDrive,
  BrandGoogleSheets,
  Button,
  Card,
  cn,
  Dialog,
  DialogClose,
  DialogContent,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  IconButton,
  ScrollArea,
  ScrollBar,
  SegmentControl,
  SegmentControlItem,
} from "@okouai/ui";
import type { Element } from "hast";
import { getMarkdownTableDimensions } from "../../lib/markdown-table-dimensions.ts";
import { captureArtifactAction } from "../../lib/posthog.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { numberFormat$ } from "../../signals/locale-formatters.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  exportMarkdownTable$,
  markdownTableConnection$,
  connectMarkdownTable$,
  closeMarkdownTableConnection$,
  type TableGoogleConnection,
} from "../../signals/markdown-table-export.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { MarkdownHorizontalScroll } from "./markdown-horizontal-scroll.tsx";

type TableProps = ComponentPropsWithoutRef<"table"> & { node?: Element };
type TableViewMode = "table" | "list";
type ExportMode = "excel" | "original" | "google";

const MARKDOWN_TABLE_CLASS = cn(
  "table w-full max-w-full border-separate border-spacing-0 overflow-hidden rounded-lg",
  "[&>*>tr]:border-0 [&>*>tr]:bg-transparent",
  "[&>*>tr>:is(th,td)]:border-0 [&>*>tr>:is(th,td)]:px-3 [&>*>tr>:is(th,td)]:py-2",
  "[&>*>tr>:is(th,td)]:text-left [&>*>tr>:is(th,td)]:text-foreground",
  "[&>*>tr>th]:bg-gray-100 [&>*>tr>th]:font-semibold",
  "[&>tbody>tr:nth-child(even)]:bg-gray-100/50",
);

/**
 * Pure-CSS transformation of the existing semantic `<table>` into a two-level
 * bullet list when the surrounding card carries `data-table-view="list"`.
 * Column 1 renders as a bold level-1 bullet and subsequent columns render as
 * nested level-2 bullets prefixed with their HAST-annotated `data-column-label`.
 * Keeping the same DOM nodes avoids React remounts and preserves inline rich
 * content and streaming updates with zero render side effects.
 */
const MARKDOWN_TABLE_LIST_VIEW_CLASS = cn(
  "group-data-[table-view=list]/table:block group-data-[table-view=list]/table:w-full group-data-[table-view=list]/table:min-w-0 group-data-[table-view=list]/table:overflow-visible group-data-[table-view=list]/table:rounded-none",
  "group-data-[table-view=list]/table:[&>thead]:hidden",
  "group-data-[table-view=list]/table:[&>:is(tbody,tfoot)]:block group-data-[table-view=list]/table:[&>:is(tbody,tfoot)]:px-3 group-data-[table-view=list]/table:[&>:is(tbody,tfoot)]:py-2",
  "group-data-[table-view=list]/table:[&>*>tr]:block group-data-[table-view=list]/table:[&>*>tr]:bg-transparent group-data-[table-view=list]/table:[&>tbody>tr:nth-child(even)]:bg-transparent group-data-[table-view=list]/table:[&>*>tr]:py-1.5",
  "group-data-[table-view=list]/table:[&>*>tr>:is(th,td)]:bg-transparent group-data-[table-view=list]/table:[&>*>tr>:is(th,td)]:p-0 group-data-[table-view=list]/table:[&>*>tr>:is(th,td)]:leading-relaxed group-data-[table-view=list]/table:[&>*>tr>:is(th,td)]:whitespace-normal group-data-[table-view=list]/table:[&>*>tr>:is(th,td)]:break-words",
  "group-data-[table-view=list]/table:[&>*>tr>:is(th,td):first-child]:ml-4 group-data-[table-view=list]/table:[&>*>tr>:is(th,td):first-child]:list-item group-data-[table-view=list]/table:[&>*>tr>:is(th,td):first-child]:list-disc group-data-[table-view=list]/table:[&>*>tr>:is(th,td):first-child]:font-semibold group-data-[table-view=list]/table:[&>*>tr>:is(th,td):first-child]:marker:text-muted-foreground",
  "group-data-[table-view=list]/table:[&>*>tr>:is(th,td):not(:first-child)]:mt-0.5 group-data-[table-view=list]/table:[&>*>tr>:is(th,td):not(:first-child)]:ml-9 group-data-[table-view=list]/table:[&>*>tr>:is(th,td):not(:first-child)]:list-item group-data-[table-view=list]/table:[&>*>tr>:is(th,td):not(:first-child)]:list-[circle] group-data-[table-view=list]/table:[&>*>tr>:is(th,td):not(:first-child)]:font-normal group-data-[table-view=list]/table:[&>*>tr>:is(th,td):not(:first-child)]:marker:text-muted-foreground",
  "group-data-[table-view=list]/table:[&>*>tr>:is(th,td)[data-column-label]]:before:font-medium group-data-[table-view=list]/table:[&>*>tr>:is(th,td)[data-column-label]]:before:text-muted-foreground group-data-[table-view=list]/table:[&>*>tr>:is(th,td)[data-column-label]]:before:[content:attr(data-column-label)_':_']",
);

const EXPANDED_TABLE_CLASS = cn(
  MARKDOWN_TABLE_CLASS,
  "m-0 min-w-max border-0 rounded-none text-sm leading-relaxed",
  "[&>thead>tr>th]:sticky [&>thead>tr>th]:top-0 [&>thead>tr>th]:z-20 [&>thead>tr>th]:border-b [&>thead>tr>th]:border-border [&>thead>tr>th]:bg-gray-100",
  "[&>*>tr>:is(th,td):first-child]:sticky [&>*>tr>:is(th,td):first-child]:left-0 [&>*>tr>:is(th,td):first-child]:max-w-64",
  "[&>thead>tr>th:first-child]:z-30 [&>thead>tr>th:first-child]:bg-gray-100",
  "[&>tbody>tr>:is(th,td):first-child]:z-10 [&>tbody>tr:nth-child(odd)>:is(th,td):first-child]:bg-card [&>tbody>tr:nth-child(even)>:is(th,td):first-child]:bg-gray-50",
  "group-data-[overflow-x-start]/modal-table:[&>*>tr>:is(th,td):first-child]:border-r group-data-[overflow-x-start]/modal-table:[&>*>tr>:is(th,td):first-child]:border-border",
);

const MIN_VISIBLE_AFTER_COLLAPSE_PX = 120;

function findVerticalScrollParent(element: HTMLElement): HTMLElement | null {
  let current = element.parentElement;
  while (current) {
    const { overflowY } = getComputedStyle(current);
    if (
      overflowY === "auto" ||
      overflowY === "scroll" ||
      overflowY === "overlay"
    ) {
      return current;
    }
    current = current.parentElement;
  }
  const scrollingElement = document.scrollingElement;
  return scrollingElement instanceof HTMLElement ? scrollingElement : null;
}

function getViewportTop(viewport: HTMLElement): number {
  return viewport === document.scrollingElement
    ? 0
    : viewport.getBoundingClientRect().top;
}

/**
 * Switches `data-table-view` directly on the card so the table never re-renders,
 * while keeping the card's top edge stationary in its scroll container. If the
 * user collapses a tall bullet list after scrolling past its top, clamp to the
 * top of the scroll container instead of letting the collapsed table vanish
 * above the viewport.
 */
function applyTableViewPreservingHead(
  card: HTMLElement | null,
  nextView: TableViewMode,
): void {
  if (!card) {
    return;
  }
  const viewport = findVerticalScrollParent(card);
  if (!viewport) {
    card.dataset.tableView = nextView;
    return;
  }
  const prevTop = card.getBoundingClientRect().top - getViewportTop(viewport);
  const anchoringAlreadyDisabled = viewport.classList.contains(
    "[overflow-anchor:none]",
  );
  viewport.classList.add("[overflow-anchor:none]");
  card.dataset.tableView = nextView;
  const nextBounds = card.getBoundingClientRect();
  const nextTop = nextBounds.top - getViewportTop(viewport);
  const minVisible = Math.min(nextBounds.height, MIN_VISIBLE_AFTER_COLLAPSE_PX);
  const targetTop =
    prevTop >= 0 || nextBounds.height + prevTop >= minVisible ? prevTop : 0;
  const delta = nextTop - targetTop;
  if (delta !== 0) {
    viewport.scrollTop += delta;
  }
  if (!anchoringAlreadyDisabled) {
    viewport.classList.remove("[overflow-anchor:none]");
  }
}

export function MarkdownTable({
  node,
  children,
  className,
  ...props
}: TableProps) {
  if (!node) {
    return (
      <MarkdownHorizontalScroll>
        <table
          {...props}
          className={cn(
            MARKDOWN_TABLE_CLASS,
            "my-3.5 border border-surface-border",
            className,
          )}
        >
          {children}
        </table>
      </MarkdownHorizontalScroll>
    );
  }
  return (
    <ExportableTable {...props} node={node} className={className}>
      {children}
    </ExportableTable>
  );
}

function TableExportMenu({
  pending,
  disabled,
  threadId,
  onExport,
}: {
  readonly pending: boolean;
  readonly disabled: boolean;
  readonly threadId: string | undefined;
  readonly onExport: (mode: ExportMode) => void;
}) {
  const { t } = useTranslation();
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <IconButton
            aria-label={
              pending
                ? t(($) => {
                    return $.markdown.tableExport.saving;
                  })
                : t(($) => {
                    return $.markdown.tableExport.export;
                  })
            }
            disabled={disabled}
            aria-busy={pending}
            className="shrink-0 text-muted-foreground hover:text-foreground disabled:opacity-50 [@media(hover:none),(pointer:coarse),(any-pointer:coarse)]:size-11"
          />
        }
      >
        {pending ? (
          <Loader2 className="size-4 animate-spin" aria-hidden="true" />
        ) : (
          <Download className="size-4" aria-hidden="true" />
        )}
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end">
        <DropdownMenuItem
          className="[@media(hover:none),(pointer:coarse),(any-pointer:coarse)]:min-h-11"
          onClick={() => {
            return onExport("excel");
          }}
        >
          <Download />
          {t(($) => {
            return $.markdown.tableExport.excel;
          })}
        </DropdownMenuItem>
        <DropdownMenuItem
          className="[@media(hover:none),(pointer:coarse),(any-pointer:coarse)]:min-h-11"
          disabled={!threadId}
          onClick={() => {
            return onExport("original");
          }}
        >
          <BrandGoogleDrive />
          {t(($) => {
            return $.markdown.tableExport.drive;
          })}
        </DropdownMenuItem>
        <DropdownMenuItem
          className="[@media(hover:none),(pointer:coarse),(any-pointer:coarse)]:min-h-11"
          disabled={!threadId}
          onClick={() => {
            return onExport("google");
          }}
        >
          <BrandGoogleSheets />
          {t(($) => {
            return $.markdown.tableExport.sheets;
          })}
        </DropdownMenuItem>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function ExportableTable({
  node,
  children,
  className,
  ...props
}: ComponentPropsWithoutRef<"table"> & { node: Element }) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const numberFormat = useGet(numberFormat$);
  const tableReaderEnabled =
    useLastResolved(featureSwitches$)?.[
      FeatureSwitchKey.MarkdownTableReader
    ] === true;
  const threadId = node.data?.tableExportThreadId;
  const connection = useGet(markdownTableConnection$);
  const [operation, exportTable] = useLoadableSet(exportMarkdownTable$);
  const [expanded, setExpanded] = useState(false);
  const cardRef = useRef<HTMLDivElement>(null);
  const expandButtonRef = useRef<HTMLButtonElement>(null);
  const pending = operation.state === "loading";
  const exportDisabled = pending || connection?.params.table === node;
  const { rows: rowCount, columns: columnCount } =
    getMarkdownTableDimensions(node);
  const canListView = columnCount > 1 && rowCount > 0;
  const dimensionsLabel = `${t(
    ($) => {
      return $.markdown.tableExport.rows;
    },
    { count: rowCount, formattedCount: numberFormat.format(rowCount) },
  )} · ${t(
    ($) => {
      return $.markdown.tableExport.columns;
    },
    {
      count: columnCount,
      formattedCount: numberFormat.format(columnCount),
    },
  )}`;

  const run = (mode: ExportMode) => {
    const surface = "inline_table";
    captureArtifactAction(
      mode === "excel"
        ? { action: "download", surface, artifact_type: "spreadsheet" }
        : {
            action: "google_drive_sync",
            surface,
            target: mode === "google" ? "spreadsheet" : "file",
          },
    );
    detach(
      exportTable(node, mode, threadId, signal),
      Reason.DomCallback,
      "export markdown table",
    );
  };

  return (
    <>
      <Card
        ref={cardRef}
        className={cn(
          "my-3 min-w-0 rounded-3xl p-2",
          tableReaderEnabled &&
            "group/table overflow-clip [overflow-anchor:none]",
        )}
      >
        <MarkdownHorizontalScroll
          className="rounded-2xl"
          fadeEdges={tableReaderEnabled}
        >
          <table
            {...props}
            className={cn(
              MARKDOWN_TABLE_CLASS,
              "m-0 min-w-max border-0",
              tableReaderEnabled && MARKDOWN_TABLE_LIST_VIEW_CLASS,
              className,
            )}
          >
            {children}
          </table>
        </MarkdownHorizontalScroll>
        <div
          data-markdown-ui
          className={cn(
            "mt-1 flex items-center justify-between gap-3 px-0.5",
            tableReaderEnabled &&
              "sticky bottom-0 z-10 -mx-2 -mb-2 rounded-b-3xl bg-card px-2.5 py-2",
          )}
        >
          <p className="m-0 pl-3 text-xs text-muted-foreground">
            {dimensionsLabel}
          </p>
          <div className="flex shrink-0 items-center gap-1">
            {tableReaderEnabled && canListView ? (
              <SegmentControl<TableViewMode>
                size="xs"
                defaultValue="table"
                aria-label={t(($) => {
                  return $.markdown.tableExport.viewMode;
                })}
                className="hidden group-has-[[data-has-overflow-x]]/table:inline-flex group-data-[table-view=list]/table:inline-flex"
                onValueChange={(nextView) => {
                  applyTableViewPreservingHead(cardRef.current, nextView);
                }}
              >
                <SegmentControlItem
                  value="table"
                  className="aspect-square px-0"
                  aria-label={t(($) => {
                    return $.markdown.tableExport.tableView;
                  })}
                >
                  <Table2 aria-hidden="true" />
                </SegmentControlItem>
                <SegmentControlItem
                  value="list"
                  className="aspect-square px-0"
                  aria-label={t(($) => {
                    return $.markdown.tableExport.listView;
                  })}
                >
                  <List aria-hidden="true" />
                </SegmentControlItem>
              </SegmentControl>
            ) : null}
            {tableReaderEnabled ? (
              <IconButton
                ref={expandButtonRef}
                aria-label={t(($) => {
                  return $.markdown.tableExport.expand;
                })}
                className="hidden shrink-0 text-muted-foreground hover:text-foreground group-has-[[data-has-overflow-x]]/table:flex group-data-[table-view=list]/table:flex [@media(hover:none),(pointer:coarse),(any-pointer:coarse)]:size-11"
                onClick={() => {
                  setExpanded(true);
                }}
              >
                <Maximize2 className="size-4" aria-hidden="true" />
              </IconButton>
            ) : null}
            <TableExportMenu
              pending={pending}
              disabled={exportDisabled}
              threadId={threadId}
              onExport={run}
            />
          </div>
        </div>
      </Card>
      {tableReaderEnabled && expanded && connection?.params.table !== node ? (
        <Dialog
          open
          onOpenChange={(open) => {
            if (!open) {
              setExpanded(false);
            }
          }}
        >
          <DialogContent
            maxWidth={1440}
            scrollable={false}
            showCloseButton={false}
            aria-describedby={undefined}
            finalFocus={expandButtonRef}
            contentClassName="flex flex-col gap-0 p-0"
          >
            <div
              data-markdown-ui
              className="flex shrink-0 items-center justify-between gap-3 border-b border-border px-5 py-3"
            >
              <DialogTitle className="m-0 text-sm font-medium text-muted-foreground">
                {dimensionsLabel}
              </DialogTitle>
              <div className="flex shrink-0 items-center gap-1">
                <TableExportMenu
                  pending={pending}
                  disabled={exportDisabled}
                  threadId={threadId}
                  onExport={run}
                />
                <DialogClose
                  render={
                    <IconButton
                      aria-label={t(($) => {
                        return $.actions.close;
                      })}
                      className="shrink-0 text-muted-foreground hover:text-foreground [@media(hover:none),(pointer:coarse),(any-pointer:coarse)]:size-11"
                    />
                  }
                >
                  <X className="size-4" aria-hidden="true" />
                </DialogClose>
              </div>
            </div>
            <ScrollArea.Root className="group/modal-table relative flex min-h-0 flex-1 flex-col overflow-clip">
              <ScrollArea.Viewport
                focusable="native"
                className="min-h-0 flex-1 overscroll-contain"
              >
                <ScrollArea.Content className="min-w-max">
                  <table
                    {...props}
                    className={cn(EXPANDED_TABLE_CLASS, className)}
                  >
                    {children}
                  </table>
                </ScrollArea.Content>
              </ScrollArea.Viewport>
              <ScrollBar orientation="vertical" />
              <ScrollBar orientation="horizontal" />
            </ScrollArea.Root>
          </DialogContent>
        </Dialog>
      ) : null}
    </>
  );
}

export function MarkdownTableConnectionDialog() {
  const connection = useGet(markdownTableConnection$);
  return connection ? (
    <TableGoogleConnectionDialog connection={connection} />
  ) : null;
}

function TableGoogleConnectionDialog({
  connection,
}: {
  readonly connection: TableGoogleConnection;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const closeConnection = useSet(closeMarkdownTableConnection$);
  const [connectionOperation, connect] = useLoadableSet(connectMarkdownTable$);
  const connecting = connectionOperation.state === "loading";
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) {
          closeConnection(connection, connecting);
        }
      }}
    >
      <DialogContent maxWidth="sm" aria-describedby={undefined}>
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return connection.account.intent === "reconnect"
                ? $.artifacts.googleDrive.reconnect
                : $.artifacts.googleDrive.connect;
            })}
          </DialogTitle>
        </DialogHeader>
        {connectionOperation.state === "hasError" && (
          <p role="alert" className="text-sm text-destructive">
            {String(connectionOperation.error)}
          </p>
        )}
        <DialogFooter>
          <Button
            disabled={connecting}
            onClick={() => {
              detach(
                connect(connection, signal),
                Reason.DomCallback,
                "connect table export to Google Drive",
              );
            }}
          >
            {connecting && <Loader2 className="animate-spin" />}
            {t(($) => {
              return $.connectors.actions.connect;
            })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
