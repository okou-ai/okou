import { ChevronLeft, ChevronRight } from "lucide-react";
import { DialogFooter } from "@okouai/ui/components/ui/dialog";
import { IconButton } from "@okouai/ui/components/ui/icon-button";
import { cn } from "@okouai/ui/lib/utils";

const ARROW_CLASS_NAME =
  "size-8 shrink-0 rounded-full border border-border bg-background p-0 shadow-sm hover:bg-state-hover-overlay";

export function CarouselNavigation({
  items,
  index,
  onSelect,
  label,
  previousLabel,
  nextLabel,
}: {
  readonly items: readonly { readonly id: string; readonly label: string }[];
  readonly index: number;
  readonly onSelect: (index: number) => void;
  readonly label: string;
  readonly previousLabel: string;
  readonly nextLabel: string;
}) {
  if (items.length < 2) {
    return null;
  }
  return (
    <DialogFooter
      role="group"
      aria-label={label}
      className="shrink-0 flex-row items-center justify-between gap-2 pt-[13px] sm:justify-between"
    >
      <IconButton
        aria-label={previousLabel}
        className={ARROW_CLASS_NAME}
        onClick={() => {
          onSelect((index + items.length - 1) % items.length);
        }}
      >
        <ChevronLeft size={16} aria-hidden="true" />
      </IconButton>
      <div className="flex min-w-0 flex-wrap items-center justify-center gap-0.5">
        {items.map((item, itemIndex) => {
          return (
            <IconButton
              key={item.id}
              aria-label={item.label}
              aria-current={itemIndex === index ? "step" : undefined}
              className="size-6 shrink-0 rounded-full"
              onClick={() => {
                onSelect(itemIndex);
              }}
            >
              <span
                aria-hidden="true"
                className={cn(
                  "h-1.5 rounded-full",
                  itemIndex === index ? "w-4 bg-primary" : "w-1.5 bg-gray-300",
                )}
              />
            </IconButton>
          );
        })}
      </div>
      <IconButton
        aria-label={nextLabel}
        className={ARROW_CLASS_NAME}
        onClick={() => {
          onSelect((index + 1) % items.length);
        }}
      >
        <ChevronRight size={16} aria-hidden="true" />
      </IconButton>
    </DialogFooter>
  );
}
