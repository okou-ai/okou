import type { ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { useTranslation } from "react-i18next";
import { ChevronLeft, ChevronRight, Plus, type LucideIcon } from "lucide-react";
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
  useMediaQuery,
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
        readonly useMainMenuOnNarrowScreen?: true;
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

type AddMenuSubmenuItem = Extract<ComposerAddMenuItem, { submenu: ReactNode }>;

function ComposerAddSubmenu({
  item,
  open,
  onOpenChange,
}: {
  readonly item: AddMenuSubmenuItem;
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
}) {
  return (
    <DropdownMenuSub open={open} onOpenChange={onOpenChange}>
      <DropdownMenuSubTrigger>
        <ComposerAddMenuRowLabel item={item} />
        <ChevronRight
          className="ml-auto text-muted-foreground"
          aria-hidden="true"
        />
      </DropdownMenuSubTrigger>
      <DropdownMenuSubContent aria-label={item.label} className="w-64">
        {item.submenu}
      </DropdownMenuSubContent>
    </DropdownMenuSub>
  );
}

function ComposerAddMenuItems({
  groups,
  setRestoreFocus,
  submenuId,
  narrow,
  setSubmenuOpen,
}: {
  readonly groups: readonly ComposerAddMenuGroup[];
  readonly setRestoreFocus: (restore: boolean) => void;
  readonly submenuId: string | null;
  readonly narrow: boolean;
  readonly setSubmenuOpen: (id: string, open: boolean) => void;
}) {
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
              if (narrow && item.useMainMenuOnNarrowScreen) {
                return (
                  <DropdownMenuItem
                    key={item.id}
                    closeOnClick={false}
                    onClick={() => {
                      setSubmenuOpen(item.id, true);
                    }}
                  >
                    <ComposerAddMenuRowLabel item={item} />
                    <ChevronRight
                      className="ml-auto text-muted-foreground"
                      aria-hidden="true"
                    />
                  </DropdownMenuItem>
                );
              }
              return (
                <ComposerAddSubmenu
                  key={item.id}
                  item={item}
                  open={submenuId === item.id}
                  onOpenChange={(open) => {
                    setSubmenuOpen(item.id, open);
                  }}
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
  const { triggerId } = signals;
  const open = useGet(signals.open$);
  const submenuId = useGet(signals.submenu$);
  const setOpen = useSet(signals.setOpen$);
  const setSubmenuOpen = useSet(signals.setSubmenuOpen$);
  const narrow = useMediaQuery("(max-width: 575px)");
  const responsiveSubmenu = groups.flat().find((item) => {
    return "submenu" in item && item.useMainMenuOnNarrowScreen;
  });
  const activePane =
    narrow && responsiveSubmenu?.id === submenuId ? responsiveSubmenu : null;
  const restoreFocus = useSet(signals.restoreFocus$);
  const setRestoreFocus = useSet(signals.setRestoreFocus$);
  const label = t(($) => {
    return $.chat.composer.add;
  });
  return (
    <DropdownMenu
      open={open}
      triggerId={triggerId}
      onOpenChange={(nextOpen) => {
        setOpen(nextOpen);
        if (nextOpen) {
          setRestoreFocus(true);
          onOpen?.();
        }
      }}
    >
      <DropdownMenuTrigger
        id={triggerId}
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
          activePane
            ? "w-64"
            : responsiveSubmenu
              ? "w-max min-w-56 max-w-72"
              : "w-56"
        }
        finalFocus={restoreFocus}
      >
        {activePane && "submenu" in activePane ? (
          <>
            <DropdownMenuItem
              closeOnClick={false}
              aria-label={t(($) => {
                return $.chat.composer.slashActions.back;
              })}
              onClick={() => {
                setSubmenuOpen(activePane.id, false);
              }}
            >
              <ChevronLeft
                className="text-muted-foreground"
                aria-hidden="true"
              />
              {activePane.label}
            </DropdownMenuItem>
            <DropdownMenuSeparator />
            {activePane.submenu}
          </>
        ) : (
          <ComposerAddMenuItems
            groups={groups}
            setRestoreFocus={setRestoreFocus}
            submenuId={submenuId}
            narrow={narrow}
            setSubmenuOpen={setSubmenuOpen}
          />
        )}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
