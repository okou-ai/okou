import type { UserPermissionGrantExpiresIn } from "@okouai/api-contracts/validators/user-permission-grants";
import type { ComputerAccessDuration } from "@okouai/api-contracts/validators/computer-access";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { USER_PERMISSION_GRANT_EXPIRES_IN_OPTIONS } from "../../signals/permission-allow/permission-grant-expiration.ts";
import { computerDurationLabel } from "../computer-access-duration.ts";

type Props<T extends ComputerAccessDuration> = {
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
    <Select
      items={items}
      value={options.includes(value) ? value : null}
      disabled={disabled}
      onValueChange={(next, details) => {
        const selected = options.find((option) => {
          return option === next;
        });
        if (!selected) {
          details.cancel();
          return;
        }
        onValueChange(selected);
      }}
    >
      <SelectTrigger
        aria-label={ariaLabel}
        className="h-8 w-[116px] rounded-lg text-xs"
      >
        <SelectValue
          placeholder={t(($) => {
            return $.authorization.permission.duration;
          })}
        />
      </SelectTrigger>
      <SelectContent>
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
