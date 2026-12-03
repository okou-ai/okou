import type { ReactNode, RefCallback } from "react";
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

function ComposerAddMenuItems({
  groups,
  setRestoreFocus,
  openAccountMenu,
  focusAccountSwitch,
}: {
  readonly groups: readonly ComposerAddMenuGroup[];
  readonly setRestoreFocus: (restore: boolean) => void;
  readonly openAccountMenu: (id: string) => void;
  readonly focusAccountSwitch: RefCallback<HTMLElement>;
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
              const split = item.split;
              if (split) {
                const showAccounts = () => {
                  openAccountMenu(item.id);
                };
                return (
                  <div
                    key={item.id}
                    role="presentation"
                    className="grid grid-cols-[minmax(0,1fr)_auto]"
                  >
                    <DropdownMenuItem
                      disabled={item.disabled}
                      closeOnClick={split.onSelect !== undefined}
                      onClick={split.onSelect ?? showAccounts}
                    >
                      <ComposerAddMenuRowLabel item={item} />
                    </DropdownMenuItem>
                    <DropdownMenuItem
                      disabled={item.disabled}
                      closeOnClick={false}
                      ref={focusAccountSwitch}
                      aria-label={split.label}
                      onClick={showAccounts}
                    >
                      <ChevronRight
                        className="text-muted-foreground"
                        aria-hidden="true"
                      />
                    </DropdownMenuItem>
                  </div>
                );
              }
              return (
                <DropdownMenuSub key={item.id}>
                  <DropdownMenuSubTrigger>
                    <ComposerAddMenuRowLabel item={item} />
                    <ChevronRight
                      className="ml-auto text-muted-foreground"
                      aria-hidden="true"
                    />
                  </DropdownMenuSubTrigger>
                  <DropdownMenuSubContent
                    aria-label={item.label}
                    className="w-64"
                  >
                    {item.submenu}
                  </DropdownMenuSubContent>
                </DropdownMenuSub>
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
  const accountMenuId = useGet(signals.accountMenuId$);
  const setAccountMenuId = useSet(signals.setAccountMenuId$);
  const focusAccountBack = useSet(signals.focusAccountBack$);
  const focusAccountSwitch = useSet(signals.focusAccountSwitch$);
  const splitItem = groups.flat().find((item) => {
    return "submenu" in item && item.split !== undefined;
  });
  const accountMenu =
    splitItem && splitItem.id === accountMenuId ? splitItem : null;
  const restoreFocus = useSet(signals.restoreFocus$);
  const setRestoreFocus = useSet(signals.setRestoreFocus$);
  const label = t(($) => {
    return $.chat.composer.add;
  });
  return (
    <DropdownMenu
      onOpenChange={(open) => {
        if (!open) {
          setAccountMenuId(null);
        }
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
          accountMenu
            ? "w-64"
            : splitItem
              ? "w-max min-w-56 max-w-[min(24rem,var(--available-width))]"
              : "w-56"
        }
        finalFocus={restoreFocus}
      >
        {accountMenu && "submenu" in accountMenu ? (
          <>
            <DropdownMenuItem
              ref={focusAccountBack}
              closeOnClick={false}
              aria-label={t(($) => {
                return $.chat.composer.slashActions.back;
              })}
              onClick={() => {
                setAccountMenuId(null, true);
              }}
            >
              <ChevronLeft
                className="text-muted-foreground"
                aria-hidden="true"
              />
            </DropdownMenuItem>
            <DropdownMenuSeparator />
            {accountMenu.submenu}
          </>
        ) : (
          <ComposerAddMenuItems
            groups={groups}
            setRestoreFocus={setRestoreFocus}
            openAccountMenu={setAccountMenuId}
            focusAccountSwitch={focusAccountSwitch}
          />
        )}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
