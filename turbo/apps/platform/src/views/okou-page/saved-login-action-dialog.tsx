import {
  Button,
  Dialog,
  DialogBody,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  Input,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { useLoadableSet } from "ccstate-react/experimental";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { SSH_DISPLAY_NAME_MAX_LENGTH } from "@okouai/api-contracts/validators/ssh-credentials";
import { VNC_DISPLAY_NAME_MAX_LENGTH } from "@okouai/api-contracts/validators/vnc-credentials";
import { localizedSshError } from "../../lib/ssh-error.ts";
import { localizedVncError } from "../../lib/vnc-error.ts";
import type {
  SavedLoginDraft,
  RemoteLoginProtocol,
} from "../../signals/remote-login.ts";
import {
  dismissPickedLogin$,
  mountSavedLoginForm$,
  savePickedLogin$,
} from "../../signals/saved-login-management.ts";
import { detach, Reason } from "../../signals/utils.ts";

function useSavedLoginMutation(protocol: RemoteLoginProtocol) {
  const { t } = useTranslation();
  const dismiss = useSet(dismissPickedLogin$);
  const [request, save] = useLoadableSet(savePickedLogin$);
  const busy = request.state === "loading";
  const result = request.state === "hasData" ? request.data : undefined;
  const uncertain = request.state === "hasError" || result?.status === 500;
  const locked =
    busy || uncertain || result?.status === 404 || result?.status === 409;
  const error = uncertain
    ? t(($) => {
        return $.remoteNetworkScope.scopeUncertain;
      })
    : result && result.status >= 400
      ? ((protocol === "ssh" ? localizedSshError : localizedVncError)(
          result.code ?? "",
        ) ??
        t(($) => {
          return protocol === "ssh"
            ? $.ssh.errors.invalidInput
            : $.vnc.errors.invalidInput;
        }))
      : null;
  return {
    save,
    busy,
    locked,
    error,
    dismiss: () => {
      dismiss(uncertain);
    },
  };
}

export function SavedLoginActionDialog({
  action,
  protocol,
  children,
  finalFocus,
}: {
  readonly action: SavedLoginDraft;
  readonly protocol: RemoteLoginProtocol;
  readonly children: ReactNode;
  readonly finalFocus: () => HTMLElement | null;
}) {
  const { t } = useTranslation();
  const mount = useSet(mountSavedLoginForm$);
  const pageSignal = useGet(pageSignal$);
  const { save, dismiss, busy, locked, error } =
    useSavedLoginMutation(protocol);
  const title = t(($) => {
    return action.kind === "create"
      ? protocol === "ssh"
        ? $.ssh.credential.add
        : $.vnc.credential.add
      : action.kind === "rename"
        ? $.remoteDevices.rename
        : $.remoteCredentials.delete;
  });
  return (
    <Dialog
      open
      onOpenChange={(open, details) => {
        if (!open) {
          if (busy) {
            details.cancel();
          } else {
            dismiss();
          }
        }
      }}
    >
      <DialogContent
        finalFocus={finalFocus}
        maxWidth="lg"
        contentClassName="flex flex-col"
      >
        <DialogHeader className="pr-7">
          <DialogTitle>{title}</DialogTitle>
          {action.kind !== "create" && (
            <DialogDescription>{action.credential.name}</DialogDescription>
          )}
        </DialogHeader>
        <form
          ref={mount}
          autoComplete="off"
          className="flex min-h-0 flex-col gap-4"
          onSubmit={(event) => {
            // A portalled dialog still bubbles submit to its React parent connection form.
            event.stopPropagation();
            event.preventDefault();
            if (!locked) {
              detach(save(event.currentTarget, pageSignal), Reason.DomCallback);
            }
          }}
        >
          <DialogBody className="grid gap-4">
            <fieldset disabled={locked} className="grid min-w-0 gap-4">
              {action.kind === "create" && children}
              {action.kind === "rename" && (
                <label className="grid gap-2 text-sm">
                  {t(($) => {
                    return protocol === "ssh"
                      ? $.ssh.credential.name
                      : $.vnc.credential.name;
                  })}
                  <Input
                    name="credentialName"
                    defaultValue={action.credential.name}
                    required
                    pattern=".*\S.*"
                    maxLength={
                      protocol === "ssh"
                        ? SSH_DISPLAY_NAME_MAX_LENGTH
                        : VNC_DISPLAY_NAME_MAX_LENGTH
                    }
                  />
                </label>
              )}
            </fieldset>
            {error && (
              <p role="alert" className="text-sm text-destructive">
                {error}
              </p>
            )}
          </DialogBody>
          <DialogFooter>
            <Button
              type="button"
              variant="outline"
              disabled={busy}
              onClick={() => {
                dismiss();
              }}
            >
              {t(($) => {
                return $.remoteDevices.cancel;
              })}
            </Button>
            <Button
              type="submit"
              variant={action.kind === "delete" ? "destructive" : "default"}
              disabled={locked}
            >
              {action.kind === "rename"
                ? t(($) => {
                    return $.projects.save;
                  })
                : title}
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}
