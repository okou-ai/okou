/** Shared tile chrome for template recommendations and detail previews. */
// Selection and focus use separate boundaries without changing tile geometry.
export const TEMPLATE_TILE_SELECTION_FRAME =
  "relative rounded-xl after:pointer-events-none after:absolute after:inset-0 after:z-20 after:rounded-xl after:border-(length:--border-width-emphasis) after:border-transparent";
export const TEMPLATE_TILE_SELECTED = "after:border-primary";
export const TEMPLATE_TILE_MEDIA =
  "relative overflow-hidden rounded-xl border border-border bg-muted";
export const TEMPLATE_TILE_CAPTION = "flex items-baseline gap-2 px-2 pb-2 pt-2";
export const TEMPLATE_TILE_NAME =
  "min-w-0 truncate text-sm font-medium leading-5 text-foreground";

/**
 * Under the pointer the cover moves a little closer inside its frame. The
 * frame, its hairline and the caption stay put, so a hover changes one thing
 * and never the card's footprint, and there is no lift, shadow or outline. The
 * layer fills the frame, so a cover drawn to the frame's edges and one centred
 * in it both scale from the frame's centre. The card names itself `group/tile`.
 */
export const TEMPLATE_TILE_COVER =
  "absolute inset-0 flex items-center justify-center group-hover/tile:scale-[1.04] motion-safe:transition-transform motion-safe:duration-300 motion-safe:ease-out";
