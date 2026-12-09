import {
  PrivateNetworkCredentials,
  PrivateNetworkSettingsFooter,
  usePrivateNetworkForm,
} from "./private-network-settings.tsx";
import { RemoteNetworkConnections } from "./remote-network-summary.tsx";
import { remoteFormVersion } from "../../signals/remote-form-draft.ts";
import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { RemoteSecretInput } from "./remote-secret-input.tsx";
import type { ReactNode, ClipboardEvent } from "react";
import {
  RemoteNetworkScopeField,
  RemoteNetworkScopeConfirmation,
} from "./remote-network-scope.tsx";
import {
  RemoteNetworkCredentialHelp,
  useRemoteNetworkSubmitLabel,
} from "./remote-network-help.tsx";
import { remoteNetworkScopeStatus$ } from "../../signals/remote-network-scope.ts";
import {
  RemoteEditorFrame,
  useRemoteNetworkEditorVisible,
} from "./remote-editor-frame.tsx";
import { PrivateNetworkHostReferences } from "./private-network-host-references.tsx";
import { CloudflareConnectorReferences } from "./cloudflare-connector-references.tsx";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  RemoteCancelButton,
  RemoteDialogFooter,
  RemoteFormFooter,
} from "./remote-form-footer.tsx";
import { useTranslation } from "react-i18next";
import {
  Button,
  Input,
  Checkbox,
  Dialog,
  DialogBody,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  LoadErrorRow,
} from "@okouai/ui";
import { CLOUDFLARE_ACCESS_TOKEN_MAX_LENGTH } from "@okouai/api-contracts/validators/cloudflare-access-credentials";
import type { CloudflareAccessConfig } from "@okouai/api-contracts/contracts/cloudflare-access";
import {
  acknowledgeCloudflareAccessDeletion$,
  closeCloudflareAccessDialog$,
  closeCloudflareAccessDeletion$,
  cloudflareAccessDeletionAcknowledged$,
  cloudflareAccessDeletionDialog$,
  cloudflareAccessDeletionError$,
  cloudflareAccessDeletionPreview$,
  cloudflareAccessConflict$,
  cloudflareAccessDialog$,
  cloudflareAccessReplaceToken$,
  cloudflareAccessSaveMessage$,
  cloudflareAccessSaveUncertain$,
  confirmCloudflareAccessDeletion$,
  mountCloudflareAccessForm$,
  replaceCloudflareAccessToken$,
  saveCloudflareAccess$,
  type CloudflareAccessDialogState,
} from "../../signals/cloudflare-access.ts";
import { localizedCloudflareAccessError } from "../../lib/cloudflare-access-error.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { PrivateNetworkAffectedMembers } from "./private-network-impact.tsx";

function CloudflareAccessConflictNotice() {
  const { t } = useTranslation();
  const conflict = useGet(cloudflareAccessConflict$);
  if (!conflict) {
    return null;
  }
  return (
    <p role="alert" className="text-sm text-destructive">
      {localizedCloudflareAccessError(conflict) ??
        t(($) => {
          return $.cloudflareAccess.failed;
        })}
    </p>
  );
}

export function CloudflareAccessLoadError() {
  const { t } = useTranslation();
  return (
    <LoadErrorRow
      message={t(($) => {
        return $.cloudflareAccess.loadFailed;
      })}
    />
  );
}

export function AccessImpact({
  config,
}: {
  readonly config: Pick<
    CloudflareAccessConfig,
    "sshHosts" | "vncHosts" | "customConnectors"
  >;
}) {
  return (
    <div className="grid gap-3">
      <PrivateNetworkHostReferences config={config} />
      <CloudflareConnectorReferences config={config} />
    </div>
  );
}

interface AccessCredentials {
  readonly clientId: string;
  readonly clientSecret: string;
}

function accessCredentialField(
  headerName: string,
): keyof AccessCredentials | null {
  switch (headerName.toLowerCase()) {
    case "cf-access-client-id": {
      return "clientId";
    }
    case "cf-access-client-secret": {
      return "clientSecret";
    }
    default: {
      return null;
    }
  }
}

