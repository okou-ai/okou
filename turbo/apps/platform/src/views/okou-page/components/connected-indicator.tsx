import { cn } from "@okouai/ui";
import { CircleCheck } from "lucide-react";
import { useTranslation } from "react-i18next";

export function ConnectedIndicator({
  testId,
  connectedDetail,
  wrap = false,
  variant = "badge",
}: {
  readonly wrap?: boolean;
  readonly variant?: "badge" | "text";
  readonly testId?: string;
  readonly connectedDetail?: string | null;
}) {
  const { t } = useTranslation();

  return (
    <span
      data-testid={testId}
      className={cn(
        "inline-flex min-w-0",
        variant === "text"
          ? "items-start gap-3 text-[13px] leading-5 text-foreground"
          : "items-center gap-1.5 rounded-lg border border-border bg-background px-1.5 py-1 text-xs font-medium text-secondary-foreground",
        wrap && "flex-1",
        !wrap && variant === "badge" && "max-w-52 shrink-0",
      )}
    >
      <CircleCheck
        className={cn(
          "shrink-0 text-green-600",
          variant === "text" ? "m-0.5 size-4" : "size-3",
        )}
        aria-hidden="true"
      />
      <span className={cn("min-w-0", wrap ? "wrap-anywhere" : "truncate")}>
        {connectedDetail
          ? t(
              ($) => {
                return $.works.connectedWithDetail;
              },
              { detail: connectedDetail },
            )
          : t(($) => {
              return $.works.connected;
            })}
      </span>
    </span>
  );
}
