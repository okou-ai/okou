import { Button, type ButtonProps } from "@okouai/ui";
import type { LucideIcon } from "lucide-react";

export function ForYouCardAction({
  icon: Icon,
  children,
  ...props
}: Pick<ButtonProps, "children" | "onClick" | "disabled" | "pending"> & {
  readonly icon: LucideIcon;
}) {
  return (
    <Button
      type="button"
      variant="neutral"
      className="h-auto min-h-9 gap-1.5 rounded-xl border-border bg-card px-3 py-1.5 text-[13px] font-normal whitespace-normal [&_svg]:text-muted-foreground"
      {...props}
    >
      <Icon aria-hidden />
      {children}
    </Button>
  );
}
