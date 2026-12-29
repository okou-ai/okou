import type { ComputerAccessDuration } from "@okouai/api-contracts/validators/computer-access";
import { Button, DropdownMenuItem, SplitButton } from "@okouai/ui";
import { useTranslation } from "react-i18next";
import {
  allowDurationMenuLabel,
  computerDurationLabel,
} from "../../computer-access-duration.ts";

interface DurationChoice<T extends ComputerAccessDuration> {
  readonly options: readonly T[];
  /** The duration the label grants. */
  readonly value: T;
  readonly allow: (duration: T) => void;
  readonly select?: (duration: T) => void;
}

/** A selection changes the primary button. Direct grants name their action in the menu. */
export function AllowDurationItems<T extends ComputerAccessDuration>({
  options,
  value,
  allow,
  select,
}: DurationChoice<T>) {
  const { t } = useTranslation();
  return options
    .filter((option) => {
      return option !== value;
    })
    .map((option) => {
      return (
        <DropdownMenuItem
          key={option}
          onClick={() => {
            (select ?? allow)(option);
          }}
        >
          {select
            ? option === "always"
              ? t(($) => {
                  return $.authorization.permission.durationOptions.always;
                })
              : computerDurationLabel(option)
            : allowDurationMenuLabel(option)}
        </DropdownMenuItem>
      );
    });
}

/** Grants access for the duration on its label, or for another from its menu. */
export function AllowDurationButton<T extends ComputerAccessDuration>({
  options,
  value,
  allow,
  select,
  disabled,
  pending,
}: DurationChoice<T> & {
  readonly disabled: boolean;
  readonly pending: boolean;
}) {
  const { t } = useTranslation();
  // A picked duration can stop being on offer, as when a workspace lowers its
  // limit. The label then names the shortest one that still is.
  const choice = options.includes(value) ? value : options[0];
  const label = allowDurationMenuLabel(choice ?? value);
  const grant = () => {
    if (choice) {
      allow(choice);
    }
  };
  if (!choice || options.length === 1) {
    return (
      <Button
        type="button"
        className="px-3"
        disabled={disabled || !choice}
        pending={pending}
        onClick={grant}
      >
        {label}
      </Button>
    );
  }
  return (
    <SplitButton
      menuLabel={t(($) => {
        return $.chat.elicitation.more;
      })}
      menu={
        <AllowDurationItems
          options={options}
          value={choice}
          allow={allow}
          select={select}
        />
      }
      disabled={disabled}
      pending={pending}
      onClick={grant}
    >
      {label}
    </SplitButton>
  );
}
