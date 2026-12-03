import { useSet } from "ccstate-react";
import { rememberRemoteFormDraft$ } from "../../signals/remote-form-draft.ts";
import { useTranslation } from "react-i18next";
import type { ComponentProps, ReactNode } from "react";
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

export function RemoteFormBackButton({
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
    <Button
      {...props}
      type="button"
      variant="quiet"
      className={cn("mr-auto", className)}
    >
      {t(($) => {
        return $.remoteDevices.cancel;
      })}
    </Button>
  );
}

export function RemoteEditButton(props: ComponentProps<typeof Button>) {
  const { t } = useTranslation();
  return (
    <Button {...props} type="button" variant="outline">
      {t(($) => {
        return $.connectors.actions.edit;
      })}
    </Button>
  );
}

export function RemoteFormFooter({
  separated,
  destructive,
  leading,
  onBack,
  onCancel,
  cancelLabel,
  cancelDisabled,
  submitLabel,
  submitDisabled,
}: {
  readonly separated: boolean;
  readonly destructive: boolean;
  readonly leading?: ReactNode;
  readonly onBack?: () => void;
  readonly onCancel?: () => void;
  readonly cancelLabel: ReactNode;
  readonly cancelDisabled: boolean;
  readonly submitLabel: ReactNode;
  readonly submitDisabled: boolean;
}) {
  return (
    <RemoteDialogFooter separated={separated}>
      {leading}
      {onBack && (
        <RemoteFormBackButton onClick={onBack} disabled={cancelDisabled} />
      )}
      {!onBack && onCancel && (
        <Button
          type="button"
          variant="quiet"
          className="mr-auto"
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
