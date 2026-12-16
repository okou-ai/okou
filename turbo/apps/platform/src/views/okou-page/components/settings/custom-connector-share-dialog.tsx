import type { CustomConnectorResponse } from "@okouai/api-contracts/contracts/custom-connectors";
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  DialogFooter,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { LockKeyhole, Users, Eye, Pencil } from "lucide-react";
import { useTranslation } from "react-i18next";
import { currentOrgInfo$ } from "../../../../signals/auth.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import {
  changeCustomConnectorAccess$,
  closeCustomConnectorDialog$,
  saveCustomConnectorAccess$,
} from "../../../../signals/okou-page/settings/custom-connectors.ts";
import { AccessSelect } from "../../../components/access-select.tsx";

type Access = NonNullable<CustomConnectorResponse["access"]>;
function useWorkspaceName() {
  const { t } = useTranslation();
  return (
    useLastResolved(currentOrgInfo$)?.name ??
    t(($) => {
      return $.artifacts.people.workspace;
    })
  );
}

export function AccessBadge({
  access,
  roleOnly,
  onClick,
}: {
  readonly access: Access;
  readonly roleOnly?: boolean;
  readonly onClick: () => void;
}) {
  const { t } = useTranslation();
  const org = useWorkspaceName();
  const isPrivate = access.mode === "private";
  const editor = access.mode === "editor";
  const Icon = roleOnly
    ? editor
      ? Pencil
      : Eye
    : isPrivate
      ? LockKeyhole
      : Users;
  const role = editor
    ? t(($) => {
        return $.artifacts.people.canEdit;
      })
    : t(($) => {
        return $.artifacts.people.canView;
      });
  const audience = isPrivate
    ? t(($) => {
        return $.artifacts.sharing.onlyMeOption;
      })
    : org;
  const label = roleOnly ? role : audience;
  if (!access.owner) {
    return (
      <span
        role="img"
        aria-label={label}
        title={label}
        className="relative z-20 inline-flex size-7 shrink-0 items-center justify-center text-muted-foreground"
      >
        <Icon size={14} aria-hidden="true" />
      </span>
    );
  }
  return (
    <Button
      type="button"
      variant="ghost"
      size="icon"
      showTooltip
      aria-label={label}
      aria-haspopup="dialog"
      className="relative z-20 size-7 shrink-0 rounded-lg text-muted-foreground hover:bg-gray-50 hover:text-foreground"
      onClick={onClick}
    >
      <Icon size={14} aria-hidden="true" />
    </Button>
  );
}

function SharingControls({
  mode,
  originalMode,
  disabled,
}: {
  readonly mode: Access["mode"];
  readonly originalMode?: Access["mode"];
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  const org = useWorkspaceName();
  const isPrivate = mode === "private";
  const change = useSet(changeCustomConnectorAccess$);
  return (
    <div className="flex flex-wrap items-center gap-2">
      <span className="mr-auto text-sm font-medium">
        {t(($) => {
          return $.workflows.detail.access.label;
        })}
      </span>
      <AccessSelect<"private" | "organization">
        value={isPrivate ? "private" : "organization"}
        options={[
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
            value: "organization",
            label: org,
            description: t(
              ($) => {
                return $.artifacts.people.workspaceMembers;
              },
              {
                organization: org,
              },
            ),
            Icon: Users,
          },
        ]}
        ariaLabel={t(($) => {
          return $.workflows.detail.access.label;
        })}
        triggerClassName="w-auto min-w-0 max-w-full"
        disabled={disabled}
        onChange={(value) => {
          if (value === "private") {
            change("private");
          } else if (isPrivate) {
            change(originalMode === "editor" ? "editor" : "viewer");
          }
        }}
      />
      {!isPrivate && (
        <AccessSelect<"viewer" | "editor">
          value={mode}
          options={[
            {
              value: "viewer",
              label: t(($) => {
                return $.artifacts.people.canView;
              }),
              description: t(($) => {
                return $.connectors.custom.sharing.view;
              }),
            },
            {
              value: "editor",
              label: t(($) => {
                return $.artifacts.people.canEdit;
              }),
              description: t(($) => {
                return $.connectors.custom.sharing.edit;
              }),
            },
          ]}
          ariaLabel={t(($) => {
            return $.artifacts.people.workspace;
          })}
          triggerClassName="w-auto shrink-0"
          disabled={disabled}
          onChange={change}
        />
      )}
    </div>
  );
}

export function CustomConnectorShareDialog({
  connector,
  mode,
}: {
  readonly connector: CustomConnectorResponse;
  readonly mode: Access["mode"];
}) {
  const { t } = useTranslation();
  const close = useSet(closeCustomConnectorDialog$);
  const [operation, save] = useLoadableSet(saveCustomConnectorAccess$);
  const signal = useGet(pageSignal$);
  const saving = operation.state === "loading";
  const isPrivate = mode === "private";
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open && !saving) {
          close();
        }
      }}
    >
      <DialogContent
        maxWidth="md"
        closeLabel={t(($) => {
          return $.connectors.actions.close;
        })}
      >
        <DialogHeader>
          <DialogTitle className="break-words">
            {t(
              ($) => {
                return $.connectors.custom.sharing.title;
              },
              {
                connector: connector.displayName,
              },
            )}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.connectors.custom.sharing.help;
            })}
          </DialogDescription>
        </DialogHeader>
        <SharingControls
          mode={mode}
          disabled={saving}
          originalMode={connector.access?.mode}
        />
        {isPrivate && connector.access?.mode !== "private" && (
          <p className="text-xs text-muted-foreground">
            {t(($) => {
              return $.connectors.custom.sharing.revoke;
            })}
          </p>
        )}
        {operation.state === "hasError" && (
          <p role="alert" className="text-sm text-destructive">
            {t(($) => {
              return $.connectors.custom.sharing.failed;
            })}
          </p>
        )}
        <DialogFooter>
          <Button
            variant="outline"
            disabled={saving}
            onClick={() => {
              return close();
            }}
          >
            {t(($) => {
              return $.connectors.actions.cancel;
            })}
          </Button>
          <Button
            disabled={saving || mode === connector.access?.mode}
            onClick={() => {
              detach(save(signal), Reason.DomCallback);
            }}
          >
            {saving
              ? t(($) => {
                  return $.connectors.actions.savingEllipsis;
                })
              : t(($) => {
                  return $.connectors.actions.save;
                })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
