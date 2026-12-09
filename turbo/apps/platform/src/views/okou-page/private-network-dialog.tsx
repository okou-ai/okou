import { useGet, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { ArrowRight, Check, ChevronRight, CircleHelp } from "lucide-react";
import {
  Button,
  Dialog,
  DialogBody,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  Input,
  Radio,
  RadioGroup,
} from "@okouai/ui";
import { ApiError } from "../../lib/api-error.ts";
import { localizedTailscaleError } from "../../lib/tailscale-error.ts";
import { localizedCloudflareAccessError } from "../../lib/cloudflare-access-error.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { connectPrivateNetworkDevice$ } from "../../signals/remote-control-setup.ts";
import { tailscaleSaveUncertain$ } from "../../signals/tailscale.ts";
import {
  cloudflareAccessConflict$,
  cloudflareAccessSaveMessage$,
  cloudflareAccessSaveUncertain$,
} from "../../signals/cloudflare-access.ts";
import {
  choosePrivateNetworkProvider$,
  privateNetworkInitialization$,
  discardPrivateNetwork$,
  keepPrivateNetworkEditing$,
  markPrivateNetworkDirty$,
  mountPrivateNetworkForm$,
  privateNetworkDiscard$,
  privateNetworkHelp$,
  privateNetworkProvider$,
  privateNetworkSaved$,
  requestPrivateNetworkClose$,
  savePrivateNetwork$,
  togglePrivateNetworkHelp$,
  updatePrivateNetworkTags$,
} from "../../signals/private-network-dialog.ts";
import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { AccessCredentialFields } from "./cloudflare-access.tsx";
import { TailscaleCredentials, TailscaleTags } from "./tailscale-fields.tsx";
import { RemoteNetworkScopeField } from "./remote-network-scope.tsx";
import { RemoteNetworkInlineGuide } from "./remote-network-help.tsx";
import {
  RemoteCancelButton,
  RemoteDialogFooter,
} from "./remote-form-footer.tsx";

function PrivateNetworkProvider({
  disabled,
  choose,
}: {
  readonly disabled: boolean;
  readonly choose: (provider: "tailscale" | "cloudflare") => void;
}) {
  const { t } = useTranslation();
  const provider = useGet(privateNetworkProvider$);
  return (
    <fieldset className="grid gap-2">
      <legend className="mb-2 text-sm font-medium text-foreground">
        {t(($) => {
          return $.connectors.catalog.remoteControl.type;
        })}
      </legend>
      <RadioGroup
        aria-label={t(($) => {
          return $.remoteControlSetup.networkProviderHelp;
        })}
        value={provider}
        disabled={disabled}
        className="grid gap-3 sm:grid-cols-2"
        onValueChange={(value) => {
          if (value === "tailscale" || value === "cloudflare") {
            choose(value);
          }
        }}
      >
        {(["tailscale", "cloudflare"] as const).map((value) => {
          return (
            <label
              key={value}
              className="flex cursor-default items-center gap-3 rounded-lg border border-control-border p-3 hover:bg-gray-50 has-data-checked:border-primary has-data-checked:bg-gray-50 has-data-disabled:opacity-50"
            >
              <Radio value={value} />
              <span className="text-sm font-medium">
                {t(($) => {
                  return value === "tailscale"
                    ? $.tailscale.title
                    : $.cloudflareAccess.title;
                })}
              </span>
            </label>
          );
        })}
      </RadioGroup>
    </fieldset>
  );
}

function PrivateNetworkFields({ disabled }: { readonly disabled: boolean }) {
  const { t } = useTranslation();
  const provider = useGet(privateNetworkProvider$);
  const help = useGet(privateNetworkHelp$);
  const toggle = useSet(togglePrivateNetworkHelp$);
  const updateTags = useSet(updatePrivateNetworkTags$);
  return (
    <div className="grid content-start gap-5">
      <label className="grid gap-2 text-sm font-medium">
        {t(($) => {
          return $.remoteNetworkScope.networkName;
        })}
        <Input
          name={provider === "tailscale" ? "tailscaleName" : "accessName"}
          required
          pattern=".*\S.*"
          maxLength={128}
          placeholder={t(($) => {
            return $.remoteNetworkScope.networkNamePlaceholder;
          })}
        />
      </label>
      <div className="overflow-hidden rounded-xl border border-divider bg-gray-50">
        <div className="flex items-center justify-between gap-3 px-3.5 py-2.5">
          <span className="text-sm font-medium text-foreground">
            {t(($) => {
              return provider === "tailscale"
                ? $.privateNetworkDialog.oauthCredentials
                : $.remoteNetworkGuide.serviceToken;
            })}
          </span>
          <Button
            type="button"
            variant="quiet"
            size="xs"
            className="text-brand-text hover:text-brand-text"
            aria-expanded={help.open}
            onClick={toggle}
          >
            <CircleHelp size={14} aria-hidden />
            {t(($) => {
              return help.open
                ? $.privateNetworkDialog.hideGuide
                : $.privateNetworkDialog.getCredentials;
            })}
          </Button>
        </div>
        <div className="border-t border-divider bg-card p-3.5">
          <fieldset
            hidden={provider !== "tailscale"}
            aria-label={t(($) => {
              return $.tailscale.title;
            })}
            disabled={disabled || provider !== "tailscale"}
          >
            <TailscaleCredentials
              compact
              disabled={disabled || provider !== "tailscale"}
            />
          </fieldset>
          <fieldset
            hidden={provider !== "cloudflare"}
            aria-label={t(($) => {
              return $.cloudflareAccess.title;
            })}
            disabled={disabled || provider !== "cloudflare"}
            className={provider === "cloudflare" ? "grid gap-4" : "hidden"}
          >
            <AccessCredentialFields
              compact
              disabled={disabled || provider !== "cloudflare"}
            />
            <p className="text-xs leading-5 text-muted-foreground">
              {t(($) => {
                return $.privateNetworkDialog.pasteHelp;
              })}
            </p>
          </fieldset>
        </div>
      </div>
      <RemoteNetworkScopeField
        provider={provider}
        config={null}
        disabled={disabled}
        compact
      />
      <fieldset
        hidden={provider !== "tailscale"}
        disabled={disabled || provider !== "tailscale"}
        onChange={(event) => {
          if (event.target instanceof HTMLInputElement) {
            updateTags(event.target.value);
          }
        }}
      >
        <details
          className="group overflow-hidden rounded-xl border border-divider bg-gray-50"
          onInvalidCapture={(event) => {
            // Reveal the field before native validation focuses and reports it.
            event.currentTarget.open = true;
          }}
        >
          <summary className="flex cursor-default list-none items-center gap-2 px-3.5 py-2.5 text-sm font-medium text-foreground hover:bg-state-hover [&::-webkit-details-marker]:hidden">
            {t(($) => {
              return $.remoteControlSetup.allowedTags;
            })}{" "}
            <span className="font-mono text-xs font-normal text-muted-foreground">
              {help.tags}
            </span>
            <ChevronRight
              size={14}
              className="ml-auto shrink-0 text-muted-foreground transition-transform group-open:rotate-90"
              aria-hidden
            />
          </summary>
          <div className="border-t border-divider bg-card p-3.5">
            <TailscaleTags
              config={null}
              disabled={disabled || provider !== "tailscale"}
              hideLabel
            />
          </div>
        </details>
      </fieldset>
    </div>
  );
}

function privateNetworkSaveErrorCode(error: unknown) {
  return error instanceof ApiError && error.status < 500
    ? error.code
    : "uncertain";
}

function usePrivateNetworkSaveState() {
  const { t } = useTranslation();
  const provider = useGet(privateNetworkProvider$);
  const tsUncertain = useGet(tailscaleSaveUncertain$);
  const cfUncertain = useGet(cloudflareAccessSaveUncertain$);
  const cfConflict = useGet(cloudflareAccessConflict$);
  const cfMessage = useGet(cloudflareAccessSaveMessage$);
  const [operation, save] = useLoadableSet(savePrivateNetwork$);
  const uncertain = provider === "tailscale" ? tsUncertain : cfUncertain;
  const error =
    operation.state === "hasError"
      ? privateNetworkSaveErrorCode(operation.error)
      : null;
  const message =
    uncertain || error === "uncertain"
      ? t(($) => {
          return provider === "tailscale"
            ? $.tailscale.uncertain
            : $.cloudflareAccess.saveUncertain;
        })
      : provider === "tailscale"
        ? error &&
          (localizedTailscaleError(error) ??
            t(($) => {
              return $.tailscale.failed;
            }))
        : (cfConflict || cfMessage || error) &&
          (localizedCloudflareAccessError(
            cfConflict ?? cfMessage ?? error ?? "",
          ) ??
            t(($) => {
              return $.cloudflareAccess.failed;
            }));
  return {
    busy: operation.state === "loading",
    blocked:
      uncertain ||
      (!!cfConflict && provider === "cloudflare") ||
      (!!error && error !== "invalid" && error !== "INVALID_INPUT"),
    message,
    save,
  };
}

function PrivateNetworkForm({
  submission,
}: {
  readonly submission: ReturnType<typeof usePrivateNetworkSaveState>;
}) {
  const { t } = useTranslation();
  const mount = useSet(mountPrivateNetworkForm$);
  const dirty = useSet(markPrivateNetworkDirty$);
  const close = useSet(requestPrivateNetworkClose$);
  const signal = useGet(pageSignal$);
  const provider = useGet(privateNetworkProvider$);
  const help = useGet(privateNetworkHelp$);
  const [changing, choose] = useLoadableSet(choosePrivateNetworkProvider$);
  const disabled =
    submission.busy || submission.blocked || changing.state === "loading";
  return (
    <form
      ref={mount}
      id="private-network-create"
      autoComplete="off"
      className="flex min-h-0 flex-col gap-5"
      aria-busy={submission.busy}
      onChange={dirty}
      onPaste={dirty}
      onSubmit={(event) => {
        event.preventDefault();
        if (!disabled) {
          detach(
            submission.save(event.currentTarget, signal),
            Reason.DomCallback,
          );
        }
      }}
    >
      <DialogBody className="-m-1 grid gap-5 p-1">
        <PrivateNetworkProvider
          disabled={disabled}
          choose={(value) => {
            detach(choose(value, signal), Reason.DomCallback);
          }}
        />
        <div
          className={
            help.open
              ? "grid items-start gap-6 md:grid-cols-[1fr_280px]"
              : "grid gap-5"
          }
        >
          <fieldset disabled={disabled} className="min-w-0">
            <PrivateNetworkFields disabled={disabled} />
          </fieldset>
          {help.open && (
            <RemoteNetworkInlineGuide provider={provider} tags={help.tags} />
          )}
        </div>
        {!submission.busy && submission.message && (
          <p role="alert" className="text-sm text-destructive">
            {submission.message}
          </p>
        )}
      </DialogBody>
      <RemoteDialogFooter>
        <RemoteCancelButton disabled={submission.busy} onClick={close} />
        <Button type="submit" pending={submission.busy} disabled={disabled}>
          {t(($) => {
            return $.remoteControlSetup.addNetwork;
          })}
        </Button>
      </RemoteDialogFooter>
    </form>
  );
}

function PrivateNetworkSaved() {
  const { t } = useTranslation();
  const saved = useGet(privateNetworkSaved$);
  const close = useSet(requestPrivateNetworkClose$);
  const connect = useSet(connectPrivateNetworkDevice$);
  if (!saved) {
    return null;
  }
  return (
    <>
      <DialogBody>
        <div className="overflow-hidden rounded-xl border border-divider bg-gray-50 text-sm">
          <div className="grid gap-1 px-4 py-3.5">
            <strong className="font-medium text-foreground">
              {saved.name}
            </strong>
            <span className="text-xs text-muted-foreground">
              {t(($) => {
                return saved.provider === "tailscale"
                  ? $.tailscale.title
                  : $.cloudflareAccess.title;
              })}{" "}
              ·{" "}
              {t(($) => {
                return saved.scope === "personal"
                  ? $.remoteNetworkScope.onlyMe
                  : $.remoteNetworkScope.members;
              })}
            </span>
          </div>
          <p className="border-t border-divider px-4 py-2.5 text-xs text-muted-foreground">
            {t(($) => {
              return $.privateNetworkDialog.notTested;
            })}
          </p>
        </div>
      </DialogBody>
      <RemoteDialogFooter>
        <Button variant="quiet" onClick={close}>
          {t(($) => {
            return $.privateNetworkDialog.done;
          })}
        </Button>
        <Button onClick={connect}>
          {t(($) => {
            return $.privateNetworkDialog.addDevice;
          })}
          <ArrowRight size={16} aria-hidden />
        </Button>
      </RemoteDialogFooter>
    </>
  );
}

function PrivateNetworkDiscardDialog() {
  const { t } = useTranslation();
  const open = useGet(privateNetworkDiscard$);
  const keep = useSet(keepPrivateNetworkEditing$);
  const discard = useSet(discardPrivateNetwork$);
  return (
    <Dialog
      open={open}
      onOpenChange={(next) => {
        if (!next) {
          keep();
        }
      }}
    >
      <DialogContent maxWidth="md" showCloseButton={false}>
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.privateNetworkDialog.discardTitle;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.privateNetworkDialog.discardHelp;
            })}
          </DialogDescription>
        </DialogHeader>
        <RemoteDialogFooter>
          <Button type="button" variant="quiet" onClick={keep}>
            {t(($) => {
              return $.remoteNetworkScope.keepEditing;
            })}
          </Button>
          <Button type="button" variant="destructive" onClick={discard}>
            {t(($) => {
              return $.privateNetworkDialog.discard;
            })}
          </Button>
        </RemoteDialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export function PrivateNetworkDialog() {
  const { t } = useTranslation();
  const help = useGet(privateNetworkHelp$);
  const saved = useGet(privateNetworkSaved$);
  const close = useSet(requestPrivateNetworkClose$);
  const initialization = useLoadable(privateNetworkInitialization$);
  const submission = usePrivateNetworkSaveState();
  return (
    <Dialog
      open
      onOpenChange={(open, details) => {
        if (!open) {
          if (submission.busy) {
            details.cancel();
          } else {
            close();
          }
        }
      }}
    >
      <DialogContent
        maxWidth={saved ? 480 : help.open ? 860 : 560}
        scrollable={false}
        contentClassName="flex flex-col gap-5"
      >
        <DialogHeader className="shrink-0 pr-7">
          <DialogTitle
            className={saved ? "flex items-center gap-2" : undefined}
          >
            {saved && (
              <Check
                size={18}
                className="shrink-0 text-brand-text"
                aria-hidden
              />
            )}
            {t(($) => {
              return saved
                ? $.privateNetworkDialog.saved
                : $.remoteControlSetup.addNetworkInline;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return saved
                ? $.privateNetworkDialog.savedHelp
                : $.privateNetworkDialog.description;
            })}
          </DialogDescription>
        </DialogHeader>
        {saved ? (
          <PrivateNetworkSaved />
        ) : initialization.state === "hasData" ? (
          <PrivateNetworkForm submission={submission} />
        ) : (
          <DialogBody>
            {initialization.state === "hasError" ? (
              <p role="alert" className="text-sm text-destructive">
                {t(($) => {
                  return $.remoteControlSetup.failedLoad;
                })}
              </p>
            ) : (
              <LoadingSkeleton
                variant="fields"
                count={2}
                label={t(($) => {
                  return $.remoteControlSetup.loading;
                })}
              />
            )}
          </DialogBody>
        )}
        <PrivateNetworkDiscardDialog />
      </DialogContent>
    </Dialog>
  );
}
