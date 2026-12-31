import {
  bindingSchema,
  installedShortcutDefaults,
  reservedShortcut,
  shortcutActions,
  shortcutConflict,
  type ShortcutAction,
  type ShortcutPlatform,
} from "@okouai/api-contracts/validators/keyboard-shortcuts";
import {
  Button,
  cn,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  getShortcutLabel,
  getShortcutParts,
  IconButton,
  Input,
  Kbd,
  KbdGroup,
  SegmentControl,
  SegmentControlItem,
} from "@okouai/ui";
import { useGet, useLoadableState, useSet } from "ccstate-react";
import { ListFilter, RotateCcw, Search } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  recordShortcut,
  shortcutSystemName,
} from "../../../../../lib/global-keyboard-shortcuts.ts";
import {
  editShortcuts$,
  saveShortcut$,
  shortcutSave$,
  shortcutEditor$,
} from "../../../../../signals/okou-page/settings/shortcut-editor.ts";
import {
  editableShortcutPlatform$,
  shortcutOverrides$,
  shortcuts$,
} from "../../../../../signals/okou-page/settings/user-preferences.ts";
import { pageSignal$ } from "../../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../../signals/utils.ts";
import { useSendModePreference } from "../send-mode-preference.tsx";
import { SETTINGS_ROW_DIVIDER, SettingsGroup } from "../settings-list.tsx";

type KeyboardAction = ShortcutAction | "sendMessage";

function useActionLabels(): Record<KeyboardAction, string> {
  const { t } = useTranslation();
  return {
    searchSidebar: t(($) => {
      return $.settings.shortcuts.sidebar;
    }),
    searchWorkspace: t(($) => {
      return $.appShell.sidebar.searchWorkspace;
    }),
    toggleChatList: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.toggleSidebar;
    }),
    toggleWorkspacePanel: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.togglePanel;
    }),
    switchToPreviousTab: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.switchToPreviousTab;
    }),
    switchToNextTab: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.switchToNextTab;
    }),
    switchToPreviousPanel: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.switchToPreviousPanel;
    }),
    switchToNextPanel: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.switchToNextPanel;
    }),
    showShortcuts: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.showShortcuts;
    }),
    sendMessage: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.sendMessage;
    }),
    newChat: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.newChat;
    }),
    copyLink: t(($) => {
      return $.chat.resources.copyLink;
    }),
    rename: t(($) => {
      return $.settings.shortcuts.rename;
    }),
    toggleChatPin: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.togglePin;
    }),
    toggleUnreadOnly: t(($) => {
      return $.settings.shortcuts.unread;
    }),
    toggleArchive: t(($) => {
      return $.settings.shortcuts.archive;
    }),
    newProject: t(($) => {
      return $.projects.create;
    }),
    collapseProject: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.collapseProject;
    }),
    expandProject: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.expandProject;
    }),
    moveChatPinUp: t(($) => {
      return $.chat.sidebar.movePinUp;
    }),
    moveChatPinDown: t(($) => {
      return $.chat.sidebar.movePinDown;
    }),
  };
}

/**
 * Every binding on this page is drawn here, so a key looks the same in a row,
 * in the send switch and in the recorder. `plain` drops the cap where the
 * control around it already is one.
 */
function ShortcutKeys({
  binding,
  variant = "cap",
}: {
  readonly binding: string;
  readonly variant?: "cap" | "plain" | "large";
}) {
  const { t } = useTranslation();
  if (!binding) {
    return (
      <span className="text-[13px] font-normal text-muted-foreground">
        {t(($) => {
          return $.settings.shortcuts.unassigned;
        })}
      </span>
    );
  }
  return (
    <KbdGroup>
      {getShortcutParts(binding).map((part) => {
        return (
          <Kbd
            key={part}
            className={cn(
              variant === "plain"
                ? "min-w-0 bg-transparent px-0 text-current"
                : "h-6 min-w-6 rounded-md border border-border bg-card px-1.5 text-foreground",
              variant === "large" && "h-8 min-w-8 rounded-lg px-2 text-sm",
            )}
          >
            {part.length === 1 || /^f[0-9]+$/u.test(part)
              ? part.toUpperCase()
              : part}
          </Kbd>
        );
      })}
    </KbdGroup>
  );
}

