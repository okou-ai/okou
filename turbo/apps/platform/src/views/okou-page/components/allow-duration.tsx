import type { ComputerAccessDuration } from "@okouai/api-contracts/validators/computer-access";
import { Button, DropdownMenuItem, SplitButton } from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { allowDurationMenuLabel } from "../../computer-access-duration.ts";

interface DurationChoice<T extends ComputerAccessDuration> {
  readonly options: readonly T[];
  /** The duration the label grants. */
  readonly value: T;
  readonly allow: (duration: T) => void;
}

/** The other durations on offer. Picking one grants it. */
export function AllowDurationItems<T extends ComputerAccessDuration>({
  options,
  value,
  allow,
}: DurationChoice<T>) {
  return options
    .filter((option) => {
      return option !== value;
    })
    .map((option) => {
      return (
        <DropdownMenuItem
          key={option}
          onClick={() => {
            allow(option);
          }}
        >
          {allowDurationMenuLabel(option)}
        </DropdownMenuItem>
      );
    });
}

/** Grants access for the duration on its label, or for another from its menu. */
export function AllowDurationButton<T extends ComputerAccessDuration>({
  options,
  value,
  allow,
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
        <AllowDurationItems options={options} value={choice} allow={allow} />
      }
      disabled={disabled}
      pending={pending}
      onClick={grant}
    >
      {label}
    </SplitButton>
  );
}
