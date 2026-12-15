import { useTranslation } from "react-i18next";
import type { ComponentProps, ReactNode } from "react";
import { Button, DialogFooter } from "@okouai/ui";

export function RemoteDialogFooter({
  children,
}: {
  readonly children: ReactNode;
}) {
  return (
    <DialogFooter className="flex-row flex-wrap shrink-0 items-center justify-end gap-2">
      {children}
    </DialogFooter>
  );
}

export function RemoteBackButton(props: ComponentProps<typeof Button>) {
  const { t } = useTranslation();
  return (
    <Button {...props} type="button" variant="quiet" className="mr-auto">
      {t(($) => {
        return $.remoteControlSetup.back;
      })}
    </Button>
  );
}

export function RemoteCancelButton(props: ComponentProps<typeof Button>) {
  const { t } = useTranslation();
  return (
    <Button {...props} type="button" variant="quiet">
      {t(($) => {
        return $.remoteDevices.cancel;
      })}
    </Button>
  );
}
