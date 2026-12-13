import { PrivateNetworkCredentials } from "./private-network-settings.tsx";
import { RemoteSecretInput } from "./remote-secret-input.tsx";
import type { ReactNode } from "react";
import { RemoteNetworkCredentialHelp } from "./remote-network-help.tsx";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Input, Checkbox } from "@okouai/ui";
import { TAILSCALE_CREDENTIAL_MAX_LENGTH } from "@okouai/api-contracts/validators/tailscale";
import type { TailscaleConfig } from "@okouai/api-contracts/contracts/tailscale";
import {
  mountTailscaleSecrets$,
  replaceTailscaleCredentials$,
  tailscaleReplaceCredentials$,
} from "../../signals/tailscale.ts";

export function TailscaleCredentials({
  compact = false,
  disabled = false,
}: { readonly compact?: boolean; readonly disabled?: boolean } = {}) {
  const { t } = useTranslation();
  const mount = useSet(mountTailscaleSecrets$);
  return (
    <fieldset ref={mount} className="grid min-w-0 gap-4">
      <div className="grid gap-2">
        <div className="flex items-center gap-1">
          <label
            htmlFor="tailscale-tailscaleClientId"
            className="text-sm font-medium text-foreground"
          >
            {t(($) => {
              return $.remoteNetworkGuide.clientId;
            })}
          </label>
          {!compact && <RemoteNetworkCredentialHelp provider="tailscale" />}
        </div>
        <RemoteSecretInput
          id="tailscale-tailscaleClientId"
          aria-describedby="tailscale-tailscaleClientId-help"
          name="tailscaleClientId"
          disabled={disabled}
          required
          maxLength={TAILSCALE_CREDENTIAL_MAX_LENGTH}
          pattern="[!-~]+"
          autoComplete="new-password"
          spellCheck={false}
        />
        <p
          id="tailscale-tailscaleClientId-help"
          className={compact ? "sr-only" : "text-xs text-muted-foreground"}
        >
          {t(
            ($) => {
              return $.remoteNetworkGuide.clientIdHelp;
            },
            { provider: "Tailscale" },
          )}
        </p>
      </div>
      <div className="grid gap-2">
        <label
          htmlFor="tailscale-tailscaleClientSecret"
          className="text-sm font-medium text-foreground"
        >
          {t(($) => {
            return $.remoteNetworkGuide.clientSecret;
          })}
        </label>
        <RemoteSecretInput
          id="tailscale-tailscaleClientSecret"
          aria-describedby="tailscale-tailscaleClientSecret-help"
          name="tailscaleClientSecret"
          disabled={disabled}
          required
          maxLength={TAILSCALE_CREDENTIAL_MAX_LENGTH}
          pattern="[!-~]+"
          autoComplete="new-password"
          spellCheck={false}
        />
        <p
          id="tailscale-tailscaleClientSecret-help"
          className={compact ? "sr-only" : "text-xs text-muted-foreground"}
        >
          {t(
            ($) => {
              return $.remoteNetworkGuide.clientSecretHelp;
            },
            { provider: "Tailscale" },
          )}
        </p>
      </div>
    </fieldset>
  );
}

export function TailscaleTags({
  config,
  disabled = false,
  hideLabel = false,
}: {
  readonly config: TailscaleConfig | null;
  readonly disabled?: boolean;
  readonly hideLabel?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div className="grid gap-2">
      <label className="grid gap-2">
        <span
          className={
            hideLabel ? "sr-only" : "text-sm font-medium text-foreground"
          }
        >
          {t(($) => {
            return $.remoteControlSetup.allowedTags;
          })}
        </span>
        <Input
          name="tailscaleTags"
          disabled={disabled}
          required
          maxLength={1200}
          defaultValue={config?.tags.join(", ") ?? "tag:okou"}
          aria-describedby="tailscale-tags-help"
        />
      </label>
      <span id="tailscale-tags-help" className="text-xs text-muted-foreground">
        {t(($) => {
          return $.remoteControlSetup.allowedTagsHelp;
        })}
      </span>
    </div>
  );
}

export function TailscaleFields({
  config,
  disabled,
  scopeField,
  standard = false,
}: {
  readonly config: TailscaleConfig | null;
  readonly disabled: boolean;
  readonly scopeField: ReactNode;
  readonly standard?: boolean;
}) {
  const { t } = useTranslation();
  const replace = useGet(tailscaleReplaceCredentials$);
  const setReplace = useSet(replaceTailscaleCredentials$);
  return (
    <div className={standard ? "grid min-w-0 gap-6" : "grid min-w-0 gap-4"}>
      <div className="contents">
        <div className="grid gap-2">
          <label className="grid gap-2">
            <span className="text-sm font-medium text-foreground">
              {t(($) => {
                return $.remoteNetworkScope.networkName;
              })}
            </span>
            <Input
              name="tailscaleName"
              placeholder={t(($) => {
                return $.remoteNetworkScope.networkNamePlaceholder;
              })}
              aria-describedby={standard ? undefined : "tailscale-name-help"}
              required
              pattern=".*\S.*"
              maxLength={128}
              defaultValue={config?.name}
            />
          </label>
          {!standard && (
            <p
              id="tailscale-name-help"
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
            <TailscaleCredentials />
          </PrivateNetworkCredentials>
        )}
        {config && !standard && (
          <label className="flex items-center gap-2 text-sm">
            <Checkbox
              checked={replace}
              disabled={disabled}
              onCheckedChange={(checked) => {
                return setReplace(checked === true);
              }}
            />
            {t(($) => {
              return $.tailscale.replace;
            })}
          </label>
        )}
        {(!config || (!standard && replace)) && <TailscaleCredentials />}
        {config && <TailscaleTags config={config} />}
        {!config && (
          <details>
            <summary className="cursor-default rounded-md py-1 text-sm text-muted-foreground hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring">
              {t(($) => {
                return $.remoteControlSetup.allowedTags;
              })}
            </summary>
            <div className="pt-3">
              <TailscaleTags config={config} />
            </div>
          </details>
        )}
      </div>
    </div>
  );
}
