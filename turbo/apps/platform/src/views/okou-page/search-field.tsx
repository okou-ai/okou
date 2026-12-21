import { IconButton, Input, cn } from "@okouai/ui";
import { Search, X } from "lucide-react";
import { useTranslation } from "react-i18next";

/**
 * The product's search field: the shared `Input` led by a search glyph, with
 * a clear button once it holds a query. Clearing returns focus to the field so
 * the next query can be typed straight away.
 */
export function SearchField({
  id,
  label,
  value,
  onChange,
  className,
}: {
  readonly id?: string;
  readonly label: string;
  readonly value: string;
  readonly onChange: (value: string) => void;
  readonly className?: string;
}) {
  const { t } = useTranslation();
  return (
    <div className={cn("relative min-w-0", className)}>
      <Search
        size={15}
        className="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 text-muted-foreground/60"
        aria-hidden
      />
      <Input
        id={id}
        type="text"
        aria-label={label}
        placeholder={label}
        value={value}
        onChange={(event) => {
          onChange(event.target.value);
        }}
        className="pl-9 pr-9"
      />
      {value && (
        <IconButton
          type="button"
          aria-label={t(($) => {
            return $.artifacts.library.clearSearch;
          })}
          className="absolute right-1 top-1/2 size-7 -translate-y-1/2 text-muted-foreground"
          onClick={(event) => {
            event.currentTarget.parentElement?.querySelector("input")?.focus();
            onChange("");
          }}
        >
          <X size={14} aria-hidden />
        </IconButton>
      )}
    </div>
  );
}
