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
import type { SshConnectionResponse } from "@okouai/api-contracts/contracts/ssh-connections";
import type { VncConnectionResponse } from "@okouai/api-contracts/contracts/vnc-connections";
import type { TailscaleConfig } from "@okouai/api-contracts/contracts/tailscale";
import type { ScopedCloudflareAccessConfig } from "@okouai/api-contracts/contracts/cloudflare-access";
import { useGet, useLastLoadable, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Network, Cloud, Terminal, Monitor, Link2 } from "lucide-react";
import {
  Button,
  Dialog,
  DialogBody,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogDescription,
  LoadErrorRow,
  Skeleton,
} from "@okouai/ui";
import { connectorsSearch$ } from "../../signals/okou-page/settings/connectors.ts";
import { RemoteDirectoryCard } from "./remote-directory-card.tsx";
import { sshConnections$, sshIdentity$ } from "../../signals/ssh.ts";
import { nameCollator$ } from "../../signals/locale-formatters.ts";
import { sortByName } from "../../lib/remote-resource-order.ts";
import { vncConnections$ } from "../../signals/vnc.ts";
import { tailscaleConfigs$ } from "../../signals/tailscale.ts";
import { cloudflareAccessConfigs$ } from "../../signals/cloudflare-access.ts";
import { SshDialog } from "./ssh-management.tsx";
import { VncDialog } from "./vnc-dialog.tsx";
import { SshLoadError } from "./ssh-load-error.tsx";
import { VncLoadError } from "./vnc-load-error.tsx";
import { NetworkActionsMenu } from "./remote-network-actions.tsx";
import { RemoteDialogFooter } from "./remote-form-footer.tsx";
import { RemoteNetworkConnections } from "./remote-network-summary.tsx";
import { RemoteHostDefaultToggle } from "./remote-access-controls.tsx";
import {
  mountPrivateNetworkPanel$,
  mountRemoteControlPanel$,
} from "../../signals/remote-management-realtime.ts";
import { TailscaleDialog } from "./tailscale-management.tsx";
import {
  CloudflareAccessDialog,
  CloudflareAccessLoadError,
  CloudflareAccessDeletionDialog,
} from "./cloudflare-access.tsx";

function RemoteConnectionRow({
  connection,
  protocol,
  children,
}: {
  readonly connection: { readonly id: string; readonly displayName: string };
  readonly protocol: "ssh" | "vnc";
  readonly children: ReactNode;
}) {
  const params = useGet(searchParams$);
  const detailParams = remoteResourceSearchParams(
    params,
    protocol,
    connection.id,
  );
  return (
    <li aria-label={connection.displayName}>
      <RemoteDirectoryCard
        name={connection.displayName}
        linkLabel={connection.displayName}
        params={detailParams}
        icon={
          protocol === "ssh" ? (
            <Terminal size={18} aria-hidden />
          ) : (
            <Monitor size={18} aria-hidden />
          )
        }
        description={<span className="break-all">{children}</span>}
        summary={
          <div className="relative z-20">
            <RemoteHostDefaultToggle
              protocol={protocol}
              connectionId={connection.id}
              inline
            />
          </div>
        }
        actions={null}
      />
    </li>
  );
}

function RemoteVncConnectionRow({
  connection,
  sshRows,
}: {
  readonly connection: VncConnectionResponse;
  readonly sshRows: readonly SshConnectionResponse[] | null;
}) {
  const { t } = useTranslation();
  return (
    <RemoteConnectionRow connection={connection} protocol="vnc">
      {t(($) => {
        return $.vnc.label;
      })}{" "}
      · {connection.host}:{connection.port} ·{" "}
      {connection.transport?.type === "ssh"
        ? `${t(($) => {
            return $.ssh.label;
          })} · ${
            sshRows?.find((host) => {
              return (
                connection.transport?.type === "ssh" &&
                host.id === connection.transport.connectionId
              );
            })?.displayName ?? connection.transport.connectionId
          }`
        : connection.transport?.type === "tailscale"
          ? t(($) => {
              return $.tailscale.title;
            })
          : connection.transport?.type === "cloudflare_access"
            ? t(($) => {
                return $.cloudflareAccess.title;
              })
            : t(($) => {
                return $.remoteControlSetup.direct;
              })}
    </RemoteConnectionRow>
  );
}

function RemoteConnectionRows({
  sshRows,
  vncRows,
  allSshRows,
  networkLabel,
}: {
  readonly sshRows: readonly SshConnectionResponse[] | null;
  readonly vncRows: readonly VncConnectionResponse[] | null;
  readonly allSshRows: readonly SshConnectionResponse[] | null;
  readonly networkLabel: (type: string, id: string | undefined) => string;
}) {
  const { t } = useTranslation();
  if (!sshRows?.length && !vncRows?.length) {
    return null;
  }
  return (
    <ul
      aria-label={t(($) => {
        return $.remoteControlSetup.title;
      })}
      className="grid grid-cols-1 gap-3 @md:grid-cols-2 @2xl:grid-cols-3"
    >
      {sshRows?.map((connection) => {
        return (
          <RemoteConnectionRow
            key={connection.id}
            connection={connection}
            protocol="ssh"
          >
            {t(($) => {
              return $.ssh.label;
            })}{" "}
            · {connection.username}@{connection.host}:{connection.port} ·{" "}
            {"transport" in connection
              ? networkLabel(
                  connection.transport.type,
                  "configId" in connection.transport
                    ? connection.transport.configId
                    : undefined,
                )
              : t(($) => {
                  return $.remoteControlSetup.direct;
                })}
          </RemoteConnectionRow>
        );
      })}
      {vncRows?.map((connection) => {
        return (
          <RemoteVncConnectionRow
            key={connection.id}
            connection={connection}
            sshRows={allSshRows}
          />
        );
      })}
    </ul>
  );
}

