import type { UserPermissionGrantExpiresIn } from "@okouai/api-contracts/validators/user-permission-grants";
import type { ComputerAccessDuration } from "@okouai/api-contracts/validators/computer-access";
import {
  cn,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { USER_PERMISSION_GRANT_EXPIRES_IN_OPTIONS } from "../../signals/permission-allow/permission-grant-expiration.ts";
import { computerDurationLabel } from "../computer-access-duration.ts";

type Props<T extends string> = {
  value: T;
  onValueChange: (value: T) => void;
  disabled?: boolean;
  ariaLabel: string;
};

export function PermissionGrantDurationSelect(
  props: Props<UserPermissionGrantExpiresIn>,
) {
  return (
    <GrantDurationSelect
      {...props}
      options={USER_PERMISSION_GRANT_EXPIRES_IN_OPTIONS}
    />
  );
}

export function GrantDurationSelect<T extends ComputerAccessDuration>({
  options,
  value,
  onValueChange,
  disabled,
  ariaLabel,
}: Props<T> & { options: readonly T[] }) {
  const { t } = useTranslation();
  const items = options.map((option) => {
    return {
      value: option,
      label:
        option === "always"
          ? t(($) => {
              return $.authorization.permission.durationOptions.always;
            })
          : computerDurationLabel(option),
    };
  });
  if (items.length === 1 && items[0]?.value === value) {
    return <span aria-label={ariaLabel}>{items[0].label}</span>;
  }
  return (
    <PermissionSelect
      items={items}
      value={value}
      onValueChange={onValueChange}
      disabled={disabled}
      ariaLabel={ariaLabel}
      placeholder={t(($) => {
        return $.authorization.permission.duration;
      })}
    />
  );
}

// Durations and provider scopes use the same control. Only values offered
// by the current request can be selected.
export function PermissionSelect<T extends string>({
  items,
  value,
  disabled,
  onValueChange,
  ariaLabel,
  placeholder,
  valueLabel,
  wide,
}: Props<T> & {
  readonly items: { readonly value: T; readonly label: string }[];
  readonly placeholder?: string;
  readonly valueLabel?: string;
  readonly wide?: boolean;
}) {
  const current = items.find((item) => {
    return item.value === value;
  });
  return (
    <Select
      items={items}
      value={current?.value ?? null}
      disabled={disabled}
      onValueChange={(next, details) => {
        const selected = items.find((item) => {
          return item.value === next;
        });
        if (!selected) {
          details.cancel();
          return;
        }
        onValueChange(selected.value);
      }}
    >
      <SelectTrigger
        aria-label={ariaLabel}
        aria-description={current?.label}
        className={cn(
          "h-8 w-[116px] min-w-0 rounded-lg text-xs hover:bg-state-hover",
          wide
            ? "h-9 w-52 gap-1 px-2 py-0"
            : "@max-xs:w-24 @max-xs:gap-1 @max-xs:px-2",
        )}
      >
        <SelectValue
          placeholder={placeholder}
          className={wide ? "line-clamp-2 leading-4 wrap-anywhere" : undefined}
        >
          {valueLabel}
        </SelectValue>
      </SelectTrigger>
      <SelectContent className="max-w-(--available-width) wrap-anywhere">
        {items.map((item) => {
          return (
            <SelectItem key={item.value} value={item.value}>
              {item.label}
            </SelectItem>
          );
        })}
      </SelectContent>
    </Select>
  );
}
