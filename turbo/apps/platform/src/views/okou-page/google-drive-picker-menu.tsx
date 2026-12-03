import { connectorAccountExternalIdentity } from "@okouai/api-contracts/validators/connector-accounts";
import {
  DropdownMenuGroup,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuSeparator,
} from "@okouai/ui";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { FolderOpen, Users } from "lucide-react";
import { useTranslation } from "react-i18next";

import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import {
  drivePickerMenuItemId,
  drivePickerTarget,
  googleDrivePickerEnabled$,
  type DrivePickerAccountChoice,
} from "../../signals/okou-page/google-drive-picker.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import type { ComposerAddMenuItem } from "./composer-add-menu.tsx";
import { useConnectorAccountLabel } from "./components/settings/use-connector-account-label.ts";

function DriveAccountMenu({
  choice,
  signals,
}: {
  readonly choice: DrivePickerAccountChoice;
  readonly signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const accountLabel = useConnectorAccountLabel();
  const choose = useSet(signals.googleDrivePicker.choose$);
  const manage = useSet(signals.connector.openAccountManager$);
  const pageSignal = useGet(pageSignal$);
  return (
    <>
      <DropdownMenuGroup>
        <DropdownMenuLabel>
          {t(($) => {
            return $.chat.attachments.googleDrivePicker.accountChoice;
          })}
        </DropdownMenuLabel>
        <DropdownMenuRadioGroup value={choice.currentConnectionId ?? ""}>
          {choice.accounts.map((account) => {
            const label = accountLabel(account);
            const identity = connectorAccountExternalIdentity(account) ?? label;
            return (
              <DropdownMenuRadioItem
                key={account.connectionId}
                value={account.connectionId}
                closeOnClick
                title={identity}
                onClick={() => {
                  detach(
                    choose(account.connectionId, pageSignal),
                    Reason.DomCallback,
                  );
                }}
              >
                <span className="min-w-0 flex-1">
                  <span className="block truncate">{identity}</span>
                  {label !== identity && (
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
      </DropdownMenuGroup>
      <DropdownMenuSeparator />
      <DropdownMenuItem
        onClick={() => {
          detach(manage(drivePickerTarget, pageSignal), Reason.DomCallback);
        }}
      >
        <Users className="text-muted-foreground" aria-hidden="true" />
        {t(($) => {
          return $.connectorChatAccess.manageAccounts;
        })}
      </DropdownMenuItem>
    </>
  );
}

export function useGoogleDrivePickerMenuItem(
  signals: ComposerSignals,
): ComposerAddMenuItem | null {
  const { t } = useTranslation();
  const enabled = useLastResolved(googleDrivePickerEnabled$) ?? false;
  const choice = useGet(signals.googleDrivePicker.accountChoice$);
  const preparation = useLoadable(signals.googleDrivePicker.ready$);
  const prepare = useSet(signals.googleDrivePicker.prepare$);
  const choose = useSet(signals.googleDrivePicker.choose$);
  const pageSignal = useGet(pageSignal$);
  if (!enabled) {
    return null;
  }
  const row = {
    id: drivePickerMenuItemId,
    Icon: FolderOpen,
    label: t(($) => {
      return $.chat.attachments.googleDrivePicker.action;
    }),
  };
  const onSelect = () => {
    if (
      preparation.state === "hasError" ||
      (preparation.state === "hasData" && !preparation.data)
    ) {
      detach(prepare(pageSignal), Reason.DomCallback);
    }
    detach(choose(undefined, pageSignal), Reason.DomCallback);
  };
  return choice
    ? {
        ...row,
        submenu: <DriveAccountMenu choice={choice} signals={signals} />,
        split: {
          label: t(($) => {
            return $.chat.attachments.googleDrivePicker.switchAccount;
          }),
          onSelect,
        },
      }
    : { ...row, onSelect };
}
