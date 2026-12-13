import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { isOrgAdmin$ } from "../../signals/org.ts";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import type { ReactNode } from "react";
import { searchParams$, updateSearchParams$ } from "../../signals/route.ts";
import {
  remoteResourceSearchParams,
  remoteNetworkConnections$,
  closeRemoteNetworkConnections$,
} from "../../signals/remote-resource-detail.ts";
import { privateNetworkHostCount } from "../../lib/private-network-references.ts";
import type { TailscaleConfig } from "@okouai/api-contracts/contracts/tailscale";
import type { ScopedCloudflareAccessConfig } from "@okouai/api-contracts/contracts/cloudflare-access";
import { useGet, useLastLoadable, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Network, Cloud, Link2 } from "lucide-react";
import {
  Button,
  Dialog,
  DialogBody,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogDescription,
  LoadErrorRow,
} from "@okouai/ui";
import { connectorsSearch$ } from "../../signals/okou-page/settings/connectors.ts";
import { RemoteDirectoryCard } from "./remote-directory-card.tsx";
import { nameCollator$ } from "../../signals/locale-formatters.ts";
import { sortByName } from "../../lib/remote-resource-order.ts";
import { tailscaleConfigs$ } from "../../signals/tailscale.ts";
import { cloudflareAccessConfigs$ } from "../../signals/cloudflare-access.ts";
import { NetworkActionsMenu } from "./remote-network-actions.tsx";
import { RemoteDialogFooter } from "./remote-form-footer.tsx";
import { RemoteNetworkConnections } from "./remote-network-summary.tsx";
import { mountPrivateNetworkPanel$ } from "../../signals/remote-management-realtime.ts";
import { TailscaleDialog } from "./tailscale-management.tsx";
import {
  CloudflareAccessDialog,
  CloudflareAccessLoadError,
  CloudflareAccessDeletionDialog,
} from "./cloudflare-access.tsx";

function DirectoryMessage({ children }: { readonly children: ReactNode }) {
  return (
    <p
      role="status"
      className="rounded-xl border border-dashed border-divider px-4 py-8 text-center text-sm text-muted-foreground"
    >
      {children}
    </p>
  );
}
function PrivateNetworkGroupRows({
  ts,
  cf,
}: {
  readonly ts: readonly TailscaleConfig[] | null;
  readonly cf: readonly ScopedCloudflareAccessConfig[] | null;
}) {
  const { t } = useTranslation();
  const collator = useGet(nameCollator$);
  const admin = useLoadable(isOrgAdmin$);
  const params = useGet(searchParams$);
  const updateParams = useSet(updateSearchParams$);
  const rows = [
    ...(ts ?? []).map((config) => {
      return {
        config,
        kind: "tailscale" as const,
        label: t(($) => {
          return $.tailscale.title;
        }),
      };
    }),
    ...(cf ?? []).map((config) => {
      return {
        config,
        kind: "cloudflare" as const,
        label: t(($) => {
          return $.cloudflareAccess.title;
        }),
      };
    }),
  ];
  return (
    <ul className="grid grid-cols-1 gap-3 @md:grid-cols-2 @2xl:grid-cols-3">
      {sortByName(rows, collator, ({ config, kind }) => {
        return { name: config.name, id: `${kind}:${config.id}` };
      }).map((row) => {
        const { config, kind, label } = row;
        const detailParams = remoteResourceSearchParams(
          params,
          kind,
          config.id,
        );
        const connections = new URLSearchParams(detailParams);
        connections.delete("remoteResource");
        connections.set("networkConnections", `${kind}:${config.id}`);
        const canManage =
          config.scope === "personal" ||
          (admin.state === "hasData" && admin.data);
        const count = privateNetworkHostCount(config);
        const countLabel = t(
          ($) => {
            return $.remoteNetworkScope.connectionCount;
          },
          { count },
        );
        return (
          <li key={`${kind}:${config.id}`} aria-label={config.name}>
            <RemoteDirectoryCard
              name={config.name}
              linkLabel={config.name}
              params={detailParams}
              icon={
                kind === "tailscale" ? (
                  <Network size={18} aria-hidden />
                ) : (
                  <Cloud size={18} aria-hidden />
                )
              }
              description={label}
              summary={
                <Button
                  variant="quiet"
                  size="xs"
                  className="relative z-20 -ml-2 gap-1.5 px-2 text-xs font-normal"
                  aria-label={`${config.name} · ${countLabel}`}
                  onClick={() => {
                    updateParams(connections);
                  }}
                >
                  <Link2 className="size-3.5" aria-hidden />
                  {countLabel}
                </Button>
              }
              actions={
                canManage ? (
                  <NetworkActionsMenu resource={row} includeEdit />
                ) : null
              }
            />
          </li>
        );
      })}
    </ul>
  );
}

