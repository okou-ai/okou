import {
  DropdownMenuGroup,
  DropdownMenuItem,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
} from "@okouai/ui";
import {
  useGet,
  useLastResolved,
  useLoadableState,
  useSet,
} from "ccstate-react";
import { FolderOpen } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { googleDrivePickerEnabled$ } from "../../signals/okou-page/google-drive-picker.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import type { ComposerAddMenuItem } from "./composer-add-menu.tsx";
import { useConnectorAccountLabel } from "./components/settings/use-connector-account-label.ts";

export function useGoogleDrivePickerMenuItem(
  signals: ComposerSignals,
): ComposerAddMenuItem | null {
  const { t } = useTranslation();
  const accountLabel = useConnectorAccountLabel();
  const enabled = useLastResolved(googleDrivePickerEnabled$) ?? false;
  const choice = useGet(signals.googleDrivePicker.accountChoice$);
  const preparation = useLoadableState(signals.googleDrivePicker.ready$);
  const prepare = useSet(signals.googleDrivePicker.prepare$);
  const choose = useSet(signals.googleDrivePicker.choose$);
  const signal = useGet(pageSignal$);
  if (!enabled) {
    return null;
  }
  const row = {
    id: "google-drive-picker",
    Icon: FolderOpen,
    disabled: preparation === "loading",
    label: t(($) => {
      return $.chat.attachments.googleDrivePicker.action;
    }),
  };
  const onSelect = () => {
    if (preparation === "hasError") {
      detach(prepare(signal), Reason.DomCallback);
    }
    detach(choose(undefined, signal), Reason.DomCallback);
  };
  if (!choice) {
    return { ...row, onSelect };
  }
  return {
    ...row,
    split: {
      label: t(($) => {
        return $.chat.attachments.googleDrivePicker.switchAccount;
      }),
      ...(choice.selectedConnectionId ? { onSelect } : {}),
    },
    submenu: (
      <DropdownMenuGroup>
        <DropdownMenuRadioGroup value={choice.selectedConnectionId ?? ""}>
          {choice.accounts.map((account) => {
            const label = accountLabel(account);
            return (
              <DropdownMenuRadioItem
                key={account.connectionId}
                value={account.connectionId}
                closeOnClick
                title={account.externalEmail}
                onClick={() => {
                  detach(
                    choose(account.connectionId, signal),
                    Reason.DomCallback,
                  );
                }}
              >
                <span className="min-w-0 flex-1">
                  <span className="block truncate">
                    {account.externalEmail}
                  </span>
                  {label !== account.externalEmail && (
                    <span className="block truncate text-xs text-muted-foreground">
                      {label}
                    </span>
                  )}
                </span>
                <DropdownMenuRadioItemIndicator />
              </DropdownMenuRadioItem>
            );
          })}
        </DropdownMenuRadioGroup>
        <DropdownMenuItem
          onClick={() => {
            detach(choose(null, signal), Reason.DomCallback);
          }}
        >
          {t(($) => {
            return $.chat.attachments.googleDrivePicker.otherAccount;
          })}
        </DropdownMenuItem>
      </DropdownMenuGroup>
    ),
  };
}