function validAccessCredential(value: string): boolean {
  return (
    value.length <= CLOUDFLARE_ACCESS_TOKEN_MAX_LENGTH &&
    /^[\x21-\x7e]+$/u.test(value)
  );
}

function accessCredentialsFromClipboard(
  clipboard: string,
): AccessCredentials | null {
  const lines = clipboard.split(/\r\n|\n/u);
  if (lines.at(-1) === "") {
    lines.pop();
  }
  if (lines.length !== 2) {
    return null;
  }
  let clientId: string | undefined;
  let clientSecret: string | undefined;
  for (const line of lines) {
    const separator = line.indexOf(":");
    if (separator === -1) {
      return null;
    }
    const field = accessCredentialField(line.slice(0, separator));
    const value = line.slice(separator + 1).replace(/^[\t ]*/u, "");
    if (!field || !validAccessCredential(value)) {
      return null;
    }
    if (field === "clientId") {
      if (clientId !== undefined) {
        return null;
      }
      clientId = value;
    } else {
      if (clientSecret !== undefined) {
        return null;
      }
      clientSecret = value;
    }
  }
  if (clientId === undefined || clientSecret === undefined) {
    return null;
  }
  return {
    clientId,
    clientSecret,
  };
}

function accessCredentialInput(
  form: HTMLFormElement,
  name: keyof AccessCredentials,
): HTMLInputElement | null {
  const input = form.elements.namedItem(name);
  return input instanceof HTMLInputElement ? input : null;
}

function pasteAccessCredentials(event: ClipboardEvent<HTMLInputElement>) {
  const credentials = accessCredentialsFromClipboard(
    event.clipboardData.getData("text/plain"),
  );
  const form = event.currentTarget.form;
  if (!credentials || !form) {
    return;
  }
  const clientId = accessCredentialInput(form, "clientId");
  const clientSecret = accessCredentialInput(form, "clientSecret");
  if (!clientId || !clientSecret) {
    return;
  }
  event.preventDefault();
  clientId.value = credentials.clientId;
  clientSecret.value = credentials.clientSecret;
}

export function AccessCredentialFields({
  compact = false,
  disabled = false,
}: { readonly compact?: boolean; readonly disabled?: boolean } = {}) {
  const { t } = useTranslation();
  return (
    <>
      <div className="grid gap-2">
        <div className="flex items-center gap-1">
          <label
            htmlFor="cloudflare-clientId"
            className="text-sm font-medium text-foreground"
          >
            {t(($) => {
              return $.remoteNetworkGuide.clientId;
            })}
          </label>
          {!compact && <RemoteNetworkCredentialHelp provider="cloudflare" />}
        </div>
        <RemoteSecretInput
          id="cloudflare-clientId"
          aria-describedby="cloudflare-clientId-help"
          name="clientId"
          disabled={disabled}
          placeholder={t(($) => {
            return $.cloudflareAccess.clientIdPlaceholder;
          })}
          required
          pattern="[!-~]+"
          maxLength={CLOUDFLARE_ACCESS_TOKEN_MAX_LENGTH}
          autoComplete="new-password"
          spellCheck={false}
          onPaste={pasteAccessCredentials}
        />
        <p
          id="cloudflare-clientId-help"
          className={compact ? "sr-only" : "text-xs text-muted-foreground"}
        >
          {t(
            ($) => {
              return $.remoteNetworkGuide.clientIdHelp;
            },
            { provider: "Cloudflare" },
          )}
        </p>
      </div>
      <div className="grid gap-2">
        <label
          htmlFor="cloudflare-clientSecret"
          className="text-sm font-medium text-foreground"
        >
          {t(($) => {
            return $.remoteNetworkGuide.clientSecret;
          })}
        </label>
        <RemoteSecretInput
          id="cloudflare-clientSecret"
          aria-describedby="cloudflare-clientSecret-help"
          name="clientSecret"
          disabled={disabled}
          placeholder={t(($) => {
            return $.cloudflareAccess.clientSecretPlaceholder;
          })}
          required
          pattern="[!-~]+"
          maxLength={CLOUDFLARE_ACCESS_TOKEN_MAX_LENGTH}
          autoComplete="new-password"
          spellCheck={false}
          onPaste={pasteAccessCredentials}
        />
        <p
          id="cloudflare-clientSecret-help"
          className={compact ? "sr-only" : "text-xs text-muted-foreground"}
        >
          {t(
            ($) => {
              return $.remoteNetworkGuide.clientSecretHelp;
            },
            { provider: "Cloudflare" },
          )}
        </p>
      </div>
    </>
  );
}

