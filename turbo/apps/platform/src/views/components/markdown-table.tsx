import { pageSignal$ } from "../../signals/page-signal.ts";
import { SidebarFullscreenAction } from "../okou-page/sidebar-fullscreen-action.tsx";
import type { ComponentPropsWithoutRef, ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Download, List, Loader2, Table2, X } from "lucide-react";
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
  DialogTrigger,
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
import { numberFormat$ } from "../../signals/locale-formatters.ts";
import {
  exportMarkdownTable$,
  markdownTableConnection$,
  connectMarkdownTable$,
  closeMarkdownTableConnection$,
  type TableGoogleConnection,
} from "../../signals/markdown-table-export.ts";
import {
  expandedMarkdownTable$,
  markdownTableFullscreen$,
  toggleMarkdownTableFullscreen$,
  setMarkdownTableExpanded$,
} from "../../signals/markdown-table-reader.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { MarkdownHorizontalScroll } from "./markdown-horizontal-scroll.tsx";

type TableProps = ComponentPropsWithoutRef<"table"> & { node?: Element };
type TableViewMode = "table" | "list";
type ExportMode = "excel" | "original" | "google";

interface TableDimensions {
  readonly rows: number;
  readonly columns: number;
}

const MARKDOWN_TABLE_CLASS = cn(
  "table w-full max-w-full border-separate border-spacing-0 overflow-hidden rounded-lg",
  "[&>*>tr]:border-0 [&>*>tr]:bg-transparent",
  "[&>*>tr>:is(th,td)]:border-0 [&>*>tr>:is(th,td)]:px-3 [&>*>tr>:is(th,td)]:py-2",
  "[&>*>tr>:is(th,td)]:text-left [&>*>tr>:is(th,td)]:text-foreground",
  "[&>*>tr>th]:bg-gray-100 [&>*>tr>th]:font-semibold",
  "[&>tbody>tr:nth-child(even)]:bg-gray-100/50",
);

// `overflow-visible` replaces the inline table's `overflow-hidden`: a clipping
// table becomes the sticky scrollport, so the header and first column would
// scroll away with the dialog viewport instead of staying pinned. The frozen
// column's fill and width cap only apply in table view; in bullet-list view
// they would outrank the list's transparent cells.
// The pinned cells overlap scrolled cells, so they stack locally: the corner
// above the header row, the header above the first column, and the first
// column above body cells. `isolate` keeps that order inside the table, below
// the dialog's overlay scrollbars that follow it in the same scroll area.
const EXPANDED_TABLE_CLASS = cn(
  MARKDOWN_TABLE_CLASS,
  "isolate m-0 min-w-max overflow-visible border-0 rounded-none text-sm leading-relaxed",
  "[&>thead>tr>th]:sticky [&>thead>tr>th]:top-0 [&>thead>tr>th]:z-20 [&>thead>tr>th]:border-b [&>thead>tr>th]:border-border [&>thead>tr>th]:bg-gray-100",
  "[&>*>tr>:is(th,td):first-child]:sticky [&>*>tr>:is(th,td):first-child]:left-0 not-group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td):first-child]:max-w-64",
  "[&>thead>tr>th:first-child]:z-30 [&>thead>tr>th:first-child]:bg-gray-100",
  "[&>tbody>tr>:is(th,td):first-child]:z-10 not-group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>tbody>tr:nth-child(odd)>:is(th,td):first-child]:bg-card not-group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>tbody>tr:nth-child(even)>:is(th,td):first-child]:bg-gray-50",
  "group-data-[overflow-x-start]/modal-table:[&>*>tr>:is(th,td):first-child]:border-r group-data-[overflow-x-start]/modal-table:[&>*>tr>:is(th,td):first-child]:border-border",
);

/**
 * Pure-CSS bullet-list layout for the expanded dialog's table, active while the
 * dialog's "Bullet list" segment is checked. The same `<table>` nodes stay
 * mounted, so switching views never re-renders the Markdown content: column 1
 * becomes a bold level-1 bullet and every other cell a level-2 bullet prefixed
 * with its HAST-annotated `data-column-label`.
 */
