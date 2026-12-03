import type { ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { useTranslation } from "react-i18next";
import { ChevronRight, Plus, type LucideIcon } from "lucide-react";
import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuSub,
  DropdownMenuSubContent,
  DropdownMenuSubTrigger,
  DropdownMenuTrigger,
} from "@okouai/ui";

interface ComposerAddMenuRow {
  readonly id: string;
  readonly Icon: LucideIcon;
  readonly label: string;
  readonly disabled?: boolean;
}

/**
 * One row of the composer's add menu: an action, or a choice that opens its
 * options beside the menu.
 */
export type ComposerAddMenuItem = ComposerAddMenuRow &
  (
    | {
        /** Return false when the action has handed focus to its destination. */
        readonly onSelect: () => void | false;
      }
    | {
        /** The submenu's own menu items, rendered flat like the rows here. */
        readonly submenu: ReactNode;
        readonly split?: {
          readonly label: string;
          /** Without a remembered choice, both controls open the account list. */
          readonly onSelect?: () => void;
        };
      }
  );

function ComposerAddMenuRowLabel({
  item,
}: {
  readonly item: ComposerAddMenuRow;
}) {
  return (
    <>
      <item.Icon
        className="shrink-0 text-muted-foreground"
        aria-hidden="true"
      />
      <span className="min-w-0 truncate">{item.label}</span>
    </>
  );
}

/**
 * A group always carries at least one row. Saying so in the type is what lets
 * the group key read `group[0].id` directly instead of inventing a key for an
 * empty group the caller cannot build.
 */
export type ComposerAddMenuGroup = readonly [
  ComposerAddMenuItem,
  ...ComposerAddMenuItem[],
];

function ComposerAddSubmenu({
  item,
  signals,
}: {
  readonly item: Extract<ComposerAddMenuItem, { submenu: ReactNode }>;
  readonly signals: ComposerSignals["addMenu"];
}) {
  const row = useGet(signals.splitMenuRow$);
  const setRowRef = useSet(signals.splitMenuRowRef$);
  const { split } = item;
  const onSelect = split?.onSelect;
  return (
    <DropdownMenuSub>
      <div
        ref={split ? setRowRef : undefined}
        role="presentation"
        className={onSelect ? "grid grid-cols-[minmax(0,1fr)_auto]" : undefined}
      >
        {onSelect && (
          <DropdownMenuItem disabled={item.disabled} onClick={onSelect}>
            <ComposerAddMenuRowLabel item={item} />
          </DropdownMenuItem>
        )}
        <DropdownMenuSubTrigger
          disabled={item.disabled}
          aria-label={onSelect ? split?.label : undefined}
          openOnHover={split === undefined}
        >
          {!onSelect && <ComposerAddMenuRowLabel item={item} />}
          <ChevronRight
            className="ml-auto text-muted-foreground"
            aria-hidden="true"
          />
        </DropdownMenuSubTrigger>
      </div>
      <DropdownMenuSubContent
        anchor={split ? row : undefined}
        aria-label={split?.label ?? item.label}
        className="w-64 max-w-[var(--available-width)]"
        collisionAvoidance={split ? { fallbackAxisSide: "start" } : undefined}
        sideOffset={
          split &&
          (({ side }) => {
            // A vertical fallback must clear the whole Add menu, not just this row.
            const menu = row?.closest('[role="menu"]');
            if (row && menu && (side === "top" || side === "bottom")) {
              const rowBounds = row.getBoundingClientRect();
              const menuBounds = menu.getBoundingClientRect();
              const distance =
                side === "top"
                  ? rowBounds.top - menuBounds.top
                  : menuBounds.bottom - rowBounds.bottom;
              return distance + 4;
            }
            return 4;
          })
        }
      >
        {item.submenu}
      </DropdownMenuSubContent>
    </DropdownMenuSub>
  );
}

function ComposerAddMenuItems({
  groups,
  signals,
}: {
  readonly groups: readonly ComposerAddMenuGroup[];
  readonly signals: ComposerSignals["addMenu"];
}) {
  const setRestoreFocus = useSet(signals.setRestoreFocus$);
  return (
    <>
      {/* Flat on purpose: Base UI reads its items from the popup's own
          children, so a wrapper element per group would sit between them and
          break the menu's keyboard navigation. */}
      {groups.flatMap((group, index) => {
        const separator =
          index > 0
            ? [<DropdownMenuSeparator key={`separator-${group[0].id}`} />]
            : [];
        return [
          ...separator,
          ...group.map((item) => {
            if ("submenu" in item) {
              return (
                <ComposerAddSubmenu
                  key={item.id}
                  item={item}
                  signals={signals}
                />
              );
            }
            return (
              <DropdownMenuItem
                key={item.id}
                disabled={item.disabled}
                onClick={() => {
                  setRestoreFocus(item.onSelect() !== false);
                }}
              >
                <ComposerAddMenuRowLabel item={item} />
              </DropdownMenuItem>
            );
          }),
        ];
      })}
    </>
  );
}

/**
 * The composer toolbar's `+`: one entry point for what a message can gain,
 * rather than a button per capability. It groups attachments, templates and
 * skill imports in one menu, and on a new chat the Project it starts in.
 *
 * Rows are single-line on purpose. Every label is already a noun the product
 * uses elsewhere, so a description line would only restate it.
 */
export function ComposerAddMenu({
  signals,
  groups,
  onOpen,
}: {
  readonly signals: ComposerSignals["addMenu"];
  /** Rendered in order, separated by a rule. */
  readonly groups: readonly ComposerAddMenuGroup[];
  readonly onOpen?: () => void;
}) {
  const { t } = useTranslation();
  const hasSplitItem = groups.flat().some((item) => {
    return "submenu" in item && item.split !== undefined;
  });
  const restoreFocus = useSet(signals.restoreFocus$);
  const setRestoreFocus = useSet(signals.setRestoreFocus$);
  const label = t(($) => {
    return $.chat.composer.add;
  });
  return (
    <DropdownMenu
      onOpenChange={(open) => {
        if (open) {
          setRestoreFocus(true);
          onOpen?.();
        }
      }}
    >
      <DropdownMenuTrigger
        render={
          <Button
            type="button"
            variant="quiet"
            size="icon-sm"
            iconSize="md"
            className="shrink-0"
            aria-label={label}
          />
        }
      >
        <Plus size={18} aria-hidden="true" />
      </DropdownMenuTrigger>
      <DropdownMenuContent
        align="start"
        side="top"
        sideOffset={8}
        aria-label={label}
        className={
          hasSplitItem
            ? "w-max min-w-56 max-w-[min(24rem,var(--available-width))]"
            : "w-56"
        }
        finalFocus={restoreFocus}
      >
        <ComposerAddMenuItems groups={groups} signals={signals} />
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
