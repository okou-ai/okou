import { Radio, RadioGroup } from "@okouai/ui";

export interface RemoteRadioOption<Value extends string> {
  readonly value: Value;
  readonly label: string;
  readonly disabled?: boolean;
}

/**
 * A short set of mutually exclusive form values, such as a login method. Form
 * values use radios: a SegmentControl reads as switching views, not as a value
 * the form will submit. Each radio carries its label as its accessible name,
 * because the visible text sits beside the control rather than inside it.
 */
export function RemoteRadioOptions<Value extends string>({
  options,
  value,
  onValueChange,
  disabled,
  ariaLabel,
  ariaLabelledBy,
}: {
  readonly options: readonly RemoteRadioOption<Value>[];
  readonly value: Value;
  readonly onValueChange: (value: Value) => void;
  readonly disabled?: boolean;
  readonly ariaLabel?: string;
  readonly ariaLabelledBy?: string;
}) {
  return (
    <RadioGroup
      aria-label={ariaLabel}
      aria-labelledby={ariaLabelledBy}
      value={value}
      disabled={disabled}
      onValueChange={(next) => {
        const option = options.find((item) => {
          return item.value === next;
        });
        if (option) {
          onValueChange(option.value);
        }
      }}
      className="flex flex-wrap items-center gap-x-6 gap-y-2"
    >
      {options.map((option) => {
        return (
          <label
            key={option.value}
            className="flex cursor-default items-center gap-2 text-sm has-data-disabled:text-muted-foreground"
          >
            <Radio
              value={option.value}
              disabled={option.disabled}
              aria-label={option.label}
            />
            <span>{option.label}</span>
          </label>
        );
      })}
    </RadioGroup>
  );
}
