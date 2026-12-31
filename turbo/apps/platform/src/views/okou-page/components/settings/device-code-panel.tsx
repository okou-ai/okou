import { CopyButton } from "@okouai/ui/components/ui/copy-button";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";

export function DeviceCodePanel({
  userCode,
  children,
}: {
  readonly userCode: string;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-col gap-3">
      <p className="text-sm text-muted-foreground mac-window:select-text">
        {t(($) => {
          return $.connectors.connectDialog.device.description;
        })}
      </p>
      <div className="rounded-lg border border-border bg-muted/30 p-3">
        <div className="flex items-start justify-between gap-3">
          <div className="min-w-0">
            <p className="text-xs text-muted-foreground">
              {t(($) => {
                return $.connectors.connectDialog.device.verificationCode;
              })}
            </p>
            <p
              className="mt-1 break-all font-mono text-2xl font-semibold tracking-normal mac-window:select-all"
              data-testid="connector-oauth-device-code"
            >
              {userCode}
            </p>
          </div>
          <CopyButton
            type="button"
            text={userCode}
            className="-m-1 p-1.5 hover:bg-state-hover"
          />
        </div>
      </div>
      {children}
      <p className="text-xs text-muted-foreground" role="status">
        {t(($) => {
          return $.connectors.connectDialog.device.waiting;
        })}
      </p>
    </div>
  );
}
