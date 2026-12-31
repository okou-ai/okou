"use client";

import type { ComponentProps, ReactElement } from "react";
import { isVitestEnvironment } from "@okouai/core/test-environment";
import { getShortcutLabel } from "../../lib/keyboard-shortcuts";
import { TooltipHint, TooltipProvider } from "./tooltip";

// The provider's timeout is the grace period between adjacent tooltips.
const SHORTCUT_TOOLTIP_TIMING = isVitestEnvironment()
  ? { delay: 0, timeout: 0 }
  : { delay: 200 };

interface ShortcutItem {
  readonly key?: string;
  readonly shortcut: string;
  /** A toggle can describe the next action while keeping its accessible name stable. */
  readonly tooltip?: string;
  readonly trigger: ReactElement<{
    "aria-label": string;
    disabled?: boolean;
  }>;
}

export function ShortcutTooltipGroup({
  items,
  side = "bottom",
}: {
  readonly items: readonly ShortcutItem[];
  readonly side?: ComponentProps<typeof TooltipHint>["side"];
}) {
  return (
    <TooltipProvider {...SHORTCUT_TOOLTIP_TIMING}>
      <span className="inline-flex shrink-0 items-center gap-1">
        {items.map((item) => {
          return (
            <TooltipHint
              key={item.key ?? item.trigger.props["aria-label"]}
              disabled={item.trigger.props.disabled}
              render={item.trigger}
              role="tooltip"
              side={side}
              className="flex flex-col items-center gap-1 py-1.5"
            >
              <span>{item.tooltip ?? item.trigger.props["aria-label"]}</span>
              {item.shortcut && (
                <kbd className="whitespace-nowrap font-sans text-xs opacity-70">
                  {getShortcutLabel(item.shortcut)}
                </kbd>
              )}
            </TooltipHint>
          );
        })}
      </span>
    </TooltipProvider>
  );
}
