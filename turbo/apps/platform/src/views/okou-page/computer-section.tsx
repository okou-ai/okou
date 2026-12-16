import type { ReactNode } from "react";
import { surfaceVariants } from "@okouai/ui";

/**
 * Okou, my and team computers share one card so their headings, descriptions
 * and row content sit on the same inset in every section. Rows bleed 8px past
 * that inset for their hover fill, so their radius is 20px minus what is left:
 * `rounded-xl` at 16px padding and `rounded-lg` at 20px.
 */
export const computerSectionClassName = surfaceVariants({
  className: "@container grid min-w-0 grid-cols-1 gap-4 p-4 sm:p-5",
});

export const computerRowRadius = "rounded-xl sm:rounded-lg";

export function ComputerSectionHeader({
  title,
  count,
  description,
  actions,
}: {
  readonly title: string;
  readonly count?: ReactNode;
  readonly description?: string;
  readonly actions?: ReactNode;
}) {
  return (
    <div className="flex flex-wrap items-center justify-between gap-x-3 gap-y-2">
      <div className="min-w-0 flex-1 basis-64">
        <h2 className="flex flex-wrap items-baseline gap-x-2 text-base font-semibold">
          {title}
          {count !== undefined && (
            <span className="text-xs font-normal text-muted-foreground tabular-nums">
              {count}
            </span>
          )}
        </h2>
        {description && (
          <p className="mt-0.5 text-sm text-muted-foreground">{description}</p>
        )}
      </div>
      {actions && (
        <div className="flex shrink-0 items-center gap-2">{actions}</div>
      )}
    </div>
  );
}