function AccessFields({
  config,
  scopeField,
  standard = false,
}: {
  readonly config: CloudflareAccessConfig | null;
  readonly scopeField: ReactNode;
  readonly standard?: boolean;
}) {
  const { t } = useTranslation();
  const replace = useGet(cloudflareAccessReplaceToken$);
  const setReplace = useSet(replaceCloudflareAccessToken$);
  return (
    <>
      <div className="grid gap-2">
        <label className="grid gap-2">
          <span className="text-sm font-medium text-foreground">
            {t(($) => {
              return $.remoteNetworkScope.networkName;
            })}
          </span>
          <Input
            name="accessName"
            placeholder={t(($) => {
              return $.remoteNetworkScope.networkNamePlaceholder;
            })}
            aria-describedby={standard ? undefined : "cloudflare-name-help"}
            required
            pattern=".*\S.*"
            maxLength={128}
            defaultValue={config?.name}
          />
        </label>
        {!standard && (
          <p
            id="cloudflare-name-help"
            className="text-xs text-muted-foreground"
          >
            {t(($) => {
              return $.remoteNetworkScope.networkNameHelp;
            })}
          </p>
        )}
      </div>
      {scopeField}
      {config && standard && (
        <PrivateNetworkCredentials replacing={replace} onReplace={setReplace}>
          <AccessCredentialFields />
        </PrivateNetworkCredentials>
      )}
      {config && !standard && (
        <label className="flex items-center gap-2 text-sm">
          <Checkbox
            name="replaceToken"
            checked={replace}
            onCheckedChange={(checked) => {
              return setReplace(checked);
            }}
          />
          {t(($) => {
            return $.cloudflareAccess.replace;
          })}
        </label>
      )}
      {(!config || (!standard && replace)) && <AccessCredentialFields />}
    </>
  );
}

function useCloudflareAccessDialogCopy(
  kind: CloudflareAccessDialogState["kind"] | undefined,
) {
  const { t } = useTranslation();
  switch (kind) {
    case "create": {
      return {
        title: t(($) => {
          return $.remoteNetworkScope.addCloudflare;
        }),
        description: t(($) => {
          return $.remoteNetworkScope.scopeDescription;
        }),
      };
    }
    case "edit": {
      return {
        title: t(($) => {
          return $.cloudflareAccess.edit;
        }),
        description: null,
      };
    }
    case "delete": {
      return {
        title: t(($) => {
          return $.remoteControlSetup.deleteNetwork;
        }),
        description: t(($) => {
          return $.cloudflareAccess.deleteHelp;
        }),
      };
    }
    case undefined: {
      return { title: "", description: null };
    }
  }
}

function CloudflareAccessSaveNotice() {
  const { t } = useTranslation();
  const uncertain = useGet(cloudflareAccessSaveUncertain$);
  const message = useGet(cloudflareAccessSaveMessage$);
  if (!uncertain && !message) {
    return null;
  }
  return (
    <p role="alert" className="text-sm text-muted-foreground">
      {uncertain
        ? t(($) => {
            return $.cloudflareAccess.saveUncertain;
          })
        : (localizedCloudflareAccessError(message ?? "") ??
          t(($) => {
            return $.cloudflareAccess.invalidInput;
          }))}
    </p>
  );
}

