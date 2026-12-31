import { cn } from "@okouai/ui";
import { useTranslation } from "react-i18next";

export function AgentStatus({
  session,
}: {
  readonly session: { readonly state: string };
}) {
  const { t } = useTranslation();
  const state = session.state;
  const label =
    state === "blocked"
      ? t(($) => {
          return $.localAgent.blocked;
        })
      : state === "working"
        ? t(($) => {
            return $.localAgent.working;
          })
        : state === "done"
          ? t(($) => {
              return $.localAgent.done;
            })
          : state === "error"
            ? t(($) => {
                return $.localAgent.error;
              })
            : state === "idle"
              ? t(($) => {
                  return $.localAgent.idle;
                })
              : null;
  return (
    label && (
      <span
        className={cn(
          "shrink-0 text-xs text-muted-foreground",
          state === "blocked" && "text-amber-700 dark:text-amber-400",
          state === "working" && "text-sky-700 dark:text-sky-400",
          state === "done" && "text-emerald-700 dark:text-emerald-400",
          state === "error" && "text-destructive",
        )}
      >
        {label}
      </span>
    )
  );
}
