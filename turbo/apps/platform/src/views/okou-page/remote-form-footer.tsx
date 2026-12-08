import { useSet } from "ccstate-react";
import { rememberRemoteFormDraft$ } from "../../signals/remote-form-draft.ts";
import { useTranslation } from "react-i18next";
import type { ComponentProps, ReactNode } from "react";
import { Button, DialogFooter } from "@okouai/ui";
import { cn } from "@okouai/ui/lib/utils";

export function RemoteDialogFooter({
  children,
  bordered = false,
}: {
  readonly children: ReactNode;
  readonly bordered?: boolean;
}) {
  return (
    <DialogFooter
      className={cn(
        "flex-row flex-wrap shrink-0 items-center justify-end gap-2",
        bordered && "border-t border-divider pt-4",
      )}
    >
      {children}
    </DialogFooter>
  );
}

export function RemoteBackButton({
  className,
  ...props
}: ComponentProps<typeof Button>) {
  const { t } = useTranslation();
  return (
    <Button
      {...props}
      type="button"
      variant="quiet"
      className={cn("mr-auto", className)}
    >
      {t(($) => {
        return $.remoteControlSetup.back;
      })}
    </Button>
  );
}

function RemoteFormBackButton({
  onClick,
  disabled,
}: {
  readonly onClick: () => void;
  readonly disabled: boolean;
}) {
  const remember = useSet(rememberRemoteFormDraft$);
  return (
    <RemoteBackButton
      disabled={disabled}
      onClick={(event) => {
        const form = event.currentTarget.closest("form");
        if (form) {
          remember(form);
        }
        onClick();
      }}
    />
  );
}

export function RemoteCancelButton({
  className,
  ...props
}: ComponentProps<typeof Button>) {
  const { t } = useTranslation();
  return (
    <Button {...props} type="button" variant="quiet" className={cn(className)}>
      {t(($) => {
        return $.remoteDevices.cancel;
      })}
    </Button>
  );
}

export function RemoteEditButton({
  variant = "default",
  ...props
}: ComponentProps<typeof Button>) {
  const { t } = useTranslation();
  return (
    <Button {...props} type="button" variant={variant}>
      {t(($) => {
        return $.connectors.actions.edit;
      })}
    </Button>
  );
}

export function RemoteFormFooter({
  destructive,
  leading,
  onBack,
  onCancel,
  rememberDraftOnCancel = false,
  cancelLabel,
  cancelDisabled,
  submitLabel,
  submitDisabled,
}: {
  readonly destructive: boolean;
  readonly leading?: ReactNode;
  readonly onBack?: () => void;
  readonly onCancel?: () => void;
  readonly rememberDraftOnCancel?: boolean;
  readonly cancelLabel: ReactNode;
  readonly cancelDisabled: boolean;
  readonly submitLabel: ReactNode;
  readonly submitDisabled: boolean;
}) {
  const remember = useSet(rememberRemoteFormDraft$);
  return (
    <RemoteDialogFooter bordered>
      {leading}
      {onBack && (
        <RemoteFormBackButton onClick={onBack} disabled={cancelDisabled} />
      )}
      {!onBack && onCancel && (
        <Button
          type="button"
          variant="quiet"
          disabled={cancelDisabled}
          onClick={(event) => {
            if (rememberDraftOnCancel) {
              const form = event.currentTarget.closest("form");
              if (form) {
                remember(form);
              }
            }
            onCancel();
          }}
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
