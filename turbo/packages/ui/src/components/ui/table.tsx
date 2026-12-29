import * as React from "react";

import { cn } from "../../lib/utils";
import { surfaceVariants } from "./card";

/**
 * A list of records on the shared page surface. The frame, the 8px inset and
 * the row tiles match the product's other lists, so a table never needs its own
 * radius or border.
 *
 * The frame is a size container named `table`: columns that leave on a narrow
 * frame pair `hidden @xl/table:table-cell` with a second line in the first cell,
 * instead of scrolling the last column out of view.
 */
const Table = React.forwardRef<
  HTMLTableElement,
  React.TableHTMLAttributes<HTMLTableElement> & {
    /** Layout of the frame, such as `min-h-0` where the table owns scrolling. */
    readonly containerClassName?: string;
  }
>(({ className, containerClassName, ...props }, ref) => {
  return (
    <div
      className={surfaceVariants({
        className: cn(
          "@container/table isolate flex min-w-0 flex-col overflow-hidden",
          containerClassName,
        ),
      })}
    >
      <div className="min-h-0 scroll-pt-11 overflow-auto p-2">
        <table
          ref={ref}
          className={cn(
            "w-full table-fixed border-separate border-spacing-x-0 border-spacing-y-px caption-bottom text-left text-sm",
            className,
          )}
          {...props}
        />
      </div>
    </div>
  );
});
Table.displayName = "Table";

const TableHeader = React.forwardRef<
  HTMLTableSectionElement,
  React.HTMLAttributes<HTMLTableSectionElement>
>(({ className, ...props }, ref) => {
  return <thead ref={ref} className={cn("", className)} {...props} />;
});
TableHeader.displayName = "TableHeader";

const TableBody = React.forwardRef<
  HTMLTableSectionElement,
  React.HTMLAttributes<HTMLTableSectionElement>
>(({ className, ...props }, ref) => {
  return <tbody ref={ref} className={cn("", className)} {...props} />;
});
TableBody.displayName = "TableBody";

const TableRow = React.forwardRef<
  HTMLTableRowElement,
  React.HTMLAttributes<HTMLTableRowElement> & {
    /** The whole row opens something. Rows that only show data never hover. */
    readonly interactive?: boolean;
  }
>(({ className, interactive = false, ...props }, ref) => {
  return (
    <tr
      ref={ref}
      className={cn(
        interactive &&
          "hover:[&>td]:bg-state-hover active:[&>td]:bg-state-pressed",
        className,
      )}
      {...props}
    />
  );
});
TableRow.displayName = "TableRow";

const TableHead = React.forwardRef<
  HTMLTableCellElement,
  React.ThHTMLAttributes<HTMLTableCellElement>
>(({ className, ...props }, ref) => {
  return (
    <th
      ref={ref}
      scope="col"
      className={cn(
        "sticky top-0 z-10 h-9 bg-card px-3 text-left align-middle text-xs font-normal text-muted-foreground",
        className,
      )}
      {...props}
    />
  );
});
TableHead.displayName = "TableHead";

// The row is one rounded tile drawn by its cells. The rule above each row lives
// in the 1px row gap, so it never changes a row's height.
const TableCell = React.forwardRef<
  HTMLTableCellElement,
  React.TdHTMLAttributes<HTMLTableCellElement>
>(({ className, ...props }, ref) => {
  return (
    <td
      ref={ref}
      className={cn(
        "relative px-3 py-3 align-middle transition-colors first:rounded-l-xl last:rounded-r-xl before:pointer-events-none before:absolute before:inset-x-0 before:-top-px before:h-px before:bg-divider/50 first:before:left-3 last:before:right-3",
        className,
      )}
      {...props}
    />
  );
});
TableCell.displayName = "TableCell";

export { Table, TableHeader, TableBody, TableHead, TableRow, TableCell };
