import { Button, Input, cn } from "@okouai/ui";
import { Loader2, Search, X } from "lucide-react";
import type { ComponentProps } from "react";
import { useTranslation } from "react-i18next";

export function SearchFieldIcon({
  loading = false,
}: {
  readonly loading?: boolean;
}) {
  const Icon = loading ? Loader2 : Search;
  return (
    <Icon
      size={16}
      className={cn(
        "pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 text-muted-foreground",
        loading && "animate-spin",
      )}
      aria-hidden
    />
  );
}

/**
 * The product's search field: the shared `Input` led by a search glyph, with
 * a clear button once it holds a query. Clearing returns focus to the field so
 * the next query can be typed straight away.
 */
export function SearchField({
  id,
  label,
  placeholder = label,
  clearLabel,
  type = "text",
  loading = false,
  showTooltip = false,
  value,
  onChange,
  inputProps,
  className,
}: {
  readonly id?: string;
  readonly label: string;
  readonly placeholder?: string;
  readonly clearLabel?: string;
  readonly type?: "text" | "search";
  readonly loading?: boolean;
  readonly showTooltip?: boolean;
  readonly value: string;
  readonly onChange: (value: string) => void;
  readonly inputProps?: Pick<
    ComponentProps<"input">,
    "aria-keyshortcuts" | "autoComplete" | "className" | "onKeyDown"
  >;
  readonly className?: string;
}) {
  const { t } = useTranslation();
  return (
    <div className={cn("relative min-w-0", className)}>
      <SearchFieldIcon loading={loading} />
      <Input
        {...inputProps}
        id={id}
        type={type}
        aria-label={label}
        placeholder={placeholder}
        value={value}
        onChange={(event) => {
          onChange(event.target.value);
        }}
        className={cn(
          "pl-9 pr-9 pointer-coarse:h-11 pointer-coarse:pr-12",
          inputProps?.className,
        )}
      />
      {value && (
        <Button
          type="button"
          variant="quiet"
          size="icon-xs"
          showTooltip={showTooltip}
          aria-label={
            clearLabel ??
            t(($) => {
              return $.artifacts.library.clearSearch;
            })
          }
          className="absolute right-1 top-1/2 -translate-y-1/2 pointer-coarse:right-0 pointer-coarse:size-11 pointer-coarse:before:inset-0"
          onClick={(event) => {
            event.currentTarget.parentElement?.querySelector("input")?.focus();
            onChange("");
          }}
        >
          <X aria-hidden />
        </Button>
      )}
    </div>
  );
}
