import { VncAuthenticationLabel } from "./vnc-authentication-label.tsx";
import { RemoteConnectionSummary } from "./remote-connection-summary.tsx";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { RemoteResourceConnectionMenu } from "./remote-device-connection-actions.tsx";
import { useTranslation } from "react-i18next";
import { Button } from "@okouai/ui";
import type { VncConnectionResponse } from "@okouai/api-contracts/contracts/vnc-connections";
import {
  vncAuthMethodForProfile,
  vncSshConnectionId,
  vncProfileForConnection,
  hasNativeVncRoute,
  type VncProfile,
} from "../../signals/vnc.ts";
import {
  openSshDialog$,
  sshConnections$,
  usesTailscaleNetwork,
} from "../../signals/ssh.ts";
import type { SshConnectionResponse } from "@okouai/api-contracts/contracts/ssh-connections";
import { isRsaAesProfile } from "../../signals/vnc-rsa-aes.ts";
import { useRsaAesProfileLabels } from "./vnc-rsa-aes-labels.ts";
import { isVncRsaAesAuthenticationOnly } from "@okouai/api-contracts/contracts/vnc-rsa-aes";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  VncClientCertificateWarning,
  VncX509NoneWarning,
} from "./vnc-fields.tsx";
import { VncHostWarning } from "./vnc-connection-status.tsx";
import { RemoteHostDefaultToggle } from "./remote-access-controls.tsx";
import { RemoteDisclosure } from "./remote-editor-frame.tsx";
import { VncNativeRoute } from "./vnc-native-route.tsx";

function isX509Security(
  security: VncConnectionResponse["security"],
): security is Extract<
  VncConnectionResponse["security"],
  {
    type:
      | "x509_none"
      | "x509_vnc"
      | "x509_plain"
      | "qemu_x509_sasl"
      | "qemu_x509_gssapi";
  }
> {
  return (
    security.type === "x509_none" ||
    security.type === "x509_vnc" ||
    security.type === "x509_plain" ||
    security.type === "qemu_x509_sasl" ||
    security.type === "qemu_x509_gssapi"
  );
}

function VncProfileLabel({ profile }: { readonly profile: VncProfile }) {
  const { t } = useTranslation();
  const rsaAesLabels = useRsaAesProfileLabels();
  if (isRsaAesProfile(profile)) {
    return rsaAesLabels[profile];
  }
  switch (profile) {
    case "client_certificate_none": {
      return t(($) => {
        return $.vnc.security.clientCertificateNone;
      });
    }
    case "client_certificate_vnc": {
      return t(($) => {
        return $.vnc.security.clientCertificateVnc;
      });
    }
    case "x509_none": {
      return t(($) => {
        return $.vnc.security.x509None;
      });
    }
    case "x509_vnc": {
      return t(($) => {
        return $.vnc.security.x509Vnc;
      });
    }
    case "x509_plain": {
      return t(($) => {
        return $.vnc.security.x509Plain;
      });
    }
    case "qemu_x509_sasl": {
      return t(($) => {
        return $.vnc.security.qemuX509Sasl;
      });
    }
    case "qemu_kerberos_ticket": {
      return t(($) => {
        return $.vnc.kerberos.ticket;
      });
    }
    case "qemu_kerberos_keytab": {
      return t(($) => {
        return $.vnc.kerberos.keytab;
      });
    }
    case "qemu_kerberos_password": {
      return t(($) => {
        return $.vnc.kerberos.password;
      });
    }
    case "apple_vnc_password": {
      return t(($) => {
        return $.vnc.security.appleVncPassword;
      });
    }
    case "apple_dh": {
      return t(($) => {
        return $.vnc.security.appleDh;
      });
    }
    case "apple_srp": {
      return t(($) => {
        return $.vnc.security.appleSrp;
      });
    }
    case "apple_rsa_srp": {
      return t(($) => {
        return $.vnc.security.appleRsaSrp;
      });
    }
  }
  void (profile satisfies never);
  return null;
}

