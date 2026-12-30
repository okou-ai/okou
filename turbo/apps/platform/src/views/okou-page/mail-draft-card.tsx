import type { MailDraftStatus } from "@okouai/api-contracts/contracts/mail";
import { cn } from "@okouai/ui";
import type { ReactNode } from "react";

/**
 * The tinted mail status pill. It is not the shared `Badge`, which is a neutral
 * outlined chip with no tone, so it owns its geometry, including the line
 * height an arbitrary font size does not carry. Without it the pill took an
 * ancestor's line height and measured 33.5px in chat prose but 24.5px in the
 * mail panel, with more space above and below the label than beside it.
 */
export function MailDraftStatusBadge({
  status,
  icon,
  title,
  children,
  className,
}: {
  readonly status:
    MailDraftStatus | "bounced" | "reconnect" | "failed" | "unknown";
  readonly icon?: ReactNode;
  readonly title?: string;
  readonly children: ReactNode;
  readonly className?: string;
}) {
  return (
    <span
      title={title}
      className={cn(
        "inline-flex min-w-0 max-w-full items-center gap-1 rounded-full px-2 py-[3px] text-[11px] font-medium leading-snug [&>svg]:size-3",
        status === "sent" &&
          "bg-emerald-500/10 text-emerald-700 dark:text-emerald-300",
        status === "queued" && "bg-sky-500/10 text-sky-700 dark:text-sky-300",
        (status === "draft" || status === "sending") &&
          "bg-amber-500/10 text-amber-700 dark:text-amber-300",
        (status === "bounced" ||
          status === "reconnect" ||
          status === "failed") &&
          "bg-destructive/10 text-destructive dark:text-red-300",
        (status === "deleted" || status === "unknown") &&
          "bg-muted text-muted-foreground",
        className,
      )}
    >
      {icon}
      <span className="truncate">{children}</span>
    </span>
  );
}
