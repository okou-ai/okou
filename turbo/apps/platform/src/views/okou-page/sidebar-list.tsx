import { Collapsible } from "@base-ui/react/collapsible";
import { Button, cn } from "@okouai/ui";
import { ChevronRight } from "lucide-react";
import type { ComponentProps, ReactNode } from "react";
import { Link } from "../router/link.tsx";
import {
  SIDEBAR_ICON_SLOT_CLASS,
  SIDEBAR_ROW_GAP_CLASS,
  sidebarRowClass,
} from "./sidebar-surface.ts";

// Space adjacent rows only. In a section the first gap belongs between the
// trigger and the panel, so collapsing it leaves no trailing space.
export function SidebarList({ className, ...props }: ComponentProps<"div">) {
  return (
    <div
      {...props}
      className={cn("flex flex-col", SIDEBAR_ROW_GAP_CLASS, className)}
    />
  );
}

export function SidebarSection({
  icon,
  label,
  open,
  onOpenChange,
  children,
}: {
  readonly icon: ReactNode;
  readonly label: string;
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
  readonly children: ReactNode;
}) {
  return (
    <Collapsible.Root
      render={<SidebarList />}
      open={open}
      onOpenChange={onOpenChange}
    >
      <Collapsible.Trigger
        render={
          <Button
            variant="quiet"
            size="sm"
            className="group/section w-full justify-start gap-0 pl-0 pr-2 font-semibold"
          />
        }
      >
        <span className={SIDEBAR_ICON_SLOT_CLASS}>{icon}</span>
        {label}
        <ChevronRight
          aria-hidden
          className="ml-2 size-3 text-muted-foreground group-aria-expanded/section:rotate-90"
        />
      </Collapsible.Trigger>
      <Collapsible.Panel className="overflow-clip">
        {children}
      </Collapsible.Panel>
    </Collapsible.Root>
  );
}

export function SidebarRow({
  selected,
  icon,
  className,
  children,
  ...props
}: ComponentProps<typeof Link> & {
  readonly selected: boolean;
  readonly icon?: ReactNode;
}) {
  return (
    <Link
      {...props}
      className={cn(
        sidebarRowClass(selected),
        "flex w-full text-left text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring",
        icon ? "pr-2 text-nav-copy" : "pl-2 text-sidebar-foreground",
        selected && "font-medium",
        className,
      )}
    >
      {icon && <span className={SIDEBAR_ICON_SLOT_CLASS}>{icon}</span>}
      {children}
    </Link>
  );
}
