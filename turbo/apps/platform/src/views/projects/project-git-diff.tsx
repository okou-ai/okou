import { cn } from "@okouai/ui";
import type { DiffRow } from "../../lib/git-diff.ts";

export function ProjectGitDiff({
  rows,
}: {
  readonly rows: readonly DiffRow[];
}) {
  return (
    <div className="grid grid-cols-[max-content_max-content_1.5rem_minmax(0,1fr)] py-1 font-mono leading-5 tabular-nums">
      {rows.map(({ patchLine, oldLine, newLine, text }) => {
        if (oldLine === undefined && newLine === undefined) {
          return (
            <div
              key={patchLine}
              className="col-span-full bg-muted/50 px-3 whitespace-pre-wrap wrap-anywhere text-muted-foreground"
            >
              {text}
            </div>
          );
        }
        const added = oldLine === undefined;
        const removed = newLine === undefined;
        const Row = added ? "ins" : removed ? "del" : "div";
        return (
          <Row
            key={patchLine}
            className={cn(
              "col-span-full grid grid-cols-subgrid no-underline",
              added && "bg-emerald-500/10",
              removed && "bg-red-500/10",
            )}
          >
            <span className="pl-3 text-right text-muted-foreground select-none">
              {oldLine}
            </span>
            <span className="pl-3 text-right text-muted-foreground select-none">
              {newLine}
            </span>
            <span
              className={cn(
                "text-center font-semibold select-none",
                added && "text-emerald-700 dark:text-emerald-300",
                removed && "text-red-700 dark:text-red-300",
              )}
            >
              {added ? "+" : removed ? "−" : null}
            </span>
            <code className="min-w-0 pr-3 whitespace-pre-wrap wrap-anywhere">
              {text}
            </code>
          </Row>
        );
      })}
    </div>
  );
}
