import type { Command } from "ccstate";
import type { ConnectorAccountPolicyChoice } from "@okouai/api-contracts/contracts/chat-connector-access";
import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import { useGet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ChevronDown } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
  Select,
  SelectContent,
  SelectItem,
  SelectSeparator,
  SelectTrigger,
} from "@okouai/ui";

import { durationUnitFormats$ } from "../../../../signals/locale-formatters.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { now } from "../../../../lib/time.ts";
import { permissionGrantExpiryText } from "../../../../signals/permission-allow/permission-grant-expiration.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { useConnectorAccountLabel } from "./use-connector-account-label.ts";

interface AccountPolicyControlProps {
  readonly account: ConnectorAccountConnection;
  readonly policy:
    | { readonly enabled: boolean; readonly expiresAt: string | null }
    | undefined;
  readonly updatePolicy$: Command<
    Promise<void>,
    [string, ConnectorAccountPolicyChoice, AbortSignal]
  >;
}

export function AccountPolicyControl({
  account,
  policy,
  updatePolicy$,
}: AccountPolicyControlProps) {
  const { t } = useTranslation();
  const [saving, update] = useLoadableSet(updatePolicy$);
  const signal = useGet(pageSignal$);
  const label = useConnectorAccountLabel()(account);
  if (!policy) {
    return null;
  }
  const accessLabel = t(
    ($) => {
      return $.connectorChatAccess.accountAccess;
    },
    {
      account: label,
    },
  );
  return (
    <AccessPolicyDropdown
      policy={policy}
      accessLabel={accessLabel}
      pending={saving.state === "loading"}
      error={
        saving.state === "hasError"
          ? t(($) => {
              return $.authorization.permission.errors.updateFailed;
            })
          : undefined
      }
      onChange={(choice) => {
        detach(update(account.id, choice, signal), Reason.DomCallback);
      }}
    />
  );
}

export function useAccessPolicyOptions(): readonly (readonly [
  ConnectorAccountPolicyChoice,
  string,
])[] {
  const { t } = useTranslation();
  return [
    [
      "allow-always",
      t(($) => {
        return $.connectors.permissions.allowDuration.always;
      }),
    ],
    [
      "allow-1h",
      t(($) => {
        return $.connectors.permissions.allowDuration.oneHour;
      }),
    ],
    [
      "allow-24h",
      t(($) => {
        return $.connectors.permissions.allowDuration.twentyFourHours;
      }),
    ],
    [
      "allow-7d",
      t(($) => {
        return $.connectors.permissions.allowDuration.sevenDays;
      }),
    ],
  ];
}

function FullWidthAccessSelect({
  ariaLabel,
  status,
  visibleDuration,
  selectedValue,
  options,
  deny,
  pending,
  onChange,
}: {
  readonly ariaLabel: string;
  readonly status: string;
  readonly visibleDuration: string | null;
  readonly selectedValue: ConnectorAccountPolicyChoice | null;
  readonly options: readonly (readonly [
    ConnectorAccountPolicyChoice,
    string,
  ])[];
  readonly deny: string;
  readonly pending: boolean;
  readonly onChange: (choice: ConnectorAccountPolicyChoice) => void;
}) {
  const items = [
    ...options.map(([value, label]) => {
      return { value, label };
    }),
    { value: "deny" as const, label: deny },
  ];
  return (
    <Select
      items={items}
      value={selectedValue}
      disabled={pending}
      onValueChange={(value) => {
        if (value) {
          onChange(value);
        }
      }}
    >
      <SelectTrigger aria-label={ariaLabel}>
        <span className="flex min-w-0 flex-1 items-center gap-2 text-left">
          <span className="truncate">{status}</span>
          {visibleDuration && (
            <span className="min-w-0 truncate text-xs tabular-nums text-muted-foreground">
              {visibleDuration}
            </span>
          )}
        </span>
      </SelectTrigger>
      <SelectContent align="start" className="w-(--anchor-width)">
        {options.map(([value, text]) => {
          return (
            <SelectItem key={value} value={value}>
              {text}
            </SelectItem>
          );
        })}
        <SelectSeparator />
        <SelectItem value="deny">{deny}</SelectItem>
      </SelectContent>
    </Select>
  );
}

export function AccessPolicyDropdown({
  policy,
  accessLabel,
  pending,
  error,
  fullWidth = false,
  formatExpiry,
  onChange,
}: {
  readonly policy: NonNullable<AccountPolicyControlProps["policy"]>;
  readonly accessLabel: string;
  readonly pending: boolean;
  readonly error?: string;
  readonly fullWidth?: boolean;
  readonly formatExpiry?: (expiresAt: string, nowMs: number) => string | null;
  readonly onChange: (choice: ConnectorAccountPolicyChoice) => void;
}) {
  const { t } = useTranslation();
  const durationUnits = useGet(durationUnitFormats$);
  const options = useAccessPolicyOptions();
  const allow = t(($) => {
    return $.connectors.permissions.actions.allow;
  });
  const deny = t(($) => {
    return $.connectors.permissions.actions.deny;
  });
  const status = policy.enabled ? allow : deny;
  const nowMs = now();
  const duration = policy.expiresAt
    ? formatExpiry
      ? formatExpiry(policy.expiresAt, nowMs)
      : permissionGrantExpiryText(policy.expiresAt, nowMs)
    : policy.enabled
      ? t(($) => {
          return $.connectors.permissions.always;
        })
      : null;
  const visibleDuration = policy.expiresAt
    ? formatExpiry
      ? formatExpiry(policy.expiresAt, nowMs)
      : permissionGrantExpiryText(policy.expiresAt, nowMs, durationUnits)
    : duration;
  const ariaLabel = [accessLabel, status, duration].filter(Boolean).join(", ");
  const selectedValue: ConnectorAccountPolicyChoice | null = !policy.enabled
    ? "deny"
    : policy.expiresAt
      ? null
      : "allow-always";
  return (
    <div
      className={
        fullWidth
          ? "flex min-w-0 w-full flex-col items-stretch gap-1"
          : "flex min-w-0 flex-col items-end gap-1"
      }
    >
      {fullWidth ? (
        <FullWidthAccessSelect
          ariaLabel={ariaLabel}
          status={status}
          visibleDuration={visibleDuration}
          selectedValue={selectedValue}
          options={options}
          deny={deny}
          pending={pending}
          onChange={onChange}
        />
      ) : (
        <DropdownMenu>
          <DropdownMenuTrigger
            aria-label={ariaLabel}
            disabled={pending}
            render={
              <Button
                type="button"
                size="xs"
                variant="neutral"
                className="max-w-full"
                pending={pending}
              />
            }
          >
            <span className="flex min-w-0 items-center gap-2">
              <span>{status}</span>
              {visibleDuration && (
                <span className="min-w-0 max-w-44 truncate text-xs tabular-nums text-muted-foreground">
                  {visibleDuration}
                </span>
              )}
            </span>
            <ChevronDown size={14} aria-hidden />
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end">
            {options.map(([value, text]) => {
              return (
                <DropdownMenuItem
                  key={value}
                  onClick={() => {
                    onChange(value);
                  }}
                >
                  {text}
                </DropdownMenuItem>
              );
            })}
            <DropdownMenuSeparator />
            <DropdownMenuItem
              onClick={() => {
                onChange("deny");
              }}
            >
              {deny}
            </DropdownMenuItem>
          </DropdownMenuContent>
        </DropdownMenu>
      )}
      {error && (
        <span role="alert" className="text-xs text-destructive">
          {error}
        </span>
      )}
    </div>
  );
}
