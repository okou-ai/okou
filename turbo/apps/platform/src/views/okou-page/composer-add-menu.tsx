import type { ComponentType, ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { useTranslation } from "react-i18next";
import { ChevronRight, Plus } from "lucide-react";
import {
  Button,
  type ButtonProps,
  cn,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuSub,
  DropdownMenuSubContent,
  DropdownMenuSubTrigger,
  DropdownMenuTrigger,
  Tooltip,
  TooltipContent,
  TooltipTrigger,
} from "@okouai/ui";

export interface ComposerAddMenuRow {
  readonly id: string;
  /** A Lucide glyph, or a brand mark that keeps its own colours. */
  readonly Icon: ComponentType<{
    readonly className?: string;
    readonly "aria-hidden"?: "true";
  }>;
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
          /** Without a remembered choice, the whole row opens the list. */
          readonly onSelect?: () => void;
          /** What the action will use, shown when the action is hovered. */
          readonly current?: string;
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

// Every chevron in this menu sits in a square slot as tall as the 36px row, so
// a plain submenu row and a split row put it on the same axis and keep the
// same width: the menu does not resize when a split row's choice resolves.
const TRAILING_SLOT_CLASS = "flex w-9 shrink-0 items-center justify-center";

// A split row is one surface: hovering, focusing or opening either half lights
// the whole row once, and the chevron adds an inset pill of its own.
const SPLIT_ROW_CLASS =
  "grid grid-cols-[minmax(0,1fr)_auto] rounded-lg transition-colors has-[[data-highlighted]]:bg-state-hover has-[[aria-expanded=true]]:bg-state-hover";
const SPLIT_HALF_CLASS =
  "hover:bg-transparent data-highlighted:bg-transparent data-popup-open:bg-transparent";

// The add menu's border and padding are 1px + 4px on each side: this offset
// puts the first option level with the row, and a stacked fallback takes the
// menu's width instead of a fixed one.
const SPLIT_SUBMENU_ALIGN_OFFSET = -5;
const SPLIT_SUBMENU_CLASS =
  "w-max min-w-64 max-w-[min(20rem,var(--available-width))] data-[side=bottom]:w-[calc(var(--anchor-width)+10px)] data-[side=bottom]:min-w-0 data-[side=top]:w-[calc(var(--anchor-width)+10px)] data-[side=top]:min-w-0";

function ComposerAddSubmenuChevron() {
  return (
    <span className={cn("ml-auto", TRAILING_SLOT_CLASS)}>
      <ChevronRight className="text-muted-foreground" aria-hidden="true" />
    </span>
  );
}

function ComposerAddSplitAction({
  item,
  onSelect,
  current,
  row,
}: {
  readonly item: ComposerAddMenuRow;
  readonly onSelect: () => void;
  readonly current: string | undefined;
  readonly row: HTMLDivElement | null;
}) {
  const label = <ComposerAddMenuRowLabel item={item} />;
  if (!current) {
    return (
      <DropdownMenuItem
        disabled={item.disabled}
        className={SPLIT_HALF_CLASS}
        onClick={onSelect}
      >
        {label}
      </DropdownMenuItem>
    );
  }
  // The tooltip names the account and nothing more, so its popup stays out of
  // the item's React tree, where a click on it would reach the item.
  return (
    <Tooltip>
      <DropdownMenuItem
        disabled={item.disabled}
        className={SPLIT_HALF_CLASS}
        onClick={onSelect}
      >
        {/* The label, not the item, triggers the tooltip: keyboard focus on
            the item would open it at once, and its Escape handling would then
            keep the menu open. It bleeds into the item's side padding. */}
        <TooltipTrigger
          delay={500}
          render={
            <span className="-mx-2 flex min-w-0 flex-1 items-center gap-2 self-stretch px-2" />
          }
        >
          {label}
        </TooltipTrigger>
      </DropdownMenuItem>
      {/* 13px = the menu's 4px padding and 1px border plus an 8px gap. */}
      <TooltipContent role="tooltip" anchor={row} side="right" sideOffset={13}>
        {current}
      </TooltipContent>
    </Tooltip>
  );
}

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
  const content = (
    <DropdownMenuSubContent
      anchor={split ? row : undefined}
      aria-label={split?.label ?? item.label}
      alignOffset={split ? SPLIT_SUBMENU_ALIGN_OFFSET : undefined}
      className={
        split ? SPLIT_SUBMENU_CLASS : "w-64 max-w-[var(--available-width)]"
      }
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
  );
  if (!split) {
    return (
      <DropdownMenuSub>
        <div role="presentation">
          <DropdownMenuSubTrigger
            disabled={item.disabled}
            className="pr-0 transition-colors"
          >
            <ComposerAddMenuRowLabel item={item} />
            <ComposerAddSubmenuChevron />
          </DropdownMenuSubTrigger>
        </div>
        {content}
      </DropdownMenuSub>
    );
  }
  // The row keeps one shape while the remembered choice resolves, so the
  // submenu trigger and an open list survive the row splitting. The action
  // stays outside DropdownMenuSub: inside it, Base UI files the item under the
  // submenu, so the Add menu never highlights it and the row above keeps its
  // highlight.
  return (
    <div
      ref={setRowRef}
      role="presentation"
      className={
        onSelect
          ? cn(SPLIT_ROW_CLASS, !item.disabled && "hover:bg-state-hover")
          : undefined
      }
    >
      {onSelect && (
        <ComposerAddSplitAction
          item={item}
          onSelect={onSelect}
          current={split.current}
          row={row}
        />
      )}
      <DropdownMenuSub>
        {onSelect ? (
          <DropdownMenuSubTrigger
            disabled={item.disabled}
            aria-label={split.label}
            openOnHover={false}
            className={cn(
              "group/chevron relative justify-center px-0",
              TRAILING_SLOT_CLASS,
              SPLIT_HALF_CLASS,
            )}
          >
            {/* A 28px pill inset 4px from the row's top, end and bottom, with a
                4px radius concentric with the row's 8px. Positioned so it
                never sets the row's height. */}
            <span
              aria-hidden="true"
              className="absolute inset-1 rounded-sm transition-colors group-hover/chevron:bg-state-hover group-data-highlighted/chevron:bg-state-hover group-data-popup-open/chevron:bg-state-hover"
            />
            <ChevronRight
              className="relative text-muted-foreground"
              aria-hidden="true"
            />
          </DropdownMenuSubTrigger>
        ) : (
          <DropdownMenuSubTrigger
            disabled={item.disabled}
            className="pr-0 transition-colors"
          >
            <ComposerAddMenuRowLabel item={item} />
            <ComposerAddSubmenuChevron />
          </DropdownMenuSubTrigger>
        )}
        {content}
      </DropdownMenuSub>
    </div>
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
  shape,
  onOpen,
}: {
  readonly signals: ComposerSignals["addMenu"];
  readonly shape: ButtonProps["shape"];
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
            shape={shape}
            className="shrink-0 @max-[20rem]/composer:w-7"
            aria-label={label}
          />
        }
      >
        <Plus aria-hidden="true" />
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