function ResetAllDialog() {
  const { t } = useTranslation();
  const edit = useSet(editShortcuts$);
  const signal = useGet(pageSignal$);
  const save = useSet(saveShortcut$);
  const saving = useLoadableState(shortcutSave$) === "loading";
  const close = () => {
    if (!saving) {
      edit({ dialog: null });
    }
  };
  const cancel = (
    <Button variant="outline" disabled={saving} onClick={close}>
      {t(($) => {
        return $.settings.shared.cancel;
      })}
    </Button>
  );
  const system = shortcutSystemName(useGet(editableShortcutPlatform$));
  return (
    <Dialog open onOpenChange={close}>
      <DialogContent maxWidth={440}>
        <DialogHeader>
          <DialogTitle>
            {t(
              ($) => {
                return $.settings.shortcuts.resetTitle;
              },
              { system },
            )}
          </DialogTitle>
          <DialogDescription>
            {t(
              ($) => {
                return $.settings.shortcuts.resetBody;
              },
              { system },
            )}
          </DialogDescription>
        </DialogHeader>
        <DialogFooter>
          {cancel}
          <Button
            disabled={saving}
            onClick={() => {
              detach(save("reset", signal), Reason.DomCallback);
            }}
          >
            {t(($) => {
              return $.settings.shortcuts.resetAll;
            })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
function ShortcutRecorder({
  action,
  platform,
  current,
  draft,
  saving,
  invalid,
}: {
  readonly action: ShortcutAction;
  readonly platform: ShortcutPlatform;
  readonly current: string;
  readonly draft: string | undefined;
  readonly saving: boolean;
  readonly invalid: boolean;
}) {
  const { t } = useTranslation();
  const edit = useSet(editShortcuts$);
  const record = t(($) => {
    return $.settings.shortcuts.record;
  });
  const shown = draft || current;
  return (
    <div className="relative">
      <Input
        readOnly
        disabled={saving}
        aria-label={record}
        aria-invalid={invalid}
        // The caps below show the value. The field keeps it for assistive
        // technology and takes the keys.
        className="h-20 rounded-surface-compact bg-muted/40 text-center text-transparent caret-transparent placeholder:text-transparent"
        value={draft ? getShortcutLabel(draft) : ""}
        placeholder={
          current
            ? getShortcutLabel(current)
            : t(($) => {
                return $.settings.shortcuts.unassigned;
              })
        }
        onKeyDown={(event) => {
          const key = event.nativeEvent;
          if (
            key.isComposing ||
            key.keyCode === 229 ||
            key.key === "Escape" ||
            key.key === "Tab"
          ) {
            return;
          }
          event.preventDefault();
          event.stopPropagation();
          if (
            !key.repeat &&
            !["Control", "Meta", "Alt", "Shift", "AltGraph"].includes(key.key)
          ) {
            edit({
              dialog: { action, draft: recordShortcut(key, platform) },
            });
          }
        }}
      />
      <span
        aria-hidden="true"
        className={cn(
          "pointer-events-none absolute inset-0 flex items-center justify-center motion-safe:transition-opacity motion-safe:duration-150",
          // The current keys wait quietly until new ones are pressed.
          !draft && "opacity-50",
        )}
      >
        <ShortcutKeys binding={shown} variant="large" />
      </span>
    </div>
  );
}

function ShortcutDialog({ platform }: { readonly platform: ShortcutPlatform }) {
  const { t } = useTranslation();
  const labels = useActionLabels();
  const { dialog } = useGet(shortcutEditor$);
  const edit = useSet(editShortcuts$);
  const overrides = useGet(shortcutOverrides$);
  const shortcuts = useGet(shortcuts$);
  const signal = useGet(pageSignal$);
  const save = useSet(saveShortcut$);
  const saving = useLoadableState(shortcutSave$) === "loading";
  if (!dialog) {
    return null;
  }
  const close = () => {
    if (!saving) {
      edit({ dialog: null });
    }
  };
  const cancel = (
    <Button variant="outline" disabled={saving} onClick={close}>
      {t(($) => {
        return $.settings.shared.cancel;
      })}
    </Button>
  );
  if (dialog === "reset") {
    return <ResetAllDialog />;
  }
  const { action, draft } = dialog;
  const current = shortcuts[action].binding;
  const conflict = draft && shortcutConflict(action, draft, overrides);
  const error = conflict
    ? t(
        ($) => {
          return $.settings.shortcuts.conflict;
        },
        { action: labels[conflict] },
      )
    : draft !== undefined &&
        (!bindingSchema.safeParse(draft).success ||
          reservedShortcut(platform, draft))
      ? t(($) => {
          return $.settings.shortcuts.invalid;
        })
      : null;
  const submit = (binding: string | null) => {
    detach(save({ action, binding }, signal), Reason.DomCallback);
  };
  const record = t(($) => {
    return $.settings.shortcuts.record;
  });
  return (
    <Dialog open onOpenChange={close}>
      <DialogContent maxWidth={440}>
        <DialogHeader>
          <DialogTitle>{labels[action]}</DialogTitle>
          <DialogDescription>{record}</DialogDescription>
        </DialogHeader>
        <ShortcutRecorder
          action={action}
          platform={platform}
          current={current}
          draft={draft}
          saving={saving}
          invalid={!!error}
        />
        <div className="min-h-5 text-[13px]">
          {error && (
            <p role="alert" className="text-destructive">
              {error}
            </p>
          )}
        </div>
        <DialogFooter>
          {current && (
            <Button
              variant="quiet"
              className="sm:mr-auto"
              disabled={saving}
              onClick={() => {
                submit(null);
              }}
            >
              {t(($) => {
                return $.settings.shortcuts.remove;
              })}
            </Button>
          )}
          {cancel}
          <Button
            disabled={saving || !!error || !draft || draft === current}
            onClick={() => {
              if (draft) {
                submit(draft);
              }
            }}
          >
            {t(($) => {
              return $.settings.shared.save;
            })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function useSendKeyLabels() {
  const { t } = useTranslation();
  const enter = t(($) => {
    return $.settings.preferences.send.enter;
  });
  const [modifier] = getShortcutParts("mod");
  return { enter, modEnter: modifier + " " + enter };
}

function SendMessageRow({ label }: { readonly label: string }) {
  const { current, disabled, onChange } = useSendModePreference();
  const { enter, modEnter } = useSendKeyLabels();
  return (
    <div
      className={cn(
        SETTINGS_ROW_DIVIDER,
        "flex min-h-12 items-center justify-between gap-3 py-2",
      )}
    >
      <span className="min-w-0 text-sm font-medium text-foreground">
        {label}
      </span>
      <SegmentControl
        indicator
        aria-label={label}
        size="sm"
        className="shrink-0"
        value={current}
        disabled={disabled}
        onValueChange={onChange}
      >
        <SegmentControlItem value="enter" aria-label={enter}>
          <ShortcutKeys binding="enter" variant="plain" />
        </SegmentControlItem>
        <SegmentControlItem value="cmd-enter" aria-label={modEnter}>
          <ShortcutKeys binding="mod+enter" variant="plain" />
        </SegmentControlItem>
      </SegmentControl>
    </div>
  );
}

function ShortcutRow({
  action,
  label,
  changed,
  saving,
  reset,
}: {
  readonly action: ShortcutAction;
  readonly label: string;
  readonly changed: string;
  readonly saving: boolean;
  readonly reset: () => void;
}) {
  const { t } = useTranslation();
  const shortcuts = useGet(shortcuts$);
  const overrides = useGet(shortcutOverrides$);
  const edit = useSet(editShortcuts$);
  const platform = useGet(editableShortcutPlatform$);
  const { binding } = shortcuts[action];
  const original = installedShortcutDefaults[action];
  const dirty = overrides[action] !== undefined;
  if (!platform) {
    return (
      <div
        className={cn(
          SETTINGS_ROW_DIVIDER,
          "flex min-h-12 items-center justify-between gap-3 py-2 text-sm font-medium text-foreground",
        )}
      >
        <span className="min-w-0">{label}</span>
        <ShortcutKeys binding={binding} />
      </div>
    );
  }
  return (
    <div className={SETTINGS_ROW_DIVIDER}>
      {/* The whole row records. It spans the three columns, so Reset can sit
          between the name and the keys as a control of its own. */}
      <div className="-mx-5 grid grid-cols-[minmax(0,1fr)_auto_auto] items-center gap-x-2">
        <button
          type="button"
          className="col-span-full row-start-1 grid min-h-12 grid-cols-subgrid items-center px-5 py-2 text-left text-sm outline-none transition-colors hover:bg-state-hover focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring"
          disabled={saving}
          onClick={() => {
            edit({ dialog: { action } });
          }}
        >
          <span className="flex min-w-0 items-center justify-between gap-3">
            <span className="min-w-0 font-medium text-foreground">{label}</span>
            {dirty && (
              <span className="shrink-0 text-[13px] text-muted-foreground @max-sm/settings:hidden">
                {changed}
              </span>
            )}
          </span>
          <span className="col-start-3 flex shrink-0 justify-end">
            <ShortcutKeys binding={binding} />
          </span>
        </button>
        {dirty && (
          <IconButton
            className="relative col-start-2 row-start-1 size-8 text-muted-foreground"
            disabled={saving}
            aria-label={t(
              ($) => {
                return $.settings.shortcuts.reset;
              },
              {
                action: label,
                binding: original
                  ? getShortcutLabel(original)
                  : t(($) => {
                      return $.settings.shortcuts.unassigned;
                    }),
              },
            )}
            onClick={reset}
          >
            <RotateCcw size={14} />
          </IconButton>
        )}
      </div>
    </div>
  );
}

function useShortcutGroups() {
  const { t } = useTranslation();
  const groups = [
    {
      title: t(($) => {
        return $.settings.shortcuts.navigation;
      }),
      actions: [
        "searchSidebar",
        "searchWorkspace",
        "toggleChatList",
        "toggleWorkspacePanel",
        "switchToPreviousTab",
        "switchToNextTab",
        "switchToPreviousPanel",
        "switchToNextPanel",
        "showShortcuts",
      ],
    },
    {
      title: t(($) => {
        return $.appShell.pwaNavigation.chats;
      }),
      actions: [
        "sendMessage",
        "newChat",
        "copyLink",
        "rename",
        "toggleChatPin",
        "toggleUnreadOnly",
        "toggleArchive",
      ],
    },
    {
      title: t(($) => {
        return $.projects.projects;
      }),
      actions: ["newProject", "collapseProject", "expandProject"],
    },
    {
      title: t(($) => {
        return $.chat.sidebar.pinned;
      }),
      actions: ["moveChatPinUp", "moveChatPinDown"],
    },
  ] satisfies { title: string; actions: KeyboardAction[] }[];
  return groups;
}

// Every editable action must appear in a settings group.
type GroupedAction = ReturnType<
  typeof useShortcutGroups
>[number]["actions"][number];

function useVisibleShortcuts(labels: Record<KeyboardAction, string>) {
  const platform = useGet(editableShortcutPlatform$);
  const { query, modified } = useGet(shortcutEditor$);
  const shortcuts = useGet(shortcuts$);
  const overrides = useGet(shortcutOverrides$);
  const search = query.trim().toLowerCase();
  const visible: GroupedAction[] = shortcutActions.filter((action) => {
    const { binding } = shortcuts[action];
    if (
      (!platform && !binding) ||
      (modified && overrides[action] === undefined)
    ) {
      return false;
    }
    const text = [labels[action], binding, getShortcutLabel(binding)].join(" ");
    return text.toLowerCase().includes(search);
  });
  const { modEnter } = useSendKeyLabels();
  const sendKeys = [
    labels.sendMessage,
    "mod+enter",
    modEnter,
    modEnter.replace(" ", "+"),
    getShortcutLabel("mod+enter"),
  ].join(" ");
  if (!modified && sendKeys.toLowerCase().includes(search)) {
    visible.push("sendMessage");
  }
  return visible;
}

export function ShortcutsSection() {
  const { t } = useTranslation();
  const platform = useGet(editableShortcutPlatform$);
  const { query, modified } = useGet(shortcutEditor$);
  const edit = useSet(editShortcuts$);
  const overrides = useGet(shortcutOverrides$);
  const signal = useGet(pageSignal$);
  const save = useSet(saveShortcut$);
  const saving = useLoadableState(shortcutSave$) === "loading";
  const count = Object.keys(overrides).length;
  const labels = useActionLabels();
  const search = t(($) => {
    return $.settings.shortcuts.search;
  });
  const changed = t(($) => {
    return $.settings.shortcuts.modified;
  });
  const groups = useShortcutGroups();
  const visible = useVisibleShortcuts(labels);
  return (
    <section className="flex flex-col gap-8">
      <div className="-mb-2 flex flex-wrap items-center justify-between gap-3">
        <div className="relative min-w-40 max-w-sm flex-1">
          <Search className="pointer-events-none absolute left-3 top-1/2 size-4 -translate-y-1/2 text-muted-foreground" />
          <Input
            type="search"
            className="pl-9"
            value={query}
            aria-label={search}
            placeholder={search}
            onChange={(event) => {
              edit({ query: event.target.value });
            }}
          />
        </div>
        {platform && (count > 0 || modified) && (
          <div className="flex min-w-0 flex-wrap items-center gap-1">
            <Button
              variant={modified ? "secondary" : "neutral"}
              className="px-3"
              aria-pressed={modified}
              onClick={() => {
                edit({ modified: !modified });
              }}
            >
              <ListFilter />
              {changed}
              {count > 0 && (
                <span className="tabular-nums text-muted-foreground">
                  {count}
                </span>
              )}
            </Button>
            <Button
              variant="quiet"
              className="px-3"
              disabled={saving}
              onClick={() => {
                edit({ dialog: "reset" });
              }}
            >
              <RotateCcw />
              {t(($) => {
                return $.settings.shortcuts.resetAll;
              })}
            </Button>
          </div>
        )}
      </div>
      {!visible.length && (
        <SettingsGroup>
          <p className="py-4 text-sm text-muted-foreground">
            {t(($) => {
              return $.sidebar.noResults;
            })}
          </p>
        </SettingsGroup>
      )}
      {groups.map(({ title, actions }) => {
        const rows = actions.filter((action) => {
          return visible.includes(action);
        });
        if (!rows.length) {
          return null;
        }
        return (
          <SettingsGroup
            key={title}
            title={title}
            surfaceClassName="overflow-hidden"
          >
            {rows.map((action) => {
              if (action === "sendMessage") {
                return <SendMessageRow key={action} label={labels[action]} />;
              }
              return (
                <ShortcutRow
                  key={action}
                  action={action}
                  label={labels[action]}
                  changed={changed}
                  saving={saving}
                  reset={() => {
                    const original = installedShortcutDefaults[action];
                    if (shortcutConflict(action, original, overrides)) {
                      edit({ dialog: { action, draft: original } });
                      return;
                    }
                    detach(
                      save({ action, binding: original }, signal),
                      Reason.DomCallback,
                    );
                  }}
                />
              );
            })}
          </SettingsGroup>
        );
      })}
      {platform && <ShortcutDialog platform={platform} />}
    </section>
  );
}
