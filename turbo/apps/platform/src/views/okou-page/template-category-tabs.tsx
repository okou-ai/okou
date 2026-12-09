import type { ReactNode } from "react";
import { cn, Tabs, TabsList, TabsTrigger, useMediaQuery } from "@okouai/ui";

/**
 * Template categories stand in a column to the right of the covers. The
 * tray's two rows of tabs stay its only horizontal navigation, and the first
 * cover keeps its place when the tray moves between a type with categories
 * and one without. Below `sm` the column becomes a row of tabs above the
 * covers, and the arrow keys follow whichever way the tabs run.
 *
 * The column comes first in the DOM, so focus reaches the categories before
 * the covers they filter; `flex-row-reverse` draws it on the right. Anything
 * passed as `column` sits above the categories, such as a search field.
 */
export function TemplateCategoryTabs<Value extends string>({
  label,
  categories,
  value,
  defaultValue,
  onValueChange,
  column,
  className,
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
  readonly column?: ReactNode;
  readonly className?: string;
  /** The categories' panels, as `TabsContent`. */
  readonly children: ReactNode;
}) {
  const vertical = useMediaQuery("(min-width: 40rem)");
  return (
    <Tabs
      value={value}
      defaultValue={defaultValue}
      onValueChange={onValueChange}
      orientation={vertical ? "vertical" : "horizontal"}
      className={cn(
        "flex min-w-0 flex-col gap-2 sm:flex-row-reverse sm:gap-5",
        className,
      )}
    >
      <div className="flex min-h-0 min-w-0 shrink-0 flex-col gap-2 sm:w-44 sm:pt-1">
        {column}
        <TabsList
          variant="plain"
          activateOnFocus
          aria-label={label}
          className="h-auto min-h-0 justify-start overflow-x-auto [scrollbar-width:none] sm:flex-col sm:items-stretch sm:gap-0 sm:overflow-y-auto"
        >
          {categories.map((category) => {
            return (
              <TabsTrigger
                key={category.value}
                value={category.value}
                className="h-7 px-2.5 text-[13px] font-normal focus-visible:ring-inset data-active:font-medium sm:block sm:h-6 sm:truncate sm:px-2 sm:text-left sm:leading-6"
              >
                {category.label}
              </TabsTrigger>
            );
          })}
        </TabsList>
      </div>
      {children}
    </Tabs>
  );
}