const DIALOG_LIST_VIEW_CLASS = cn(
  "group-has-[[data-table-view-option=list][data-checked]]/table-dialog:block group-has-[[data-table-view-option=list][data-checked]]/table-dialog:w-full group-has-[[data-table-view-option=list][data-checked]]/table-dialog:min-w-0",
  "group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>thead]:hidden",
  "group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>:is(tbody,tfoot)]:block group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>:is(tbody,tfoot)]:px-5 group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>:is(tbody,tfoot)]:py-3",
  "group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr]:block group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>tbody>tr:nth-child(even)]:bg-transparent group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr]:py-1.5",
  "group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td)]:static group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td)]:bg-transparent group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td)]:p-0 group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td)]:whitespace-normal group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td)]:break-words",
  "group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td):first-child]:ml-4 group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td):first-child]:list-item group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td):first-child]:list-disc group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td):first-child]:font-semibold group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td):first-child]:marker:text-muted-foreground",
  "group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td):not(:first-child)]:mt-0.5 group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td):not(:first-child)]:ml-9 group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td):not(:first-child)]:list-item group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td):not(:first-child)]:list-[circle] group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td):not(:first-child)]:font-normal group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td):not(:first-child)]:marker:text-muted-foreground",
  "group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td)[data-column-label]]:before:font-medium group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td)[data-column-label]]:before:text-muted-foreground group-has-[[data-table-view-option=list][data-checked]]/table-dialog:[&>*>tr>:is(th,td)[data-column-label]]:before:[content:attr(data-column-label)_':_']",
);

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

function TableDimensionsLabel({ rows, columns }: TableDimensions) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  return `${t(
    ($) => {
      return $.markdown.tableExport.rows;
    },
    { count: rows, formattedCount: numberFormat.format(rows) },
  )} · ${t(
    ($) => {
      return $.markdown.tableExport.columns;
    },
    { count: columns, formattedCount: numberFormat.format(columns) },
  )}`;
}

function ExportableTable({
  node,
  children,
  className,
  ...props
}: ComponentPropsWithoutRef<"table"> & { node: Element }) {
  const signal = useGet(pageSignal$);
  const threadId = node.data?.tableExportThreadId;
  const connection = useGet(markdownTableConnection$);
  const [operation, exportTable] = useLoadableSet(exportMarkdownTable$);
  const pending = operation.state === "loading";
  const connecting = connection?.params.table === node;
  const dimensions = getMarkdownTableDimensions(node);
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
  const exportMenu = (
    <TableExportMenu
      pending={pending}
      disabled={pending || connecting}
      threadId={threadId}
      onExport={run}
    />
  );
  const card = (
    <Card className="group/table my-3 min-w-0 rounded-3xl p-2">
      <MarkdownHorizontalScroll className="rounded-2xl" fadeEdges>
        <table
          {...props}
          className={cn(
            MARKDOWN_TABLE_CLASS,
            "m-0 min-w-max border-0",
            className,
          )}
        >
          {children}
        </table>
      </MarkdownHorizontalScroll>
      <div
        data-markdown-ui
        className="mt-1 flex items-center justify-between gap-3 px-0.5"
      >
        <p className="m-0 pl-3 text-xs text-muted-foreground">
          <TableDimensionsLabel {...dimensions} />
        </p>
        <div className="flex shrink-0 items-center gap-1">
          <ExpandTableTrigger />
          {exportMenu}
        </div>
      </div>
    </Card>
  );

  return (
    <ExpandableTableDialog
      node={node}
      suspended={connecting}
      dimensions={dimensions}
      exportMenu={exportMenu}
      table={
        <table
          {...props}
          className={cn(
            EXPANDED_TABLE_CLASS,
            DIALOG_LIST_VIEW_CLASS,
            className,
          )}
        >
          {children}
        </table>
      }
    >
      {card}
    </ExpandableTableDialog>
  );
}

