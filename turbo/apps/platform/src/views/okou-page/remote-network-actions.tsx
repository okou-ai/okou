import type { ScopedCloudflareAccessConfig } from "@okouai/api-contracts/contracts/cloudflare-access";
import type { TailscaleConfig } from "@okouai/api-contracts/contracts/tailscale";
import { DropdownMenuItem, DropdownMenuSeparator } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { Pencil } from "lucide-react";
import { useTranslation } from "react-i18next";
import { privateNetworkHostCount } from "../../lib/private-network-references.ts";
import {
  openCloudflareAccessDeletion$,
  openCloudflareAccessDialog$,
} from "../../signals/cloudflare-access.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { openTailscaleDialog$ } from "../../signals/tailscale.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  RemoteActionsMenu,
  RemoteDeleteMenuItem,
} from "./remote-actions-menu.tsx";
import { RemoteEditButton } from "./remote-form-footer.tsx";

export type PrivateNetworkResource =
  | { readonly kind: "tailscale"; readonly config: TailscaleConfig }
  | {
      readonly kind: "cloudflare";
      readonly config: ScopedCloudflareAccessConfig;
    };

function useNetworkAction(resource: PrivateNetworkResource) {
  const signal = useGet(pageSignal$);
  const tailscale = useSet(openTailscaleDialog$);
  const cloudflare = useSet(openCloudflareAccessDialog$);
  const deleteOrgNetwork = useSet(openCloudflareAccessDeletion$);
  return (action: "edit" | "delete") => {
    const { kind, config } = resource;
    detach(
      kind === "tailscale"
        ? tailscale(action, config, signal)
        : action === "delete" && config.scope === "organization"
          ? deleteOrgNetwork(config, signal)
          : cloudflare(action, config, signal),
      Reason.DomCallback,
    );
  };
}

export function NetworkEditButton({
  resource,
}: {
  readonly resource: PrivateNetworkResource;
}) {
  const { t } = useTranslation();
  const open = useNetworkAction(resource);
  return (
    <RemoteEditButton
      aria-label={t(($) => {
        return $.remoteControlSetup.editNetwork;
      })}
      onClick={() => {
        return open("edit");
      }}
    />
  );
}

export function NetworkActionsMenu({
  resource,
  includeEdit = false,
}: {
  readonly resource: PrivateNetworkResource;
  readonly includeEdit?: boolean;
}) {
  const { t } = useTranslation();
  const open = useNetworkAction(resource);
  const { config, kind } = resource;
  const hasConnectors =
    kind === "cloudflare" && Boolean(config.customConnectors?.length);
  return (
    <RemoteActionsMenu name={config.name}>
      {includeEdit && (
        <>
          <DropdownMenuItem
            aria-label={t(($) => {
              return $.remoteControlSetup.editNetwork;
            })}
            onClick={() => {
              return open("edit");
            }}
          >
            <Pencil size={14} aria-hidden />
            {t(($) => {
              return $.connectors.actions.edit;
            })}
          </DropdownMenuItem>
          <DropdownMenuSeparator />
        </>
      )}
      <RemoteDeleteMenuItem
        label={t(($) => {
          return $.remoteControlSetup.deleteNetwork;
        })}
        disabled={privateNetworkHostCount(config) > 0 || hasConnectors}
        disabledReason={t(($) => {
          return hasConnectors ? $.cloudflareAccess.inUse : $.vnc.native.inUse;
        })}
        onClick={() => {
          return open("delete");
        }}
      />
    </RemoteActionsMenu>
  );
}
