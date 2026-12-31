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
  Card,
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
    closePanelTab: t(($) => {
      return $.appShell.shortcutHelp.shortcuts.closePanelTab;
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

function ShortcutKeys({
  binding,
  selected = false,
}: {
  readonly binding: string;
  readonly selected?: boolean;
}) {
  const { t } = useTranslation();
  if (!binding) {
    return (
      <span className="text-muted-foreground">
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
              "h-6 min-w-6 rounded-md border px-1.5 shadow-sm",
              selected
                ? "border-primary/40 bg-primary/10 text-selected-foreground dark:border-primary/50 dark:bg-primary/15"
                : "border-border bg-card text-foreground",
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
  return (
    <Input
      readOnly
      disabled={saving}
      aria-label={record}
      aria-invalid={invalid}
      className="h-16 text-center text-lg font-medium"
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
        {error && (
          <p role="alert" className="text-sm text-destructive">
            {error}
          </p>
        )}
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
  const platform = useGet(editableShortcutPlatform$);
  const { enter, modEnter } = useSendKeyLabels();
  return (
    <div className="flex min-h-12 items-center gap-2 text-sm">
      <span className="mr-auto">{label}</span>
      <SegmentControl
        aria-label={label}
        size="sm"
        variant="plain"
        className={cn("shrink-0 gap-1", platform ? "mr-9" : "-mr-2")}
        value={current}
        disabled={disabled}
        onValueChange={onChange}
      >
        <SegmentControlItem
          className="px-2 data-checked:bg-transparent"
          value="enter"
          aria-label={enter}
        >
          <ShortcutKeys binding="enter" selected={current === "enter"} />
        </SegmentControlItem>
        <span aria-hidden="true" className="h-4 w-px bg-border" />
        <SegmentControlItem
          className="px-2 data-checked:bg-transparent"
          value="cmd-enter"
          aria-label={modEnter}
        >
          <ShortcutKeys
            binding="mod+enter"
            selected={current === "cmd-enter"}
          />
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
  const content = (
    <>
      <span className="mr-auto">{label}</span>
      {dirty && (
        <span className="flex items-center gap-1 text-xs text-muted-foreground">
          <span className="size-1.5 rounded-full bg-amber-500" />
          {changed}
        </span>
      )}
      <ShortcutKeys binding={binding} />
    </>
  );
  if (!platform) {
    return (
      <div className="flex min-h-12 items-center gap-2 text-sm">{content}</div>
    );
  }
  return (
    <div className="flex items-center gap-1 py-1">
      <button
        type="button"
        className="-ml-2 flex min-h-10 min-w-0 flex-1 items-center gap-2 rounded-lg px-2 text-left text-sm hover:bg-state-hover focus-visible:bg-state-hover"
        disabled={saving}
        onClick={() => {
          edit({ dialog: { action } });
        }}
      >
        {content}
      </button>
      <div className="size-8 shrink-0">
        {dirty && (
          <IconButton
            className="size-8 text-muted-foreground"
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
        "closePanelTab",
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
    <section className="flex flex-col gap-6">
      <div className="flex flex-wrap items-center justify-between gap-3">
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
        {platform && (
          <div className="flex items-center gap-2">
            <Button
              variant={modified ? "secondary" : "outline"}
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
              disabled={saving || !count}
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
        <p className="py-8 text-center text-sm text-muted-foreground">
          {t(($) => {
            return $.sidebar.noResults;
          })}
        </p>
      )}
      {groups.map(({ title, actions }) => {
        const rows = actions.filter((action) => {
          return visible.includes(action);
        });
        if (!rows.length) {
          return null;
        }
        return (
          <section key={title} className="flex flex-col gap-3">
            <h3 className="font-semibold">{title}</h3>
            <Card
              surface="composer"
              className="divide-y divide-border px-5 py-1"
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
            </Card>
          </section>
        );
      })}
      {platform && <ShortcutDialog platform={platform} />}
    </section>
  );
}
