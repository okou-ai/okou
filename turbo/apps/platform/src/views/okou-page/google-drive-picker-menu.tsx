import {
  BrandGoogleDrive,
  DropdownMenuGroup,
  DropdownMenuItem,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuSeparator,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { Plus, UserRound } from "lucide-react";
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
  const choose = useSet(signals.googleDrivePicker.choose$);
  const signal = useGet(pageSignal$);
  if (!enabled) {
    return null;
  }
  const row = {
    id: "google-drive-picker",
    Icon: BrandGoogleDrive,
    label: t(($) => {
      return $.chat.attachments.googleDrivePicker.action;
    }),
  };
  const onSelect = () => {
    detach(choose(undefined, signal), Reason.DomCallback);
  };
  const current =
    choice.accounts?.find((account) => {
      return account.connectionId === choice.selectedId;
    })?.externalEmail ??
    choice.temporaryAccounts.find((account) => {
      return account.id === choice.selectedId;
    })?.email;
  const hasAccounts =
    (choice.accounts?.length ?? 0) + choice.temporaryAccounts.length > 0;
  return {
    ...row,
    split: {
      label: t(($) => {
        return $.chat.attachments.googleDrivePicker.switchAccount;
      }),
      ...(choice.selectedId ? { onSelect } : {}),
      ...(current ? { current } : {}),
    },
    submenu: (
      <DropdownMenuGroup>
        <DropdownMenuRadioGroup value={choice.selectedId ?? ""}>
          {choice.accounts?.map((account) => {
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
                <UserRound
                  className="text-muted-foreground"
                  aria-hidden="true"
                />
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
          {choice.temporaryAccounts.map((account) => {
            return (
              <DropdownMenuRadioItem
                key={account.id}
                value={account.id}
                closeOnClick
                title={account.email}
                onClick={() => {
                  detach(choose(account.id, signal), Reason.DomCallback);
                }}
              >
                <UserRound
                  className="text-muted-foreground"
                  aria-hidden="true"
                />
                <span className="min-w-0 flex-1 truncate">{account.email}</span>
                <DropdownMenuRadioItemIndicator />
              </DropdownMenuRadioItem>
            );
          })}
        </DropdownMenuRadioGroup>
        {hasAccounts && <DropdownMenuSeparator />}
        <DropdownMenuItem
          onClick={() => {
            detach(choose(null, signal), Reason.DomCallback);
          }}
        >
          <Plus className="text-muted-foreground" aria-hidden="true" />
          {hasAccounts
            ? t(($) => {
                return $.chat.attachments.googleDrivePicker.otherAccount;
              })
            : t(($) => {
                return $.chat.attachments.googleDrivePicker.chooseAccount;
              })}
        </DropdownMenuItem>
      </DropdownMenuGroup>
    ),
  };
}
