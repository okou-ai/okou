import * as React from "react";
import { cva } from "class-variance-authority";

import { cn } from "../../lib/utils";

/** The box that holds the choices. It keeps its selection to itself. */
const selectionScopeClassName = "relative isolate [anchor-scope:--selection]";

/**
 * The chosen item. It hands its fill to the indicator, so it also states the
 * fill it keeps in a browser without anchor positioning. `checked` reads Base
 * UI's `data-checked`; `always` is for a caller that applies the class itself.
 */
const selectionAnchorVariants = cva("", {
  variants: {
    when: {
      always:
        "[anchor-name:--selection] supports-[anchor-scope:--selection]:bg-transparent",
      checked:
        "data-checked:[anchor-name:--selection] supports-[anchor-scope:--selection]:data-checked:bg-transparent supports-[anchor-scope:--selection]:data-checked:shadow-none",
    },
  },
});

/**
 * One selection that travels between the items of a control, the way
 * `TabsList`'s indicator does, so choosing an item slides the selection instead
 * of cutting it across. Base UI measures tabs only; here CSS anchor positioning
 * ties the indicator to the chosen item, with nothing to measure. A browser
 * without anchors hides it. The caller gives it the fill and the radius.
 */
function SelectionIndicator({
  className,
  ...props
}: Omit<React.ComponentPropsWithRef<"span">, "children">) {
  return (
    <span
      data-slot="selection-indicator"
      {...props}
      aria-hidden="true"
      className={cn(
        "pointer-events-none absolute top-[anchor(top)] left-[anchor(left)] -z-10 hidden h-[anchor-size(height)] w-[anchor-size(width)] [position-anchor:--selection] supports-[anchor-scope:--selection]:block motion-safe:transition-[left,top,width,height] motion-safe:duration-250 motion-safe:ease-[cubic-bezier(0.32,0.72,0,1)]",
        className,
      )}
    />
  );
}

export { SelectionIndicator, selectionAnchorVariants, selectionScopeClassName };
