import type {
  WorkflowAccess,
  WorkflowAccessUpdate,
  WorkflowDetailResponse,
} from "@okouai/api-contracts/contracts/workflows";
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuTrigger,
  Skeleton,
} from "@okouai/ui";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  ChevronDown,
  Eye,
  Loader2,
  LockKeyhole,
  Pencil,
  Users,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { currentOrgInfo$ } from "../../signals/auth.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  currentWorkflowAccess$,
  changeWorkflowAccess$,
} from "../../signals/workflows-page/workflow-sharing.ts";
import {
  workflowDemoteConfirmOpen$,
  setWorkflowDemoteConfirmOpen$,
  reloadWorkflows$,
} from "../../signals/workflows-page/workflows-signals.ts";
type WorkflowAccessChoice =
  "private" | WorkflowAccessUpdate["organizationRole"];

export function useWorkflowCanEdit(detail: WorkflowDetailResponse) {
  const access = useLastResolved(currentWorkflowAccess$);
  const loadable = useLoadable(currentWorkflowAccess$);
  if (loadable.state === "hasError") {
    return detail.canManage;
  }
  return access?.workflowId === detail.id ? access.canEdit : detail.canManage;
}

export function WorkflowSharingControl({
  detail,
}: {
  readonly detail: WorkflowDetailResponse;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const access = useLastResolved(currentWorkflowAccess$);
  const loadable = useLoadable(currentWorkflowAccess$);
  const reload = useSet(reloadWorkflows$);
  const [operation, save] = useLoadableSet(changeWorkflowAccess$);
  const setConfirmOpen = useSet(setWorkflowDemoteConfirmOpen$);
  const saving = operation.state === "loading";
  if (loadable.state === "hasError") {
    return (
      <div className="flex min-h-16 items-center gap-2 text-xs text-muted-foreground">
        <span>
          {t(($) => {
            return $.artifacts.sharing.loadFailed;
          })}
        </span>
        <Button
          variant="quiet"
          size="xs"
          onClick={() => {
            return reload();
          }}
        >
          {t(($) => {
            return $.artifacts.actions.retry;
          })}
        </Button>
      </div>
    );
  }
  if (!access || access.workflowId !== detail.id) {
    return (
      <div className="min-h-16">
        <Skeleton className="h-9 w-full" />
      </div>
    );
  }
  return (
    <div className="flex min-h-16 flex-col gap-2">
      <WorkflowAccessSelector
        access={access}
        saving={saving}
        disabled={!access.canManage || saving}
        onChange={(next) => {
          if (next === "private") {
            setConfirmOpen(true);
          } else {
            detach(
              save(
                {
                  workflowId: detail.id,
                  access: {
                    visibility: "organization",
                    organizationRole: next,
                  },
                },
                signal,
              ),
              Reason.DomCallback,
            );
          }
        }}
      />
      <p className="min-h-5 text-xs leading-5 text-muted-foreground">
        {access.canManage
          ? t(($) => {
              return $.workflows.detail.access.ownerHelp;
            })
          : t(($) => {
              return $.workflows.detail.access.sharedHelp;
            })}
      </p>
      <WorkflowPrivateConfirmation detail={detail} />
    </div>
  );
}

function useWorkflowAccessChoices() {
  const { t } = useTranslation();
  return [
    {
      value: "private",
      label: t(($) => {
        return $.artifacts.sharing.onlyMeOption;
      }),
      description: t(($) => {
        return $.workflows.detail.access.onlyMeHelp;
      }),
      Icon: LockKeyhole,
    },
    {
      value: "viewer",
      label: t(
        ($) => {
          return $.workflows.detail.access.workspaceRole;
        },
        {
          role: t(($) => {
            return $.artifacts.people.canView;
          }),
        },
      ),
      description: t(($) => {
        return $.workflows.detail.access.viewerHelp;
      }),
      Icon: Eye,
    },
    {
      value: "editor",
      label: t(
        ($) => {
          return $.workflows.detail.access.workspaceRole;
        },
        {
          role: t(($) => {
            return $.artifacts.people.canEdit;
          }),
        },
      ),
      description: t(($) => {
        return $.workflows.detail.access.editorHelp;
      }),
      Icon: Pencil,
    },
  ] as const;
}

function WorkflowAccessSelector({
  access,
  disabled,
  saving,
  onChange,
}: {
  readonly access: WorkflowAccess;
  readonly disabled: boolean;
  readonly saving: boolean;
  readonly onChange: (choice: WorkflowAccessChoice) => void;
}) {
  const { t } = useTranslation();
  const org = useLastResolved(currentOrgInfo$);
  const choices = useWorkflowAccessChoices();
  const workspaceLabel = t(($) => {
    return $.artifacts.people.workspace;
  });
  const value =
    access.visibility === "private" ? "private" : access.organizationRole;
  return (
    <DropdownMenu disabled={disabled}>
      <DropdownMenuTrigger
        aria-label={t(($) => {
          return $.workflows.detail.access.label;
        })}
        aria-description={
          choices.find((choice) => {
            return choice.value === value;
          })?.label
        }
        aria-busy={saving}
        render={
          <Button
            type="button"
            variant="outline"
            highlightWhenOpen
            className="w-full justify-start gap-2 text-left"
          />
        }
      >
        {access.visibility === "private" ? (
          <LockKeyhole aria-hidden />
        ) : (
          <Users aria-hidden />
        )}
        <span className="min-w-0 flex-1 truncate">
          {access.visibility === "private"
            ? t(($) => {
                return $.artifacts.sharing.onlyMeOption;
              })
            : t(
                ($) => {
                  return $.artifacts.people.workspaceMembers;
                },
                { organization: org?.name ?? workspaceLabel },
              )}
        </span>
        {access.visibility === "organization" && (
          <span className="shrink-0 text-xs text-muted-foreground">
            {access.organizationRole === "editor"
              ? t(($) => {
                  return $.artifacts.people.canEdit;
                })
              : t(($) => {
                  return $.artifacts.people.canView;
                })}
          </span>
        )}
        {saving ? (
          <Loader2 className="animate-spin text-muted-foreground" aria-hidden />
        ) : (
          <ChevronDown className="text-muted-foreground" aria-hidden />
        )}
      </DropdownMenuTrigger>
      <DropdownMenuContent
        align="end"
        className="w-[var(--anchor-width)]"
        aria-label={t(($) => {
          return $.workflows.detail.access.label;
        })}
      >
        <DropdownMenuRadioGroup
          value={value}
          onValueChange={(next: WorkflowAccessChoice) => {
            if (next === value) {
              return;
            }
            onChange(next);
          }}
        >
          {choices.map(({ value: choice, label, description, Icon }) => {
            return (
              <DropdownMenuRadioItem
                key={choice}
                value={choice}
                closeOnClick
                className="gap-3 py-2.5"
              >
                <Icon
                  aria-hidden
                  className="size-4 shrink-0 text-muted-foreground"
                />
                <span className="min-w-0 flex-1">
                  <span className="block text-sm">{label}</span>
                  <span className="block text-xs text-muted-foreground">
                    {description}
                  </span>
                </span>
                <DropdownMenuRadioItemIndicator />
              </DropdownMenuRadioItem>
            );
          })}
        </DropdownMenuRadioGroup>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function WorkflowPrivateConfirmation({
  detail,
}: {
  readonly detail: WorkflowDetailResponse;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const confirmOpen = useGet(workflowDemoteConfirmOpen$);
  const setConfirmOpen = useSet(setWorkflowDemoteConfirmOpen$);
  const [operation, save] = useLoadableSet(changeWorkflowAccess$);
  const saving = operation.state === "loading";
  return (
    <Dialog
      open={confirmOpen}
      onOpenChange={(open) => {
        if (!saving) {
          setConfirmOpen(open);
        }
      }}
    >
      <DialogContent>
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.workflows.detail.visibility.confirmTitle;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.workflows.detail.visibility.confirmDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        <p className="text-sm text-muted-foreground">
          {t(
            ($) => {
              return $.workflows.detail.visibility.workflowHidden;
            },
            {
              title: detail.displayName ?? detail.name,
            },
          )}
        </p>
        <DialogFooter>
          <Button
            variant="outline"
            disabled={saving}
            onClick={() => {
              return setConfirmOpen(false);
            }}
          >
            {t(($) => {
              return $.workflows.common.cancel;
            })}
          </Button>
          <Button
            disabled={saving}
            onClick={() => {
              detach(
                (async () => {
                  await save(
                    {
                      workflowId: detail.id,
                      access: {
                        visibility: "private",
                        organizationRole: "viewer",
                      },
                    },
                    signal,
                  );
                  setConfirmOpen(false);
                })(),
                Reason.DomCallback,
              );
            }}
          >
            {saving && <Loader2 size={14} className="animate-spin" />}
            {t(($) => {
              return $.workflows.detail.visibility.makePrivate;
            })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