function VncRebindWarning({
  tailscale,
  sshConnection,
}: {
  readonly tailscale: boolean;
  readonly sshConnection: SshConnectionResponse | null | undefined;
}) {
  const { t } = useTranslation();
  const open = useSet(openSshDialog$);
  const signal = useGet(pageSignal$);
  return (
    <div className="grid gap-3">
      <div
        role="alert"
        className="flex items-start gap-2.5 rounded-xl border border-divider bg-gray-50 px-3.5 py-2.5 text-sm leading-5 text-foreground"
      >
        <span>
          {t(($) => {
            return tailscale
              ? $.tailscale.vncRebind
              : $.vnc.transport.sshNeedsRebind;
          })}
        </span>
      </div>
      {sshConnection && (
        <Button
          type="button"
          variant="outline"
          className="justify-self-start"
          onClick={() => {
            return detach(
              open("edit", sshConnection, signal),
              Reason.DomCallback,
            );
          }}
        >
          {t(($) => {
            return $.tailscale.rebindAction;
          })}
        </Button>
      )}
    </div>
  );
}

function VncHostIdentity({
  connection,
}: {
  readonly connection: VncConnectionResponse;
}) {
  const { t } = useTranslation();
  const profile = vncProfileForConnection(connection);
  const certificateMethod =
    "clientCertificateAuthentication" in connection
      ? connection.clientCertificateAuthentication
      : undefined;
  return (
    <dl className="grid grid-cols-[minmax(6rem,auto)_minmax(0,1fr)] gap-x-6 gap-y-3 text-sm leading-relaxed sm:grid-cols-[7.25rem_minmax(0,1fr)]">
      {"credentialName" in connection && (
        <>
          <dt className="text-muted-foreground">
            {t(($) => {
              return $.remoteControlSetup.loginHeading;
            })}
          </dt>
          <dd className="min-w-0 break-words">{connection.credentialName}</dd>
        </>
      )}
      <dt className="text-muted-foreground">
        {t(($) => {
          return $.remoteControlSetup.vncLoginMethod;
        })}
      </dt>
      <dd className="min-w-0 break-words">
        <VncProfileLabel profile={profile} />
      </dd>
      <dt className="text-muted-foreground">
        {t(($) => {
          return $.vnc.credential.authentication;
        })}
      </dt>
      <dd className="min-w-0 break-words">
        <VncAuthenticationLabel
          method={certificateMethod ?? vncAuthMethodForProfile(profile)}
        />
      </dd>
      {isX509Security(connection.security) && (
        <>
          <dt className="text-muted-foreground">
            {t(($) => {
              return $.vnc.security.serverName;
            })}
          </dt>
          <dd className="min-w-0 break-all">
            {connection.security.serverName ?? connection.host}
          </dd>
          <dt className="text-muted-foreground">
            {t(($) => {
              return $.vnc.security.title;
            })}
          </dt>
          <dd className="min-w-0 break-words">
            {connection.security.trust.mode === "system"
              ? t(($) => {
                  return $.vnc.security.system;
                })
              : t(($) => {
                  return $.vnc.security.custom;
                })}
          </dd>
        </>
      )}
      {"serverKeySha256" in connection.security && (
        <>
          <dt className="text-muted-foreground">
            {t(($) => {
              return $.vnc.rsaAes.pin;
            })}
          </dt>
          <dd className="min-w-0 break-all font-mono text-xs leading-6">
            {connection.security.serverKeySha256}
          </dd>
        </>
      )}
    </dl>
  );
}

function VncHostProfileDetails({
  connection,
}: {
  readonly connection: VncConnectionResponse;
}) {
  const { t } = useTranslation();
  const certificateMethod =
    "clientCertificateAuthentication" in connection
      ? connection.clientCertificateAuthentication
      : undefined;
  return (
    <>
      <VncHostIdentity connection={connection} />
      {certificateMethod ? (
        <VncClientCertificateWarning />
      ) : connection.security.type === "x509_none" ? (
        <VncX509NoneWarning />
      ) : null}
      {"serverKeySha256" in connection.security && (
        <>
          <p className="text-sm text-muted-foreground">
            {t(($) => {
              return isVncRsaAesAuthenticationOnly(connection.security.type)
                ? hasNativeVncRoute(connection)
                  ? $.vnc.native.protectionHelp
                  : $.vnc.rsaAes.neHelp
                : $.vnc.rsaAes.fullHelp;
            })}
          </p>
        </>
      )}
    </>
  );
}

