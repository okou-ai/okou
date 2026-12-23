import { ApiError } from "../../lib/api-error.ts";
import {
  Button,
  Checkbox,
  Dialog,
  DialogBody,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  Radio,
  RadioGroup,
  Skeleton,
} from "@okouai/ui";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import {
  changeSharing$,
  editSharing$,
  saveSharing$,
  sharingDraft$,
  sharingMembers$,
} from "../../signals/remote-sharing.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  RemoteCancelButton,
  RemoteDialogFooter,
} from "./remote-form-footer.tsx";

function MemberList({
  ids,
  disabled,
}: {
  readonly ids: readonly string[];
  readonly disabled: boolean;
}) {
  const members = useLoadable(sharingMembers$);
  const change = useSet(changeSharing$);
  const { t } = useTranslation();
  if (members.state === "loading") {
    return <Skeleton className="h-16 w-full" />;
  }
  if (members.state === "hasError") {
    return (
      <p role="alert">
        {t(($) => {
          return $.remoteDevices.loadFailed;
        })}
      </p>
    );
  }
  return (
    <div className="grid max-h-60 gap-2 overflow-y-auto pl-6">
      {members.data.map((member) => {
        return (
          <label
            key={member.userId}
            className="flex min-w-0 items-center gap-2 text-sm"
          >
            <Checkbox
              checked={ids.includes(member.userId)}
              disabled={
                disabled || (!ids.includes(member.userId) && ids.length >= 100)
              }
              onCheckedChange={(checked) => {
                change({ userId: member.userId, checked });
              }}
            />
            <span className="truncate">{member.email}</span>
          </label>
        );
      })}
    </div>
  );
}

export function RemoteSharingDialog() {
  const draft = useGet(sharingDraft$);
  const edit = useSet(editSharing$);
  const change = useSet(changeSharing$);
  const signal = useViewSignal();
  const [request, save] = useLoadableSet(saveSharing$);
  const { t } = useTranslation();
  if (!draft) {
    return null;
  }
  const pending = request.state === "loading";
  const choices = [
    [
      "private",
      t(($) => {
        return $.remoteDevices.onlyMe;
      }),
    ],
    [
      "organization",
      t(($) => {
        return $.remoteDevices.wholeOrganization;
      }),
    ],
    [
      "members",
      t(($) => {
        return $.remoteDevices.specificMembers;
      }),
    ],
  ] as const;
  return (
    <Dialog
      open
      onOpenChange={(open, details) => {
        if (pending) {
          details.cancel();
        } else if (!open) {
          edit(null);
        }
      }}
    >
      <DialogContent maxWidth="md">
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.remoteDevices.shareDevice;
            })}{" "}
            · {draft.name}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.remoteDevices.sharingHelp;
            })}
          </DialogDescription>
        </DialogHeader>
        <DialogBody className="grid gap-4">
          <RadioGroup
            className="grid gap-3"
            value={draft.scope}
            disabled={pending}
            onValueChange={(value) => {
              if (
                value === "members" ||
                value === "private" ||
                value === "organization"
              ) {
                change(value);
              }
            }}
          >
            {choices.map(([scope, label]) => {
              return (
                <label key={scope} className="flex items-center gap-2 text-sm">
                  <Radio value={scope} />
                  {label}
                </label>
              );
            })}
          </RadioGroup>
          {draft.scope === "members" && (
            <MemberList ids={draft.userIds} disabled={pending} />
          )}
          {request.state === "hasError" && (
            <p role="alert" className="text-sm text-destructive">
              {t(($) => {
                return request.error instanceof ApiError &&
                  request.error.code === "REVOCATION_PENDING"
                  ? $.remoteDevices.revocationPending
                  : $.remoteDevices.saveFailed;
              })}
            </p>
          )}
        </DialogBody>
        <RemoteDialogFooter>
          <DialogClose render={<RemoteCancelButton disabled={pending} />} />
          <Button
            pending={pending}
            disabled={draft.scope === "members" && !draft.userIds.length}
            onClick={() => {
              detach(save(signal), Reason.DomCallback);
            }}
          >
            {t(($) => {
              return $.remoteDevices.save;
            })}
          </Button>
        </RemoteDialogFooter>
      </DialogContent>
    </Dialog>
  );
}