function CloudflareAccessEditorFields({
  dialog,
  disabled,
  standard,
}: {
  readonly dialog: CloudflareAccessDialogState;
  readonly disabled: boolean;
  readonly standard: boolean;
}) {
  return (
    <>
      {dialog.kind !== "delete" && (
        <fieldset
          disabled={disabled}
          className={standard ? "grid min-w-0 gap-6" : "grid min-w-0 gap-4"}
        >
          <AccessFields
            config={dialog.config}
            standard={standard}
            scopeField={
              <RemoteNetworkScopeField
                provider="cloudflare"
                standard={standard}
                config={dialog.config}
                disabled={disabled}
              />
            }
          />
        </fieldset>
      )}
      {dialog.config &&
        (standard ? (
          <RemoteNetworkConnections
            config={dialog.config}
            standard
            showInUseNote
          />
        ) : (
          <AccessImpact config={dialog.config} />
        ))}
    </>
  );
}

export function CloudflareAccessDialog({
  inline = false,
  standard = false,
  onCancel,
  onBack,
  saveAction = saveCloudflareAccess$,
}: {
  readonly inline?: boolean;
  readonly standard?: boolean;
  readonly onCancel?: () => void;
  readonly onBack?: () => void;
  readonly saveAction?: typeof saveCloudflareAccess$;
} = {}) {
  const { t } = useTranslation();
  const dialog = useLastResolved(cloudflareAccessDialog$);
  const close = useSet(closeCloudflareAccessDialog$);
  const [saving, save] = useLoadableSet(saveAction);
  const mount = useSet(mountCloudflareAccessForm$);
  const signal = useGet(pageSignal$);
  const conflict = useGet(cloudflareAccessConflict$);
  const uncertain = useGet(cloudflareAccessSaveUncertain$);
  const { title, description } = useCloudflareAccessDialogCopy(dialog?.kind);
  const scopeStatus = useGet(remoteNetworkScopeStatus$);
  const isSaving = saving.state === "loading";
  const submitLabel = useRemoteNetworkSubmitLabel(dialog?.kind, isSaving);
  const ui = usePrivateNetworkForm({
    provider: "cloudflare",
    dialog,
    standard,
    inline,
    onCancel,
    close,
    mount,
    title,
    description,
  });
  const { settings } = ui;
  const visible = useRemoteNetworkEditorVisible(inline, dialog);
  if (!dialog || !visible) {
    return null;
  }
  const destructive = dialog.kind === "delete";
  const fieldsDisabled = isSaving || uncertain;
  const saveDisabled = fieldsDisabled || !!scopeStatus.error || !!conflict;
  return (
    <RemoteEditorFrame
      key={`${dialog.identity}:${dialog.kind}:${dialog.config?.id ?? "new"}`}
      {...ui.frame}
      formLayout
      busy={isSaving}
      onClose={ui.dismiss}
    >
      <form
        id="remote-network-cloudflare"
        data-draft-version={remoteFormVersion(dialog)}
        {...ui.form}
        data-network-provider="cloudflare"
        data-network-id={dialog.config?.id}
        data-network-scope={dialog.config?.scope}
        autoComplete="off"
        aria-busy={isSaving}
        onSubmit={(event) => {
          event.preventDefault();
          if (!saveDisabled) {
            detach(save(event.currentTarget, signal), Reason.DomCallback);
          }
        }}
      >
        <DialogBody className={ui.bodyClassName}>
          <CloudflareAccessEditorFields
            dialog={dialog}
            standard={settings}
            disabled={fieldsDisabled}
          />
          <CloudflareAccessConflictNotice />
          {!isSaving && <CloudflareAccessSaveNotice />}
          <RemoteNetworkScopeConfirmation
            busy={isSaving}
            provider="cloudflare"
            configId={dialog.config?.id}
          />
        </DialogBody>
        {settings && dialog.config ? (
          <PrivateNetworkSettingsFooter
            resource={{ kind: "cloudflare", config: dialog.config }}
            busy={isSaving}
            disabled={saveDisabled}
          />
        ) : (
          <RemoteFormFooter
            onBack={onBack}
            onCancel={ui.dismiss}
            cancelLabel={t(($) => {
              return $.cloudflareAccess.cancel;
            })}
            cancelDisabled={isSaving}
            submitDisabled={saveDisabled}
            destructive={destructive}
            submitLabel={submitLabel}
          />
        )}
      </form>
    </RemoteEditorFrame>
  );
}

