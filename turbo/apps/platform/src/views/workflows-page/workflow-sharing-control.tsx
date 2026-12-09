import type {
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
  SegmentControl,
  SegmentControlItem,
  Skeleton,
} from "@okouai/ui";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Loader2 } from "lucide-react";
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
import { ShareRoleSelect } from "../okou-page/share-role-select.tsx";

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
  const org = useLastResolved(currentOrgInfo$);
  const access = useLastResolved(currentWorkflowAccess$);
  const loadable = useLoadable(currentWorkflowAccess$);
  const reload = useSet(reloadWorkflows$);
  const [operation, save] = useLoadableSet(changeWorkflowAccess$);
  const setConfirmOpen = useSet(setWorkflowDemoteConfirmOpen$);
  const saving = operation.state === "loading";
  if (loadable.state === "hasError") {
    return (
      <div className="flex min-h-24 items-center gap-2 text-xs text-muted-foreground">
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
    return <Skeleton className="h-24 w-64" />;
  }
  const workspaceLabel = t(($) => {
    return $.artifacts.people.workspace;
  });
  const saveAccess = (next: WorkflowAccessUpdate) => {
    detach(
      save({ workflowId: detail.id, access: next }, signal),
      Reason.DomCallback,
    );
  };
  return (
    <div className="flex min-h-24 flex-col gap-2">
      <SegmentControl
        aria-label={t(($) => {
          return $.artifacts.sharing.accessLabel;
        })}
        value={access.visibility}
        disabled={!access.canManage || saving}
        aria-busy={saving}
        onValueChange={(visibility) => {
          if (visibility === "private") {
            setConfirmOpen(true);
          } else if (visibility === "organization") {
            saveAccess({ visibility, organizationRole: "viewer" });
          }
        }}
        className="w-full"
      >
        <SegmentControlItem value="private">
          {t(($) => {
            return $.artifacts.sharing.onlyMeOption;
          })}
        </SegmentControlItem>
        <SegmentControlItem value="organization">
          {workspaceLabel}
        </SegmentControlItem>
      </SegmentControl>
      <div className="flex min-h-7 items-center justify-between gap-2 text-sm">
        {access.visibility === "organization" ? (
          <>
            <span className="min-w-0 truncate text-xs text-muted-foreground">
              {t(
                ($) => {
                  return $.artifacts.people.workspaceMembers;
                },
                {
                  organization: org?.name ?? workspaceLabel,
                },
              )}
            </span>
            <ShareRoleSelect
              label={workspaceLabel}
              value={access.organizationRole}
              disabled={!access.canManage || saving}
              onChange={(organizationRole) => {
                return saveAccess({
                  visibility: "organization",
                  organizationRole,
                });
              }}
            />
          </>
        ) : (
          <span className="text-xs text-muted-foreground">
            {t(($) => {
              return $.workflows.common.private;
            })}
          </span>
        )}
      </div>
      <div className="flex min-h-4 items-center justify-end" role="status">
        {saving && (
          <Loader2 size={12} className="animate-spin text-muted-foreground" />
        )}
      </div>
      <WorkflowPrivateConfirmation detail={detail} />
    </div>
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
