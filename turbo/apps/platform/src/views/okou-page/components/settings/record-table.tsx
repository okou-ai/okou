import {
  cn,
  Skeleton,
  surfaceVariants,
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from "@okouai/ui";
import type { MouseEventHandler, ReactNode } from "react";
import { useTranslation } from "react-i18next";

type RecordTone = "neutral" | "warning" | "danger";

interface RecordStatus {
  readonly label: string;
  readonly tone: RecordTone;
}

const WIDE_COLUMN = "hidden @xl/table:table-cell";
const NARROW_LINE = "mt-0.5 text-xs @xl/table:hidden";
const SKELETON_ROWS = [0, 1, 2] as const;

function statusToneClass(tone: RecordTone): string {
  return cn(
    "text-muted-foreground",
    tone === "warning" && "text-brand-text",
    tone === "danger" && "text-destructive",
  );
}

/**
 * Money records in Settings: invoices and wallet activity. One column order and
 * one set of widths, so moving between the two pages never moves a column.
 */
export function RecordTable({
  label,
  recordLabel,
  loading,
  loadingLabel,
  containerClassName,
  children,
}: {
  readonly label: string;
  readonly recordLabel: string;
  readonly loading: boolean;
  readonly loadingLabel: string;
  readonly containerClassName?: string;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <>
      {loading && (
        <span role="status" className="sr-only">
          {loadingLabel}
        </span>
      )}
      <Table
        aria-label={label}
        aria-busy={loading}
        containerClassName={containerClassName}
      >
        <TableHeader>
          <TableRow>
            <TableHead>{recordLabel}</TableHead>
            <TableHead className={cn(WIDE_COLUMN, "w-60")}>
              {t(($) => {
                return $.settings.wallet.transactions.statusLabel;
              })}
            </TableHead>
            <TableHead className={cn(WIDE_COLUMN, "w-32")}>
              {t(($) => {
                return $.billing.invoices.date;
              })}
            </TableHead>
            <TableHead className="w-28 text-right @xl/table:w-32">
              {t(($) => {
                return $.billing.invoices.amount;
              })}
            </TableHead>
          </TableRow>
        </TableHeader>
        <TableBody>
          {loading
            ? SKELETON_ROWS.map((row) => {
                return <RecordRowSkeleton key={row} />;
              })
            : children}
        </TableBody>
      </Table>
    </>
  );
}

export function RecordRow({
  name,
  status,
  date,
  amount,
  onClick,
}: {
  readonly name: ReactNode;
  readonly status: RecordStatus | null;
  readonly date: ReactNode;
  readonly amount: string;
  readonly onClick?: MouseEventHandler<HTMLTableRowElement>;
}) {
  return (
    <TableRow
      interactive={onClick !== undefined}
      className={cn(onClick && "group/record cursor-default")}
      onClick={onClick}
    >
      {/* The status and date columns leave a narrow frame. The status moves
          under the name and the date under the amount, so nothing scrolls. */}
      <TableCell>
        <div className="flex min-w-0 items-center font-medium text-foreground">
          {name}
        </div>
        {status && (
          <div
            className={cn(
              NARROW_LINE,
              "truncate",
              statusToneClass(status.tone),
            )}
          >
            {status.label}
          </div>
        )}
      </TableCell>
      <TableCell
        className={cn(
          WIDE_COLUMN,
          "text-[13px]",
          statusToneClass(status?.tone ?? "neutral"),
        )}
      >
        {status?.label}
      </TableCell>
      <TableCell
        className={cn(
          WIDE_COLUMN,
          "text-[13px] text-muted-foreground tabular-nums",
        )}
      >
        {date}
      </TableCell>
      <TableCell className="text-right text-foreground tabular-nums">
        {amount}
        <div className={cn(NARROW_LINE, "text-muted-foreground")}>{date}</div>
      </TableCell>
    </TableRow>
  );
}

function RecordRowSkeleton() {
  return (
    <TableRow aria-hidden="true">
      <TableCell>
        <div className="flex h-9.5 flex-col justify-center gap-2 @xl/table:h-5">
          <Skeleton className="h-3.5 w-32 max-w-full" />
          <Skeleton className="h-3 w-20 @xl/table:hidden" />
        </div>
      </TableCell>
      <TableCell className={WIDE_COLUMN}>
        <Skeleton className="h-3.5 w-20" />
      </TableCell>
      <TableCell className={WIDE_COLUMN}>
        <Skeleton className="h-3.5 w-16" />
      </TableCell>
      <TableCell>
        <div className="flex h-9.5 flex-col items-end justify-center gap-2 @xl/table:h-5">
          <Skeleton className="h-3.5 w-14" />
          <Skeleton className="h-3 w-16 @xl/table:hidden" />
        </div>
      </TableCell>
    </TableRow>
  );
}

/** Stands where the table would be, on the same surface and text inset. */
export function RecordTableState({
  children,
}: {
  readonly children: ReactNode;
}) {
  return (
    <div
      className={surfaceVariants({
        className: "px-5 py-10 text-center text-sm text-muted-foreground",
      })}
    >
      {children}
    </div>
  );
}
