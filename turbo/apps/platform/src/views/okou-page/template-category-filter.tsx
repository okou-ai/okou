import type { ReactNode } from "react";
import { Tabs, TabsList, TabsTrigger } from "@okouai/ui";

/**
 * A category is a pill rather than a tab: it narrows the choices below
 * instead of switching what the tray offers, so it stays a step lighter than
 * the tray's own tabs. The open one takes the segment control's raised fill,
 * which lifts off the tray's tint without a track. Its weight stays that of
 * the rest, so choosing a category never resizes a pill or shifts the line.
 */
const CATEGORY_PILL =
  "h-8 rounded-full px-3 text-[13px] font-normal focus-visible:ring-inset data-active:bg-segment-selected data-active:shadow-segment-selected";

/**
 * The window under a category line: the tray's window less the line and the
 * gap under it, so a catalog with categories keeps the tray's height. The
 * window takes that gap back inside (see `CapabilityTrayBody`), so covers
 * scroll out from the foot of the line.
 */
export const CATEGORY_FILTER_BODY =
  "h-[calc(var(--capability-tray-body,15.25rem)_-_2.25rem)]";

/**
 * A catalog's own categories, as one line at the top of its panel. A `search`
 * field ends the line, narrower in a narrow tray so the categories keep most
 * of it.
 *
 * The line keeps 4px above and below for a pill's focus ring, taken back with
 * a negative margin, so it stands 32px tall; the panel under it takes
 * `CATEGORY_FILTER_BODY` for its window.
 */
export function TemplateCategoryFilter<Value extends string>({
  label,
  categories,
  value,
  defaultValue,
  onValueChange,
  search,
  children,
}: {
  readonly label: string;
  readonly categories: readonly {
    readonly value: Value;
    readonly label: string;
  }[];
  readonly value?: Value;
  readonly defaultValue?: Value;
  readonly onValueChange?: (value: Value) => void;
  readonly search?: ReactNode;
  /** The categories' panels, as `TabsContent`. */
  readonly children: ReactNode;
}) {
  return (
    <Tabs
      value={value}
      defaultValue={defaultValue}
      onValueChange={onValueChange}
      className="@container flex min-w-0 flex-col gap-4"
    >
      <div className="flex min-w-0 items-center gap-3">
        <TabsList
          variant="plain"
          activateOnFocus
          aria-label={label}
          className="-my-1 h-10 min-w-0 flex-1 justify-start gap-1 overflow-x-auto py-1 [scrollbar-width:none]"
        >
          {categories.map((category) => {
            return (
              <TabsTrigger
                key={category.value}
                value={category.value}
                className={CATEGORY_PILL}
              >
                {category.label}
              </TabsTrigger>
            );
          })}
        </TabsList>
        {search !== undefined && (
          <div className="w-28 shrink-0 @lg:w-40">{search}</div>
        )}
      </div>
      {children}
    </Tabs>
  );
}
