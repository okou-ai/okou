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
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  Skeleton,
} from "@okouai/ui";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Loader2, LockKeyhole, Users, type LucideIcon } from "lucide-react";
import { useTranslation } from "react-i18next";
import { i18n } from "../../i18n/index.ts";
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

type WorkflowAudience = WorkflowAccess["visibility"];
type WorkflowRole = WorkflowAccessUpdate["organizationRole"];

export function useWorkflowCanEdit(detail: WorkflowDetailResponse) {
  const access = useLastResolved(currentWorkflowAccess$);
  const loadable = useLoadable(currentWorkflowAccess$);
  if (loadable.state === "hasError") {
    return detail.canManage;
  }
  return access?.workflowId === detail.id ? access.canEdit : detail.canManage;
}

export function useWorkflowAccessDescription(detail: WorkflowDetailResponse) {
  const { t } = useTranslation();
  const access = useLastResolved(currentWorkflowAccess$);
  const canManage =
    access?.workflowId === detail.id ? access.canManage : detail.canManage;
  const baseHelp = t(($) => {
    return $.workflows.detail.access.help;
  });
  const roleHelp = canManage
    ? t(($) => {
        return $.workflows.detail.access.ownerHelp;
      })
    : t(($) => {
        return $.workflows.detail.access.sharedHelp;
      });
  return `${baseHelp} ${roleHelp}`;
}

function workflowAudienceOptions(
  orgLabel: string,
): readonly WorkflowAccessOption<WorkflowAudience>[] {
  return [
    {
      value: "private",
      label: i18n.t(($) => {
        return $.artifacts.sharing.onlyMeOption;
      }),
      description: i18n.t(($) => {
        return $.workflows.detail.access.onlyMeHelp;
      }),
      Icon: LockKeyhole,
    },
    {
      value: "organization",
      label: orgLabel,
      description: i18n.t(
        ($) => {
          return $.artifacts.people.workspaceMembers;
        },
        { organization: orgLabel },
      ),
      Icon: Users,
    },
  ];
}

function workflowRoleOptions(): readonly WorkflowAccessOption<WorkflowRole>[] {
  return [
    {
      value: "viewer",
      label: i18n.t(($) => {
        return $.artifacts.people.canView;
      }),
      description: i18n.t(($) => {
        return $.workflows.detail.access.viewerHelp;
      }),
    },
    {
      value: "editor",
      label: i18n.t(($) => {
        return $.artifacts.people.canEdit;
      }),
      description: i18n.t(($) => {
        return $.workflows.detail.access.editorHelp;
      }),
    },
  ];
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
  const org = useLastResolved(currentOrgInfo$);
  const reload = useSet(reloadWorkflows$);
  const [operation, save] = useLoadableSet(changeWorkflowAccess$);
  const setConfirmOpen = useSet(setWorkflowDemoteConfirmOpen$);
  const saving = operation.state === "loading";

  if (loadable.state === "hasError") {
    return (
      <div className="flex items-center gap-2 text-xs text-muted-foreground">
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
    return <Skeleton className="h-9 w-44" />;
  }

  const disabled = !access.canManage || saving;
  const orgLabel =
    org?.name ??
    t(($) => {
      return $.artifacts.people.workspace;
    });
  const saveOrganizationAccess = (organizationRole: WorkflowRole) => {
    detach(
      save(
        {
          workflowId: detail.id,
          access: {
            visibility: "organization",
            organizationRole,
          },
        },
        signal,
      ),
      Reason.DomCallback,
    );
  };

  return (
    <div className="flex flex-wrap items-center justify-end gap-2">
      <WorkflowAccessSelect<WorkflowAudience>
        value={access.visibility}
        disabled={disabled}
        saving={saving}
        ariaLabel={t(($) => {
          return $.workflows.detail.access.label;
        })}
        triggerClassName="w-auto min-w-0 max-w-full"
        options={workflowAudienceOptions(orgLabel)}
        onChange={(next) => {
          if (next === access.visibility) {
            return;
          }
          if (next === "private") {
            setConfirmOpen(true);
          } else {
            saveOrganizationAccess(access.organizationRole);
          }
        }}
      />
      {access.visibility === "organization" && (
        <WorkflowAccessSelect<WorkflowRole>
          value={access.organizationRole}
          disabled={disabled}
          ariaLabel={t(($) => {
            return $.artifacts.people.workspace;
          })}
          triggerClassName="w-auto shrink-0"
          options={workflowRoleOptions()}
          onChange={(next) => {
            if (next === access.organizationRole) {
              return;
            }
            saveOrganizationAccess(next);
          }}
        />
      )}
      <WorkflowPrivateConfirmation detail={detail} />
    </div>
  );
}

interface WorkflowAccessOption<T extends string> {
  readonly value: T;
  readonly label: string;
  readonly description: string;
  readonly Icon?: LucideIcon;
}

function WorkflowAccessSelect<T extends string>({
  value,
  options,
  ariaLabel,
  triggerClassName,
  disabled,
  saving = false,
  onChange,
}: {
  readonly value: T;
  readonly options: readonly WorkflowAccessOption<T>[];
  readonly ariaLabel: string;
  readonly triggerClassName: string;
  readonly disabled: boolean;
  readonly saving?: boolean;
  readonly onChange: (value: T) => void;
}) {
  const items = options.map(({ value: itemValue, label }) => {
    return { value: itemValue, label };
  });
  const current = options.find((option) => {
    return option.value === value;
  });
  const CurrentIcon = current?.Icon;

  return (
    <Select<T>
      items={items}
      disabled={disabled}
      value={value}
      onValueChange={(next) => {
        if (next) {
          onChange(next);
        }
      }}
    >
      <SelectTrigger
        aria-label={ariaLabel}
        aria-description={current?.description}
        aria-busy={saving || undefined}
        className={triggerClassName}
      >
        {saving ? (
          <Loader2
            size={16}
            aria-hidden="true"
            className="shrink-0 animate-spin text-muted-foreground"
          />
        ) : (
          CurrentIcon && (
            <CurrentIcon
              size={16}
              aria-hidden="true"
              className="shrink-0 text-muted-foreground"
            />
          )
        )}
        <SelectValue />
      </SelectTrigger>
      <SelectContent align="end" className="min-w-60">
        {options.map(({ value: itemValue, Icon, label, description }) => {
          const text = (
            <span className="min-w-0 flex-1">
              <span className="block text-sm leading-5">{label}</span>
              <span className="block text-xs leading-4 text-muted-foreground">
                {description}
              </span>
            </span>
          );
          return (
            <SelectItem
              key={itemValue}
              value={itemValue}
              label={label}
              aria-label={label}
              aria-description={description}
              className="items-start"
            >
              {Icon ? (
                <span className="flex items-start gap-2">
                  <Icon
                    size={16}
                    aria-hidden="true"
                    className="mt-0.5 shrink-0 text-muted-foreground"
                  />
                  {text}
                </span>
              ) : (
                text
              )}
            </SelectItem>
          );
        })}
      </SelectContent>
    </Select>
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
