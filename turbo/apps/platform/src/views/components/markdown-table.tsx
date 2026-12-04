import type { ComponentPropsWithoutRef } from "react";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Download, Loader2 } from "lucide-react";
import {
  BrandGoogleDrive,
  BrandGoogleSheets,
  Button,
  Card,
  cn,
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogFooter,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  IconButton,
} from "@okouai/ui";
import type { Element } from "hast";
import { getMarkdownTableDimensions } from "../../lib/markdown-table-dimensions.ts";
import { captureArtifactAction } from "../../lib/posthog.ts";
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

const MARKDOWN_TABLE_CLASS = cn(
  "table w-full max-w-full border-separate border-spacing-0 overflow-hidden rounded-lg",
  "[&>*>tr]:border-0 [&>*>tr]:bg-transparent",
  "[&>*>tr>:is(th,td)]:border-0 [&>*>tr>:is(th,td)]:px-3 [&>*>tr>:is(th,td)]:py-2",
  "[&>*>tr>:is(th,td)]:text-left [&>*>tr>:is(th,td)]:text-foreground",
  "[&>*>tr>th]:bg-gray-100 [&>*>tr>th]:font-semibold",
  "[&>tbody>tr:nth-child(even)]:bg-gray-100/50",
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

function ExportableTable({
  node,
  children,
  className,
  ...props
}: ComponentPropsWithoutRef<"table"> & { node: Element }) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const numberFormat = useGet(numberFormat$);
  const threadId = node.data?.tableExportThreadId;
  const connection = useGet(markdownTableConnection$);
  const [operation, exportTable] = useLoadableSet(exportMarkdownTable$);
  const pending = operation.state === "loading";
  const { rows: rowCount, columns: columnCount } =
    getMarkdownTableDimensions(node);
  const run = (mode: "excel" | "original" | "google") => {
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
    <Card className="my-3 min-w-0 rounded-3xl p-2">
      <MarkdownHorizontalScroll className="rounded-2xl">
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
          {t(
            ($) => {
              return $.markdown.tableExport.rows;
            },
            { count: rowCount, formattedCount: numberFormat.format(rowCount) },
          )}
          {" · "}
          {t(
            ($) => {
              return $.markdown.tableExport.columns;
            },
            {
              count: columnCount,
              formattedCount: numberFormat.format(columnCount),
            },
          )}
        </p>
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
                disabled={pending || connection?.params.table === node}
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
                return run("excel");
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
                return run("original");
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
                return run("google");
              }}
            >
              <BrandGoogleSheets />
              {t(($) => {
                return $.markdown.tableExport.sheets;
              })}
            </DropdownMenuItem>
          </DropdownMenuContent>
        </DropdownMenu>
      </div>
    </Card>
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
