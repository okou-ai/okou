"use client";

import { Autocomplete } from "@base-ui/react/autocomplete";
import * as React from "react";
import { cn } from "../../lib/utils";
import { SafeAreaCollisionPadding } from "../../lib/safe-area";
import { anchoredPopupTransitionClassName } from "./popup-motion";

/** Free-form shadcn/Base UI combobox; selection does not submit its form. */
const Combobox = Autocomplete.Root;
const ComboboxInputGroup = Autocomplete.InputGroup;

const ComboboxContent = React.forwardRef<
  HTMLDivElement,
  Autocomplete.Popup.Props
>(({ className, children, ...props }, ref) => {
  return (
    <Autocomplete.Portal>
      <SafeAreaCollisionPadding requested={undefined}>
        {(padding) => {
          return (
            <Autocomplete.Positioner
              align="start"
              sideOffset={4}
              collisionPadding={padding}
            >
              <Autocomplete.Popup
                ref={ref}
                data-slot="combobox-content"
                className={cn(
                  anchoredPopupTransitionClassName,
                  "w-(--anchor-width) max-w-(--available-width) overflow-hidden rounded-xl border border-surface-border bg-card p-1 text-foreground shadow-md outline-none",
                  className,
                )}
                {...props}
              >
                {children}
              </Autocomplete.Popup>
            </Autocomplete.Positioner>
          );
        }}
      </SafeAreaCollisionPadding>
    </Autocomplete.Portal>
  );
});
ComboboxContent.displayName = "ComboboxContent";

export { Combobox, ComboboxContent, ComboboxInputGroup };
