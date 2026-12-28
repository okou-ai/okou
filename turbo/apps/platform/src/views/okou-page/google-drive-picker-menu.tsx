import {
  BrandGoogleDrive,
  DropdownMenuGroup,
  DropdownMenuItem,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuSeparator,
} from "@okouai/ui";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { Plus, UserRound } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { detach, isAbortError, Reason } from "../../signals/utils.ts";
import type { ComposerAddMenuItem } from "./composer-add-menu.tsx";
import { useConnectorAccountLabel } from "./components/settings/use-connector-account-label.ts";

export function useGoogleDrivePickerMenuItem(signals: ComposerSignals) {
  const { t } = useTranslation();
  const accountLabel = useConnectorAccountLabel();
  const choice = useLastResolved(signals.googleDrivePicker.accountChoice$) ?? {
    accounts: null,
    temporaryAccounts: [],
    selectedId: undefined,
  };
  const chooseFiles = useSet(signals.googleDrivePicker.choose$);
  const selection = useLoadable(signals.googleDrivePicker.selection$);
  const signal = useViewSignal();
  const rootSignal = useGet(rootSignal$);
  // Only files accepted by the picker outlive this composer.
  const choose = (id: string | null) => {
    return () => {
      detach(chooseFiles(id, rootSignal, signal), Reason.DomCallback);
    };
  };
  const row = {
    id: "google-drive-picker",
    Icon: BrandGoogleDrive,
    label: t(($) => {
      return $.chat.attachments.googleDrivePicker.action;
    }),
  };
  // Keep the action bound to the account shown while a refresh is pending.
  const selectedId = choice.selectedId;
  const current =
    choice.accounts?.find((account) => {
      return account.connectionId === choice.selectedId;
    })?.externalEmail ??
    choice.temporaryAccounts.find((account) => {
      return account.id === choice.selectedId;
    })?.email;
  const hasAccounts =
    (choice.accounts?.length ?? 0) + choice.temporaryAccounts.length > 0;
  const item: ComposerAddMenuItem = {
    ...row,
    split: {
      label: t(($) => {
        return $.chat.attachments.googleDrivePicker.switchAccount;
      }),
      ...(selectedId ? { onSelect: choose(selectedId) } : {}),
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
                onClick={choose(account.connectionId)}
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
                onClick={choose(account.id)}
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
        <DropdownMenuItem onClick={choose(null)}>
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
  return {
    item,
    error:
      selection.state === "hasError" && !isAbortError(selection.error)
        ? t(($) => {
            return $.chat.attachments.googleDrivePicker.authorizationError;
          })
        : null,
  };
}
