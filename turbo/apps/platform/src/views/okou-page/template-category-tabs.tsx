import type { ReactNode } from "react";
import { cn, Tabs, TabsList, TabsTrigger } from "@okouai/ui";

/**
 * A catalog with categories of its own takes the tray's top edge for them:
 * the tray gives up its capability and type tabs, so the categories are its
 * one row of navigation, drawn as the type tabs they stand in for. `actions`
 * ends the row with the tray's close control. A `search` field follows the
 * categories in a wide tray; in a narrow one it takes its own line under them,
 * so the categories keep the row's width.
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
  search,
  actions,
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
  readonly actions: ReactNode;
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
      <div
        className={cn(
          "grid min-w-0 grid-cols-[minmax(0,1fr)_auto] items-center gap-x-3 gap-y-2",
          search !== undefined && "@lg:grid-cols-[minmax(0,1fr)_auto_auto]",
        )}
      >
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
        {search !== undefined && (
          <div className="col-span-full row-start-2 @lg:col-span-1 @lg:col-start-2 @lg:row-start-1 @lg:w-40">
            {search}
          </div>
        )}
        <div
          className={cn(
            "col-start-2 row-start-1 flex items-center gap-1",
            search !== undefined && "@lg:col-start-3",
          )}
        >
          {actions}
        </div>
      </div>
      {children}
    </Tabs>
  );
}