function VncHostRouteDetails({
  connection,
  sshConnection,
}: {
  readonly connection: VncConnectionResponse;
  readonly sshConnection: SshConnectionResponse | null | undefined;
}) {
  const { t } = useTranslation();
  const sshConnectionId = vncSshConnectionId(connection);
  return (
    <>
      {connection.transport?.type === "cloudflare_access" ||
      connection.transport?.type === "tailscale" ? (
        <VncNativeRoute transport={connection.transport} />
      ) : (
        <p className="text-sm text-muted-foreground">
          {sshConnectionId
            ? t(($) => {
                return $.vnc.transport.ssh;
              })
            : t(($) => {
                return $.vnc.transport.direct;
              })}
        </p>
      )}
      {sshConnectionId && (
        <p className="break-all text-sm">
          {t(($) => {
            return $.vnc.transport.via;
          })}{" "}
          {sshConnection?.displayName ??
            t(($) => {
              return $.vnc.transport.selectionUnavailable;
            })}
        </p>
      )}
      {connection.security.type === "qemu_x509_gssapi" &&
        connection.security.kdc && (
          <p className="break-all text-sm text-muted-foreground">
            {t(($) => {
              return $.vnc.kerberos.kdcRoute;
            })}
            : {connection.security.kdc.host}:{connection.security.kdc.port}
            <VncNativeRoute transport={connection.security.kdc.transport} />
          </p>
        )}
    </>
  );
}

function VncHostSecurity({
  connection,
}: {
  readonly connection: VncConnectionResponse;
}) {
  const { t } = useTranslation();
  return (
    <RemoteDisclosure
      summary={t(($) => {
        return $.remoteControlSetup.securityAndPermissions;
      })}
      bodyClassName="gap-5"
    >
      <VncHostProfileDetails connection={connection} />
      <RemoteHostDefaultToggle protocol="vnc" connectionId={connection.id} />
    </RemoteDisclosure>
  );
}

export function VncHostEditNotices({
  connection,
}: {
  readonly connection: VncConnectionResponse;
}) {
  const sshConnections = useLoadable(sshConnections$);
  const sshConnectionId = vncSshConnectionId(connection);
  const sshConnection =
    sshConnectionId !== null && sshConnections.state === "hasData"
      ? sshConnections.data?.find((candidate) => {
          return candidate.id === sshConnectionId;
        })
      : null;
  const sshTransport =
    sshConnection && "transport" in sshConnection
      ? sshConnection.transport
      : null;
  const needsSshRebind =
    typeof sshTransport === "object" &&
    sshTransport !== null &&
    "needsRebind" in sshTransport;
  const tailscale = usesTailscaleNetwork(sshConnection);
  return (
    <>
      {needsSshRebind && (
        <VncRebindWarning tailscale={tailscale} sshConnection={sshConnection} />
      )}
      <VncHostWarning
        connectionId={connection.id}
        generation={connection.generation}
        createdAt={connection.createdAt}
      />
    </>
  );
}

export function VncHostEditSecurity({
  connection,
}: {
  readonly connection: VncConnectionResponse;
}) {
  return (
    <div className="border-t border-divider pt-4">
      <VncHostSecurity connection={connection} />
    </div>
  );
}

export function VncHostCard({
  connection,
}: {
  readonly connection: VncConnectionResponse;
}) {
  const sshConnections = useLoadable(sshConnections$);
  const sshConnectionId = vncSshConnectionId(connection);
  const sshConnection =
    sshConnectionId !== null && sshConnections.state === "hasData"
      ? sshConnections.data?.find((candidate) => {
          return candidate.id === sshConnectionId;
        })
      : null;
  const sshTransport =
    sshConnection && "transport" in sshConnection
      ? sshConnection.transport
      : null;
  const needsSshRebind =
    typeof sshTransport === "object" &&
    sshTransport !== null &&
    "needsRebind" in sshTransport;
  const tailscale = usesTailscaleNetwork(sshConnection);
  return (
    <article className="grid gap-4">
      <RemoteConnectionSummary
        connection={connection}
        protocol="vnc"
        actions={
          <RemoteResourceConnectionMenu
            resource={{ kind: "vnc", connection }}
          />
        }
        route={
          <VncHostRouteDetails
            connection={connection}
            sshConnection={sshConnection}
          />
        }
      />
      {needsSshRebind && (
        <VncRebindWarning tailscale={tailscale} sshConnection={sshConnection} />
      )}
      <VncHostSecurity connection={connection} />
      <VncHostWarning
        connectionId={connection.id}
        generation={connection.generation}
        createdAt={connection.createdAt}
      />
    </article>
  );
}
