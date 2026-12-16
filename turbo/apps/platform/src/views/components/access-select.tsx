import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui";
import { Loader2, type LucideIcon } from "lucide-react";
export interface AccessOption<T extends string> {
  readonly value: T;
  readonly label: string;
  readonly description: string;
  readonly Icon?: LucideIcon;
}

export function AccessSelect<T extends string>({
  value,
  options,
  ariaLabel,
  triggerClassName,
  disabled,
  saving = false,
  onChange,
}: {
  readonly value: T;
  readonly options: readonly AccessOption<T>[];
  readonly ariaLabel: string;
  readonly triggerClassName: string;
  readonly disabled: boolean;
  readonly saving?: boolean;
  readonly onChange: (value: T) => void;
}) {
  const items = options.map(({ value: itemValue, label }) => {
    return { value: itemValue, label };
  });
  const current = options.find((option) => {
    return option.value === value;
  });
  const CurrentIcon = current?.Icon;

  return (
    <Select<T>
      items={items}
      disabled={disabled}
      value={value}
      onValueChange={(next) => {
        if (next) {
          onChange(next);
        }
      }}
    >
      <SelectTrigger
        aria-label={ariaLabel}
        aria-description={current?.description}
        aria-busy={saving || undefined}
        className={triggerClassName}
      >
        {saving ? (
          <Loader2
            size={16}
            aria-hidden="true"
            className="shrink-0 animate-spin text-muted-foreground"
          />
        ) : (
          CurrentIcon && (
            <CurrentIcon
              size={16}
              aria-hidden="true"
              className="shrink-0 text-muted-foreground"
            />
          )
        )}
        <SelectValue />
      </SelectTrigger>
      <SelectContent align="end" className="min-w-60">
        {options.map(({ value: itemValue, Icon, label, description }) => {
          const text = (
            <span className="min-w-0 flex-1">
              <span className="block text-sm leading-5">{label}</span>
              <span className="block text-xs leading-4 text-muted-foreground">
                {description}
              </span>
            </span>
          );
          return (
            <SelectItem
              key={itemValue}
              value={itemValue}
              label={label}
              aria-label={label}
              aria-description={description}
              className="items-start"
            >
              {Icon ? (
                <span className="flex items-start gap-2">
                  <Icon
                    size={16}
                    aria-hidden="true"
                    className="mt-0.5 shrink-0 text-muted-foreground"
                  />
                  {text}
                </span>
              ) : (
                text
              )}
            </SelectItem>
          );
        })}
      </SelectContent>
    </Select>
  );
}
