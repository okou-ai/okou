import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import { searchParams$ } from "../../signals/route.ts";
import type { ReactNode } from "react";
import {
  DialogStep,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui";
import { useGet } from "ccstate-react";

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