// Inline tables keep their natural height; the trigger only appears once the
// table overflows the transcript column.
function ExpandTableTrigger() {
  const { t } = useTranslation();
  return (
    <DialogTrigger
      render={
        <IconButton
          aria-label={t(($) => {
            return $.markdown.tableExport.expand;
          })}
          className="hidden shrink-0 text-muted-foreground hover:text-foreground group-has-[[data-has-overflow-x]]/table:flex [@media(hover:none),(pointer:coarse),(any-pointer:coarse)]:size-11"
        />
      }
    >
      <Table2 className="size-4" aria-hidden="true" />
    </DialogTrigger>
  );
}

// Uncontrolled: the checked segment drives the dialog's CSS through `:has()`,
// so switching views does not re-render the table.
function TableViewSegments() {
  const { t } = useTranslation();
  return (
    <SegmentControl<TableViewMode>
      size="xs"
      defaultValue="table"
      aria-label={t(($) => {
        return $.markdown.tableExport.viewMode;
      })}
      className="[@media(hover:none),(pointer:coarse),(any-pointer:coarse)]:h-11"
    >
      <SegmentControlItem
        value="table"
        data-table-view-option="table"
        className="aspect-square px-0"
        aria-label={t(($) => {
          return $.markdown.tableExport.tableView;
        })}
      >
        <Table2 aria-hidden="true" />
      </SegmentControlItem>
      <SegmentControlItem
        value="list"
        data-table-view-option="list"
        className="aspect-square px-0"
        aria-label={t(($) => {
          return $.markdown.tableExport.listView;
        })}
      >
        <List aria-hidden="true" />
      </SegmentControlItem>
    </SegmentControl>
  );
}

function ExpandableTableDialog({
  node,
  suspended,
  dimensions,
  exportMenu,
  table,
  children,
}: {
  readonly node: Element;
  // The Google connection dialog for this table replaces the expanded view
  // instead of stacking a second modal on top of it.
  readonly suspended: boolean;
  readonly dimensions: TableDimensions;
  readonly exportMenu: ReactNode;
  readonly table: ReactNode;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const expanded = useGet(expandedMarkdownTable$) === node;
  const setExpanded = useSet(setMarkdownTableExpanded$);
  const fullscreen = useGet(markdownTableFullscreen$) && expanded;
  const toggle = useSet(toggleMarkdownTableFullscreen$);
  const listViewAvailable = dimensions.columns > 1 && dimensions.rows > 0;
  return (
    <Dialog
      open={expanded && !suspended}
      onOpenChange={(open, details) => {
        if (!open && fullscreen && details.reason === "escape-key") {
          details.cancel();
          toggle();
          return;
        }
        setExpanded(node, open, signal);
      }}
    >
      {children}
      <DialogContent
        mode={fullscreen ? "fullscreen" : "windowed"}
        maxWidth={1440}
        // The bullet list is much taller than the table; top anchoring keeps
        // the header and view toggle still when the view switches.
        position="top"
        scrollable={false}
        showCloseButton={false}
        aria-describedby={undefined}
        contentClassName="group/table-dialog flex flex-col gap-0 p-0"
      >
        <div
          data-markdown-ui
          className="flex shrink-0 items-center justify-between gap-3 border-b border-border px-5 py-3"
        >
          <DialogTitle className="m-0 text-sm font-medium text-muted-foreground">
            <TableDimensionsLabel {...dimensions} />
          </DialogTitle>
          <div className="flex shrink-0 items-center gap-1">
            {listViewAvailable ? <TableViewSegments /> : null}
            {exportMenu}
            <SidebarFullscreenAction
              alwaysVisible
              fullscreen={fullscreen}
              onToggleFullscreen={toggle}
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
            <ScrollArea.Content className="min-w-max group-has-[[data-table-view-option=list][data-checked]]/table-dialog:min-w-0">
              {table}
            </ScrollArea.Content>
          </ScrollArea.Viewport>
          <ScrollBar orientation="vertical" />
          <ScrollBar orientation="horizontal" />
        </ScrollArea.Root>
      </DialogContent>
    </Dialog>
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
