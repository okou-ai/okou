import type { ReactNode } from "react";
import { cn, Tabs, TabsList, TabsTrigger } from "@okouai/ui";

/**
 * A catalog with categories of its own takes the tray's top edge for them:
 * the tray gives up its capability and type tabs, so the categories are its
 * one row of navigation, drawn as the type tabs they stand in for. `actions`
 * ends the row with the tray's close control and anything the catalog adds,
 * such as a search field.
 *
 * The row keeps 4px above and below for a tab's focus ring, taken back with a
 * negative margin, so it stands as tall as the type tabs did.
 */
export function TemplateCategoryTabs<Value extends string>({
  label,
  categories,
  value,
  defaultValue,
  onValueChange,
  actions,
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
  readonly actions: ReactNode;
  readonly className?: string;
  /** The categories' panels, as `TabsContent`. */
  readonly children: ReactNode;
}) {
  return (
    <Tabs
      value={value}
      defaultValue={defaultValue}
      onValueChange={onValueChange}
      className={cn("flex min-w-0 flex-col gap-4", className)}
    >
      <div className="flex min-w-0 items-center justify-between gap-3">
        <TabsList
          variant="plain"
          activateOnFocus
          aria-label={label}
          className="-my-1 h-10 min-w-0 justify-start overflow-x-auto py-1 [scrollbar-width:none]"
        >
          {categories.map((category) => {
            return (
              <TabsTrigger
                key={category.value}
                value={category.value}
                className="px-2.5 focus-visible:ring-inset"
              >
                {category.label}
              </TabsTrigger>
            );
          })}
        </TabsList>
        <div className="ml-auto flex shrink-0 items-center gap-1">
          {actions}
        </div>
      </div>
      {children}
    </Tabs>
  );
}
