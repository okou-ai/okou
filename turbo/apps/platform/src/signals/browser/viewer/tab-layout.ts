import type { BrowserTab } from "../browser.ts";

export interface TabSpace {
  readonly width: number;
  readonly gap: number;
  readonly overflow: number;
}

/** Only admission is data-dependent; CSS owns the admitted tabs' widths. */
export function layoutTabs(
  targets: readonly BrowserTab[],
  selectedId: string | null,
  space: TabSpace | null,
): {
  readonly overflow: boolean;
  readonly items: ReadonlyMap<string, BrowserTab | null>;
} {
  // Matches BrowserTab's min-w-14: favicon, close button and their padding.
  const minimum = 56;
  const selected = targets.findIndex((target) => {
    return target.id === selectedId;
  });
  const gap = Math.max(0, space?.gap ?? 0);
  const available = Math.max(0, space?.width ?? 0);
  const needed =
    targets.length * minimum + Math.max(0, targets.length - 1) * gap;
  const overflow = needed > available;
  const budget = Math.max(
    0,
    available - (overflow ? (space?.overflow ?? 0) : 0),
  );
  const count = overflow
    ? Math.min(
        targets.length,
        Math.max(0, Math.floor((budget + gap) / (minimum + gap))),
      )
    : targets.length;
  // Keep each tab's action owner in order even when only its menu entry
  // fits. Reserve the last visible slot for the selection when necessary.
  const leading = count > 0 && selected >= count ? count - 1 : count;
  const items = new Map<string, BrowserTab | null>();
  for (const [index, target] of targets.entries()) {
    const visible = index < leading || (count > 0 && index === selected);
    items.set(target.id, visible ? target : null);
  }
  return { overflow, items };
}
