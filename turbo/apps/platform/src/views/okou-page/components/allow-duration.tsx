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
  variant = "neutral",
}: DurationChoice<T> & {
  readonly disabled: boolean;
  readonly pending: boolean;
  readonly variant?: "default" | "neutral";
}) {
  const { t } = useTranslation();
  const label = allowDurationMenuLabel(value);
  const grant = () => {
    allow(value);
  };
  if (
    !options.some((option) => {
      return option !== value;
    })
  ) {
    return (
      <Button
        type="button"
        variant={variant}
        className="px-3"
        disabled={disabled || !options.includes(value)}
        pending={pending}
        onClick={grant}
      >
        {label}
      </Button>
    );
  }
  return (
    <SplitButton
      variant={variant}
      menuLabel={t(($) => {
        return $.chat.elicitation.more;
      })}
      menu={
        <AllowDurationItems options={options} value={value} allow={allow} />
      }
      disabled={disabled}
      pending={pending}
      onClick={grant}
    >
      {label}
    </SplitButton>
  );
}
