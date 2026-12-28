import type { ComponentProps } from "react";

import { cn } from "../../lib/utils";

// Horizontal shadcn ButtonGroup. Round the group rather than the first/last
// child so a responsive action can be hidden at either end.
function ButtonGroup({ className, ...props }: ComponentProps<"div">) {
  return (
    <div
      role="group"
      data-slot="button-group"
      data-orientation="horizontal"
      className={cn(
        "flex w-fit items-stretch overflow-hidden rounded-lg *:rounded-none *:focus-visible:ring-inset *:focus-visible:ring-offset-0",
        className,
      )}
      {...props}
    />
  );
}

export { ButtonGroup };
