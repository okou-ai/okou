import type { ReactNode } from "react";
import { Button, Skeleton } from "@okouai/ui";
import { cn } from "@okouai/ui/lib/utils";
import {
  TEMPLATE_TILE_CAPTION,
  TEMPLATE_TILE_COVER,
  TEMPLATE_TILE_MEDIA,
  TEMPLATE_TILE_NAME,
  TEMPLATE_TILE_SELECTED,
  TEMPLATE_TILE_SELECTION_FRAME,
} from "./template-tile.ts";

/**
 * The control a template card outside the picker is drawn in: every type's
 * shelf on the home and in the capability tray. The card itself is the
 * picker's -- the media hairline, radius and caption all come from
 * `template-tile.ts` -- without the picker's Use button, because here the whole
 * card is the choice and there is nothing to select first and confirm after.
 *
 * The control carries no fill of its own. `quiet` paints a state layer on
 * hover, which on a card this tall draws a grey slab round the art and its
 * caption instead of pointing at either.
 */
export const TEMPLATE_CARD = cn(
  "group/tile block h-auto w-full rounded-xl p-0 text-left font-normal",
  "hover:bg-transparent active:bg-transparent",
);

/** A template card's cover in the picker's frame, then its name under it. */
export function TemplateCardFace({
  title,
  ratio,
  selected,
  className,
  children,
}: {
  readonly title: string;
  /** The frame's aspect ratio utility, such as `aspect-video`. */
  readonly ratio: string;
  /**
   * Set only on a card that stays chosen; it takes the picker's selection
   * frame, whose width is constant so choosing never moves the card.
   */
  readonly selected?: boolean;
  /** The frame's own ground, for a cover that is not a screenshot. */
  readonly className?: string;
  readonly children: ReactNode;
}) {
  const media = (
    <span className={cn(TEMPLATE_TILE_MEDIA, "block", ratio, className)}>
      <span className={TEMPLATE_TILE_COVER}>{children}</span>
    </span>
  );
  return (
    <>
      {selected === undefined ? (
        media
      ) : (
        <span
          className={cn(
            TEMPLATE_TILE_SELECTION_FRAME,
            "block",
            selected && TEMPLATE_TILE_SELECTED,
          )}
        >
          {media}
        </span>
      )}
      <span className={TEMPLATE_TILE_CAPTION}>
        <span className={TEMPLATE_TILE_NAME}>{title}</span>
      </span>
    </>
  );
}

/** A template card whose whole surface starts the template. */
export function TemplateCard({
  title,
  subtitle,
  label,
  description,
  slot,
  ratio,
  coverClassName,
  children,
  onSelect,
}: {
  readonly title: string;
  readonly subtitle?: string;
  /** The accessible name, where it says more than the title. */
  readonly label?: string;
  readonly description?: string;
  readonly slot?: string;
  readonly ratio: string;
  readonly coverClassName?: string;
  readonly children: ReactNode;
  readonly onSelect: () => void;
}) {
  return (
    <Button
      type="button"
      variant="quiet"
      data-slot={slot}
      aria-label={label}
      aria-description={description}
      className={TEMPLATE_CARD}
      onClick={onSelect}
    >
      <TemplateCardFace title={title} ratio={ratio} className={coverClassName}>
        {children}
      </TemplateCardFace>
      {subtitle && (
        <span className="-mt-1 block truncate px-2 pb-1 text-xs text-muted-foreground">
          {subtitle}
        </span>
      )}
    </Button>
  );
}

/** Placeholder matching `TemplateCardFace` geometry while a catalog loads. */
export function TemplateCardSkeleton({
  ratio,
}: {
  /** The frame's aspect ratio utility, such as `aspect-video`. */
  readonly ratio: string;
}) {
  return (
    <div
      aria-hidden="true"
      data-slot="template-card-skeleton"
      className="min-w-0 w-full"
    >
      <Skeleton className={cn("w-full rounded-xl", ratio)} />
      <div className={TEMPLATE_TILE_CAPTION}>
        <div className="flex h-5 w-full items-center">
          <Skeleton className="h-3.5 w-3/5" />
        </div>
      </div>
    </div>
  );
}

/**
 * Builds enough skeleton placeholders to fill two desktop rows while the
 * built-in catalog is loading, falling back to one full row when leading items
 * already occupy most of the first two rows.
 */
export function templateCardSkeletons({
  columns,
  leadingCount,
  ratio,
}: {
  readonly columns: number;
  readonly leadingCount: number;
  readonly ratio: string;
}): readonly ReactNode[] {
  const count = Math.max(columns, columns * 2 - leadingCount);
  return Array.from({ length: count }, (_, index) => {
    return (
      <TemplateCardSkeleton key={`skeleton-${String(index)}`} ratio={ratio} />
    );
  });
}
