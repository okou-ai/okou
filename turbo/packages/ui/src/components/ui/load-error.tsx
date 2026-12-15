import { cn } from "../../lib/utils";

interface LoadErrorProps {
  /** One sentence about what the reader is missing: "Couldn't load artifacts." */
  readonly message: string;
  readonly className?: string;
}

/**
 * A read failed inside a row, a form field, a menu or a card line. No
 * container of its own: it takes the place of the content it stands for.
 *
 * A failed read is not an alarm, so it is announced politely (`status`) and
 * drawn in the muted ink; red is kept for actions the reader started.
 */
export function LoadErrorRow({ message, className }: LoadErrorProps) {
  return (
    <div
      role="status"
      className={cn(
        "flex min-h-8 flex-wrap items-center justify-between gap-x-3 gap-y-2 text-sm text-muted-foreground",
        className,
      )}
    >
      <p className="min-w-0">{message}</p>
    </div>
  );
}
