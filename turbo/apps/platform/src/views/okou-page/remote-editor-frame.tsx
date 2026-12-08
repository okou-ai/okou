import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import { searchParams$ } from "../../signals/route.ts";
import type { ReactNode } from "react";
import {
  IconButton,
  DialogStep,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  Popover,
  PopoverContent,
  PopoverTrigger,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { useGet } from "ccstate-react";
import { ChevronRight, CircleHelp } from "lucide-react";
import { cn } from "@okouai/ui/lib/utils";

export interface RemoteSetupEntry {
  readonly title: ReactNode;
  readonly content: ReactNode;
  readonly aside?: ReactNode;
  readonly onClose?: () => void;
}

export function RemoteEditorFrame({
  wide = false,
  formLayout = false,
  entry,
  title,
  description,
  progress,
  actions,
  busy = false,
  onClose,
  children,
}: {
  readonly wide?: boolean;
  readonly formLayout?: boolean;
  readonly entry?: RemoteSetupEntry;
  readonly title: ReactNode;
  readonly description?: ReactNode;
  readonly progress?: ReactNode;
  readonly actions?: ReactNode;
  readonly busy?: boolean;
  readonly onClose: () => void;
  readonly children: ReactNode;
}) {
  const titleActions = entry?.aside ?? actions;
  return (
    <DialogStep
      maxWidth={wide ? "2xl" : "lg"}
      scrollable={!formLayout}
      contentClassName="flex flex-col"
      onOpenChange={(open, details) => {
        if (!open) {
          if (busy) {
            details.cancel();
          } else {
            (entry?.onClose ?? onClose)();
          }
        }
      }}
    >
      <DialogHeader className="shrink-0 gap-2.5 text-left">
        <div className="flex items-center justify-between gap-3 pr-8">
          <DialogTitle className="min-w-0 break-words">
            {entry?.title ?? title}
          </DialogTitle>
          {titleActions}
        </div>
        {!entry && progress}
        {!entry && description && (
          <DialogDescription>{description}</DialogDescription>
        )}
      </DialogHeader>
      {entry?.content}
      {children}
    </DialogStep>
  );
}

export function RemoteDisclosure({
  summary,
  children,
  defaultOpen = false,
  className,
  summaryClassName,
  bodyClassName,
}: {
  readonly summary: ReactNode;
  readonly children: ReactNode;
  readonly defaultOpen?: boolean;
  readonly className?: string;
  readonly summaryClassName?: string;
  readonly bodyClassName?: string;
}) {
  return (
    <details open={defaultOpen} className={cn("group text-sm", className)}>
      <summary
        className={cn(
          "flex w-fit cursor-default list-none items-center gap-1.5 rounded-md py-1 text-sm font-medium text-muted-foreground hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring [&::-webkit-details-marker]:hidden",
          summaryClassName,
        )}
      >
        <ChevronRight
          size={14}
          aria-hidden
          className="shrink-0 transition-transform group-open:rotate-90"
        />
        {summary}
      </summary>
      <div className={cn("mt-3 grid gap-4", bodyClassName)}>{children}</div>
    </details>
  );
}

export function RemoteUsernameHelp() {
  const { t } = useTranslation();
  return (
    <Popover>
      <PopoverTrigger
        render={
          <IconButton
            type="button"
            className="size-7 text-muted-foreground"
            aria-label={t(($) => {
              return $.remoteControlSetup.usernameHelp;
            })}
          />
        }
      >
        <CircleHelp size={16} aria-hidden />
      </PopoverTrigger>
      <PopoverContent
        aria-label={t(($) => {
          return $.remoteControlSetup.usernameHelp;
        })}
        className="grid max-w-sm gap-3 text-sm leading-6"
      >
        <ul className="grid list-disc gap-3 pl-5 marker:text-muted-foreground">
          <li>
            {t(($) => {
              return $.remoteControlSetup.usernameExplanation;
            })}
            <code className="mt-2 block rounded-lg bg-nested-fill px-3 py-2">
              {t(($) => {
                return $.remoteControlSetup.usernameCommand;
              })}
            </code>
          </li>
          <li className="text-muted-foreground">
            {t(($) => {
              return $.remoteControlSetup.usernameWindows;
            })}
          </li>
        </ul>
      </PopoverContent>
    </Popover>
  );
}

export function useRemoteNetworkEditorVisible(
  inline: boolean,
  dialog:
    | { readonly sessionKey: string | null; readonly kind: string }
    | null
    | undefined,
) {
  const sessionKey = useGet(authenticatedSessionKey$);
  const params = useGet(searchParams$);
  if (!dialog || dialog.sessionKey !== sessionKey) {
    return false;
  }
  return (
    inline ||
    params.get("scope") !== "private-network" ||
    (dialog.kind !== "edit" && dialog.kind !== "create")
  );
}
