import type { ReactNode } from "react";
import { Button } from "@okouai/ui";
import { ExternalLink, X } from "lucide-react";
import { useTranslation } from "react-i18next";

export function DesktopApprovalPopupShell({
  threadId,
  onOpenThread,
  onDismiss,
  children,
}: {
  readonly threadId?: string | null;
  readonly onOpenThread?: (threadId: string) => void;
  readonly onDismiss: () => void;
  readonly children?: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <div
      data-testid="desktop-approval-popup"
      className="flex h-screen flex-col overflow-hidden bg-background text-foreground"
    >
      <header className="flex shrink-0 items-center justify-between gap-2 border-b border-border px-3 py-2 [-webkit-app-region:drag]">
        <span className="truncate text-xs font-medium text-muted-foreground">
          {t(($) => {
            return $.chat.approval.title;
          })}
        </span>
        <div className="flex shrink-0 items-center gap-1 [-webkit-app-region:no-drag]">
          {threadId && onOpenThread && (
            <Button
              type="button"
              variant="ghost"
              size="sm"
              className="h-7 gap-1 px-2 text-xs text-muted-foreground hover:text-foreground"
              onClick={() => {
                onOpenThread(threadId);
              }}
            >
              <ExternalLink className="size-3" aria-hidden />
              {t(($) => {
                return $.chat.approval.backToChat;
              })}
            </Button>
          )}
          <Button
            type="button"
            variant="ghost"
            size="icon"
            className="size-7 text-muted-foreground hover:text-foreground"
            aria-label={t(($) => {
              return $.actions.close;
            })}
            onClick={onDismiss}
          >
            <X className="size-3.5" aria-hidden />
          </Button>
        </div>
      </header>
      <main className="min-h-0 flex-1 space-y-3 overflow-y-auto p-3">
        {children}
      </main>
    </div>
  );
}