function PrivateNetworkRows({
  ts,
  cf,
}: {
  readonly ts: readonly TailscaleConfig[] | null;
  readonly cf: readonly ScopedCloudflareAccessConfig[] | null;
}) {
  const { t } = useTranslation();
  const search = useGet(connectorsSearch$).trim().toLowerCase();
  const groupTitle = (scope: "personal" | "organization") => {
    return t(($) => {
      return scope === "personal"
        ? $.remoteNetworkScope.personalGroup
        : $.remoteNetworkScope.organizationGroup;
    });
  };
  const matches = (
    name: string,
    scope: "personal" | "organization",
    provider: string,
  ) => {
    return [name, groupTitle(scope), provider, scope].some((text) => {
      return text.toLowerCase().includes(search);
    });
  };
  const tailscale =
    ts?.filter((n) => {
      return matches(
        n.name,
        n.scope,
        t(($) => {
          return $.tailscale.title;
        }),
      );
    }) ?? [];
  const cloudflare =
    cf?.filter((n) => {
      return matches(
        n.name,
        n.scope,
        t(($) => {
          return $.cloudflareAccess.title;
        }),
      );
    }) ?? [];
  if (
    search &&
    !tailscale.length &&
    !cloudflare.length &&
    ts &&
    cf &&
    (ts.length || cf.length)
  ) {
    return (
      <DirectoryMessage>
        {t(($) => {
          return $.remoteNetworkScope.noMatches;
        })}
      </DirectoryMessage>
    );
  }
  return (
    <div className="grid gap-5">
      {(["personal", "organization"] as const).map((scope) => {
        const tsGroup = tailscale.filter((n) => {
          return n.scope === scope;
        });
        const cfGroup = cloudflare.filter((n) => {
          return n.scope === scope;
        });
        const count = tsGroup.length + cfGroup.length;
        if (!count) {
          return null;
        }
        return (
          <section
            key={scope}
            aria-label={groupTitle(scope)}
            className="grid gap-2"
          >
            <h2 className="flex items-center gap-1.5 text-xs font-medium text-muted-foreground">
              {groupTitle(scope)}
              <span className="text-xs font-normal tabular-nums text-muted-foreground/70">
                {count}
              </span>
            </h2>
            <PrivateNetworkGroupRows ts={tsGroup} cf={cfGroup} />
          </section>
        );
      })}
    </div>
  );
}

function PrivateNetworkConnectionsDialog({
  ts,
  cf,
}: {
  readonly ts: readonly TailscaleConfig[] | null;
  readonly cf: readonly ScopedCloudflareAccessConfig[] | null;
}) {
  const { t } = useTranslation();
  const selection = useGet(remoteNetworkConnections$);
  const close = useSet(closeRemoteNetworkConnections$);
  const config = (selection?.kind === "tailscale" ? ts : cf)?.find((item) => {
    return item.id === selection?.id;
  });
  if (!config) {
    return null;
  }
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) {
          close();
        }
      }}
    >
      <DialogContent
        maxWidth="md"
        scrollable={false}
        contentClassName="flex flex-col"
      >
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.remoteControlSetup.linkedConnections;
            })}
          </DialogTitle>
          <DialogDescription className="break-words text-sm">
            {config.name}
          </DialogDescription>
        </DialogHeader>
        <DialogBody>
          <RemoteNetworkConnections
            config={config}
            showHeading={false}
            standard
          />
        </DialogBody>
        <RemoteDialogFooter>
          <Button type="button" variant="secondary" onClick={close}>
            {t(($) => {
              return $.privateNetworkDialog.done;
            })}
          </Button>
        </RemoteDialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export function GuidedPrivateNetworkPanel({
  covered,
}: {
  readonly covered: boolean;
}) {
  const sessionKey = useGet(authenticatedSessionKey$);
  return sessionKey ? (
    <OwnerPrivateNetworkPanel key={sessionKey} covered={covered} />
  ) : null;
}

function OwnerPrivateNetworkPanel({ covered }: { readonly covered: boolean }) {
  const { t } = useTranslation();
  const mount = useSet(mountPrivateNetworkPanel$);
  const tailscale = useLastLoadable(tailscaleConfigs$);
  const access = useLastLoadable(cloudflareAccessConfigs$);
  const ts = tailscale.state === "hasData" ? tailscale.data : null;
  const cf = access.state === "hasData" ? access.data : null;
  const loading = access.state === "loading" || tailscale.state === "loading";
  const hasRows = Boolean(ts?.length || cf?.length);
  const empty = ts?.length === 0 && cf?.length === 0;
  return (
    <section
      ref={mount}
      aria-label={t(($) => {
        return $.remoteControlSetup.networkTitle;
      })}
      className="grid gap-6"
    >
      {loading && !hasRows && (
        <LoadingSkeleton
          variant="cards"
          count={2}
          label={t(($) => {
            return $.remoteControlSetup.loading;
          })}
        />
      )}
      {empty && (
        <DirectoryMessage>
          {t(($) => {
            return $.remoteControlSetup.networkEmptyTitle;
          })}
        </DirectoryMessage>
      )}
      {access.state === "hasError" && <CloudflareAccessLoadError />}
      {tailscale.state === "hasError" && (
        <LoadErrorRow
          message={t(($) => {
            return $.tailscale.loadFailed;
          })}
        />
      )}
      <PrivateNetworkRows ts={ts} cf={cf} />
      {!covered && <PrivateNetworkConnectionsDialog ts={ts} cf={cf} />}
      {!covered && (
        <>
          <TailscaleDialog />
          <CloudflareAccessDialog />
          <CloudflareAccessDeletionDialog />
        </>
      )}
    </section>
  );
}
