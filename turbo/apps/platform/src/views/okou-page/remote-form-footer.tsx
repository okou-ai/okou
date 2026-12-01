import type { ReactNode } from "react";
import { Button, DialogFooter } from "@okouai/ui";
import { cn } from "@okouai/ui/lib/utils";

export function RemoteDialogFooter({
  children,
  separated = true,
}: {
  readonly children: ReactNode;
  readonly separated?: boolean;
}) {
  return (
    <DialogFooter
      className={cn(
        "flex-row flex-wrap shrink-0 items-center justify-end gap-2",
        separated && "border-t border-divider pt-4",
      )}
    >
      {children}
    </DialogFooter>
  );
}

export function RemoteFormFooter({
  separated,
  destructive,
  leading,
  onCancel,
  cancelLabel,
  cancelDisabled,
  submitLabel,
  submitDisabled,
}: {
  readonly separated: boolean;
  readonly destructive: boolean;
  readonly leading?: ReactNode;
  readonly onCancel?: () => void;
  readonly cancelLabel: ReactNode;
  readonly cancelDisabled: boolean;
  readonly submitLabel: ReactNode;
  readonly submitDisabled: boolean;
}) {
  return (
    <RemoteDialogFooter separated={separated}>
      {leading}
      {onCancel && (
        <Button
          type="button"
          variant="outline"
          disabled={cancelDisabled}
          onClick={onCancel}
        >
          {cancelLabel}
        </Button>
      )}
      <Button
        type="submit"
        variant={destructive ? "destructive" : "default"}
        disabled={submitDisabled}
      >
        {submitLabel}
      </Button>
    </RemoteDialogFooter>
  );
}
