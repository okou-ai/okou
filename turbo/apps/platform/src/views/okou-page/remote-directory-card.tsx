import { ChevronRight } from "lucide-react";
import { surfaceVariants } from "@okouai/ui";
import type { ReactNode } from "react";
import { Link } from "../router/link.tsx";

export function RemoteDirectoryCard({
  name,
  linkLabel,
  linkId,
  params,
  icon,
  description,
  summary,
  actions,
}: {
  readonly name: string;
  readonly linkLabel: string;
  readonly linkId?: string;
  readonly params: URLSearchParams;
  readonly icon: ReactNode;
  readonly description: ReactNode;
  readonly summary: ReactNode;
  readonly actions: ReactNode;
}) {
  return (
    <article
      className={surfaceVariants({
        interactive: true,
        className: "relative isolate flex min-w-0 flex-col",
      })}
    >
      <Link
        id={linkId}
        pathname="/connectors"
        options={{ searchParams: params }}
        aria-label={linkLabel}
        className="absolute inset-0 z-10 rounded-[inherit] outline-none focus-visible:ring-2 focus-visible:ring-ring"
      />
      <div className="flex min-w-0 flex-1 items-center gap-3 px-5 py-4">
        <span className="grid size-9 shrink-0 place-items-center rounded-lg border border-divider/60 bg-gray-50 text-foreground">
          {icon}
        </span>
        <div className="min-w-0">
          <h3 className="truncate text-sm font-medium" title={name}>
            {name}
          </h3>
          <div className="text-xs text-muted-foreground">{description}</div>
        </div>
      </div>
      <div className="flex min-h-11 items-center justify-between gap-2 border-t border-border/50 pl-5 pr-2 text-xs text-muted-foreground">
        {summary}
        {actions ? (
          <div className="relative z-20">{actions}</div>
        ) : (
          <ChevronRight size={14} aria-hidden className="mr-2" />
        )}
      </div>
    </article>
  );
}