function CloudflareAccessDeletionReview() {
  const { t } = useTranslation();
  const preview = useLoadable(cloudflareAccessDeletionPreview$);
  const impact = preview.state === "hasData" ? preview.data : null;
  return (
    <>
      {preview.state === "loading" && (
        <LoadingSkeleton
          label={t(($) => {
            return $.cloudflareAccess.loading;
          })}
          variant="text"
        />
      )}
      {preview.state === "hasError" && (
        <p role="alert" className="text-sm text-destructive">
          {t(($) => {
            return $.cloudflareAccess.loadFailed;
          })}
        </p>
      )}
      {preview.state === "hasData" && !impact && (
        <p role="alert" className="text-sm text-destructive">
          {t(($) => {
            return $.cloudflareAccess.missing;
          })}
        </p>
      )}
      {impact && impact.ownHostCount > 0 && (
        <p role="alert" className="text-sm text-destructive">
          {t(($) => {
            return $.vnc.native.inUse;
          })}
        </p>
      )}
    </>
  );
}

export function CloudflareAccessDeletionDialog({
  confirmAction = confirmCloudflareAccessDeletion$,
}: { readonly confirmAction?: typeof confirmCloudflareAccessDeletion$ } = {}) {
  const { t } = useTranslation();
  const dialog = useLoadable(cloudflareAccessDeletionDialog$);
  const preview = useLoadable(cloudflareAccessDeletionPreview$);
  const acknowledged = useGet(cloudflareAccessDeletionAcknowledged$);
  const acknowledge = useSet(acknowledgeCloudflareAccessDeletion$);
  const error = useGet(cloudflareAccessDeletionError$);
  const close = useSet(closeCloudflareAccessDeletion$);
  const [saving, confirm] = useLoadableSet(confirmAction);
  const signal = useGet(pageSignal$);
  const current = dialog.state === "hasData" ? dialog.data : null;
  if (!current) {
    return null;
  }
  const isSaving = saving.state === "loading";
  const impact = preview.state === "hasData" ? preview.data : null;
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open && !isSaving) {
          close();
        }
      }}
    >
      <DialogContent
        maxWidth="md"
        showCloseButton={false}
        scrollable={false}
        contentClassName="flex flex-col"
      >
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.remoteControlSetup.deleteNetwork;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.cloudflareAccess.deleteHelp;
            })}
          </DialogDescription>
        </DialogHeader>
        <DialogBody className="grid gap-4">
          <p className="font-medium">{current.name}</p>
          <CloudflareAccessDeletionReview />
          {impact && impact.otherHostCount > 0 && (
            <div className="grid gap-3 rounded-lg border p-4 text-sm">
              <PrivateNetworkAffectedMembers preview={impact} />
              <label className="flex items-start gap-2">
                <Checkbox
                  checked={acknowledged === impact.impactSnapshot}
                  disabled={isSaving || !!error || impact.ownHostCount > 0}
                  onCheckedChange={(checked) => {
                    return acknowledge(checked ? impact.impactSnapshot : null);
                  }}
                />
                {t(($) => {
                  return $.vnc.native.impactConfirm;
                })}
              </label>
            </div>
          )}
          {error && (
            <p role="alert" className="text-sm text-destructive">
              {error === "uncertain"
                ? t(($) => {
                    return $.cloudflareAccess.deleteUncertain;
                  })
                : (localizedCloudflareAccessError(error) ??
                  t(($) => {
                    return $.cloudflareAccess.failed;
                  }))}
            </p>
          )}
        </DialogBody>
        <RemoteDialogFooter>
          <RemoteCancelButton disabled={isSaving} onClick={close} />
          {impact && !error && (
            <Button
              type="button"
              variant="destructive"
              disabled={
                isSaving ||
                impact.ownHostCount > 0 ||
                (impact.otherHostCount > 0 &&
                  acknowledged !== impact.impactSnapshot)
              }
              onClick={() => {
                return detach(confirm(impact, signal), Reason.DomCallback);
              }}
            >
              {t(($) => {
                return $.remoteControlSetup.deleteNetwork;
              })}
            </Button>
          )}
        </RemoteDialogFooter>
      </DialogContent>
    </Dialog>
  );
}
