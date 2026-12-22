import type { ComponentPropsWithRef, ReactElement } from "react";
import { TooltipHint } from "@okouai/ui";

export function IconTooltip({
  children,
}: {
  readonly children: ReactElement<{
    "aria-label": string;
    disabled?: boolean;
  }>;
}) {
  const trigger = children.props.disabled ? (
    <span className="inline-flex">{children}</span>
  ) : (
    children
  );

  return (
    <TooltipHint delay={200} side="top" render={trigger}>
      <p className="text-xs">{children.props["aria-label"]}</p>
    </TooltipHint>
  );
}

type IconTooltipButtonProps = ComponentPropsWithRef<"button"> & {
  readonly "aria-label": string;
};

export function IconTooltipButton({
  children,
  ref,
  ...props
}: IconTooltipButtonProps) {
  return (
    <IconTooltip>
      <button ref={ref} {...props}>
        {children}
      </button>
    </IconTooltip>
  );
}