function RemoteConnectionSkeleton() {
  const { t } = useTranslation();
  return (
    <div
      role="status"
      aria-label={t(($) => {
        return $.remoteControlSetup.title;
      })}
      className="grid grid-cols-1 gap-3 @md:grid-cols-2 @2xl:grid-cols-3"
    >
      <span className="sr-only">
        {t(($) => {
          return $.remoteControlSetup.loading;
        })}
      </span>
      {[0, 1, 2].map((index) => {
        return <Skeleton key={index} className="h-28 w-full rounded-xl" />;
      })}
    </div>
  );
}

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

function RemoteConnectionDirectory() {
  const identity = useLoadable(sshIdentity$);
  if (identity.state !== "hasData" || !identity.data) {
    return null;
  }
  return <OwnerRemoteConnectionDirectory key={identity.data} />;
}

function filterConnections<
  T extends { readonly displayName: string; readonly host: string },
>(rows: readonly T[] | null, protocol: string, search: string) {
  return (
    rows?.filter((row) => {
      return [row.displayName, row.host, protocol].some((value) => {
        return value.toLowerCase().includes(search);
      });
    }) ?? null
  );
}

function useNetworkLabel() {
  const { t } = useTranslation();
  const tailscale = useLoadable(tailscaleConfigs$);
  const access = useLoadable(cloudflareAccessConfigs$);
  return (type: string, id: string | undefined) => {
    if (type === "direct") {
      return t(($) => {
        return $.remoteControlSetup.direct;
      });
    }
    const configs = type === "cloudflare_access" ? access : tailscale;
    const name =
      configs.state === "hasData"
        ? configs.data?.find((config) => {
            return config.id === id;
          })?.name
        : null;
    return (
      name ??
      (type === "cloudflare_access"
        ? t(($) => {
            return $.cloudflareAccess.title;
          })
        : t(($) => {
            return $.tailscale.title;
          }))
    );
  };
}

function anyConnections(...groups: readonly (readonly unknown[] | null)[]) {
  return groups.some((rows) => {
    return Boolean(rows?.length);
  });
}

function OwnerRemoteConnectionDirectory() {
  const { t } = useTranslation();
  const search = useGet(connectorsSearch$).trim().toLowerCase();
  const ssh = useLastLoadable(sshConnections$);
  const vnc = useLastLoadable(vncConnections$);
  const sshRows = ssh.state === "hasData" ? ssh.data : null;
  const vncRows = vnc.state === "hasData" ? vnc.data : null;
  const loading = ssh.state === "loading" || vnc.state === "loading";
  const hasRows = anyConnections(sshRows, vncRows);
  const empty = sshRows?.length === 0 && vncRows?.length === 0;
  const networkLabel = useNetworkLabel();
  const visibleSsh = filterConnections(sshRows, "SSH", search);
  const visibleVnc = filterConnections(vncRows, "VNC", search);
  const noMatches =
    !loading && hasRows && !anyConnections(visibleSsh, visibleVnc);
  return (
    <div className="grid gap-3">
      {loading && !hasRows && <RemoteConnectionSkeleton />}
      {empty && (
        <DirectoryMessage>
          {t(($) => {
            return $.remoteControlSetup.emptyTitle;
          })}
        </DirectoryMessage>
      )}
      {noMatches && (
        <DirectoryMessage>
          {t(($) => {
            return $.remoteDevices.noMatchingConnections;
          })}
        </DirectoryMessage>
      )}
      {ssh.state === "hasError" && <SshLoadError />}
      {vnc.state === "hasError" && <VncLoadError />}
      {ssh.state === "hasData" && !ssh.data && (
        <p>
          {t(($) => {
            return $.ssh.unavailable;
          })}
        </p>
      )}
      {vnc.state === "hasData" && !vnc.data && (
        <p>
          {t(($) => {
            return $.vnc.unavailable;
          })}
        </p>
      )}
      <RemoteConnectionRows
        sshRows={visibleSsh}
        vncRows={visibleVnc}
        allSshRows={sshRows}
        networkLabel={networkLabel}
      />
    </div>
  );
}
export function GuidedRemoteControlPanel({
  covered,
}: {
  readonly covered: boolean;
}) {
  const mount = useSet(mountRemoteControlPanel$);
  return (
    <div ref={mount} className="grid gap-6">
      <RemoteConnectionDirectory />
      {!covered && (
        <>
          <SshDialog />
          <VncDialog />
          <TailscaleDialog />
          <CloudflareAccessDialog />
        </>
      )}
    </div>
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
            className="grid gap-3"
          >
            <h2 className="flex items-center gap-1.5 text-sm font-medium text-muted-foreground">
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
