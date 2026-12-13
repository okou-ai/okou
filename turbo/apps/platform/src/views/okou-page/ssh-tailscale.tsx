import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import type { TailscaleConfig } from "@okouai/api-contracts/contracts/tailscale";
import {
  Select,
  SelectContent,
  SelectGroup,
  SelectItem,
  SelectLabel,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui";
import {
  chooseSshTailscaleConfig$,
  sshConnectionModeEditor$,
} from "../../signals/ssh.ts";
import { tailscaleConfigs$ } from "../../signals/tailscale.ts";
import { SshLoadError } from "./ssh-load-error.tsx";

function TailscaleConfigGroup({
  scope,
  configs,
}: {
  readonly scope: "personal" | "organization";
  readonly configs: readonly TailscaleConfig[];
}) {
  const { t } = useTranslation();
  const scoped = configs.filter((config) => {
    return config.scope === scope;
  });
  if (scope === "organization" && scoped.length === 0) {
    return null;
  }
  return (
    <SelectGroup>
      <SelectLabel>
        {scope === "personal"
          ? t(($) => {
              return $.cloudflareAccess.personal;
            })
          : t(($) => {
              return $.cloudflareAccess.organization;
            })}
      </SelectLabel>
      {scoped.map((config) => {
        return (
          <SelectItem key={config.id} value={config.id}>
            {config.name}
          </SelectItem>
        );
      })}
    </SelectGroup>
  );
}

export function TailscaleSelection({
  disabled,
}: {
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  const configs = useLoadable(tailscaleConfigs$);
  const available = configs.state === "hasData" ? configs.data : null;
  const editor = useGet(sshConnectionModeEditor$);
  const choose = useSet(chooseSshTailscaleConfig$);
  const items =
    configs.state === "hasData" && configs.data
      ? configs.data.map((config) => {
          return { value: config.id, label: config.name };
        })
      : [];
  return (
    <fieldset className="grid min-w-0 gap-4">
      {configs.state === "hasError" ? (
        <SshLoadError />
      ) : configs.state === "loading" ? (
        <LoadingSkeleton
          label={t(($) => {
            return $.tailscale.loading;
          })}
          variant="fields"
          count={1}
        />
      ) : (
        available && (
          <div className="grid gap-2">
            <label htmlFor="ssh-tailscale-config">
              {t(($) => {
                return $.remoteControlSetup.network;
              })}
            </label>
            <Select
              items={items}
              disabled={disabled}
              value={editor.tailscaleConfigId || null}
              onValueChange={(value, details) => {
                if (value === null) {
                  details.cancel();
                  return;
                }
                choose(value);
              }}
            >
              <SelectTrigger id="ssh-tailscale-config">
                <SelectValue
                  placeholder={t(($) => {
                    return $.tailscale.select;
                  })}
                />
              </SelectTrigger>
              <SelectContent>
                {(["personal", "organization"] as const).map((scope) => {
                  return (
                    <TailscaleConfigGroup
                      key={scope}
                      scope={scope}
                      configs={available}
                    />
                  );
                })}
              </SelectContent>
            </Select>
            {editor.tailscaleConfigId &&
              !available.some((config) => {
                return config.id === editor.tailscaleConfigId;
              }) && (
                <p role="alert" className="text-sm text-destructive">
                  {t(($) => {
                    return $.tailscale.missing;
                  })}
                </p>
              )}
          </div>
        )
      )}
      <p className="text-sm text-muted-foreground">
        {t(($) => {
          return available?.length === 0
            ? $.remoteControlSetup.networkManagementHelp
            : $.remoteConnectionHelp.tailscaleRoute;
        })}
      </p>
    </fieldset>
  );
}
