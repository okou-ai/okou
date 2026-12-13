import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { AlertTriangle, Info } from "lucide-react";
import { RemoteSecretInput } from "./remote-secret-input.tsx";
import { RemoteCredentialReplacement } from "./remote-credential-card.tsx";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  useLastResolved,
  useGet,
  useLoadable,
  useLastLoadable,
  useSet,
} from "ccstate-react";
import { VncAuthenticationLabel } from "./vnc-authentication-label.tsx";
import {
  RemoteLoginPicker,
  RemoteSelectedLogin,
} from "./remote-login-controls.tsx";
import {
  remoteSetup$,
  chooseComputerScreenService$,
} from "../../signals/remote-control-setup.ts";
import {
  RemoteDisclosure,
  RemoteUsernameHelp,
} from "./remote-editor-frame.tsx";
import {
  RemoteAddressHelp,
  RemoteFieldHelp,
  VncPasswordHelp,
} from "./remote-field-help.tsx";
import { useTranslation } from "react-i18next";
import {
  cn,
  Button,
  Input,
  Textarea,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  Skeleton,
} from "@okouai/ui";
import {
  VNC_CA_BUNDLE_MAX_LENGTH,
  VNC_HOST_MAX_LENGTH,
} from "@okouai/api-contracts/contracts/vnc-transport";
import type { VncConnectionResponse } from "@okouai/api-contracts/contracts/vnc-connections";
import type { SshConnectionResponse } from "@okouai/api-contracts/contracts/ssh-connections";
import {
  VNC_DISPLAY_NAME_MAX_LENGTH,
  VNC_USERNAME_MAX_BYTES,
  VNC_USERNAME_PASSWORD_MAX_BYTES,
  APPLE_DH_FIELD_MAX_BYTES,
  APPLE_RSA_SRP_USERNAME_MAX_BYTES,
  VNC_CLIENT_CHAIN_PEM_MAX_LENGTH,
  VNC_CLIENT_KEY_PEM_MAX_LENGTH,
} from "@okouai/api-contracts/validators/vnc-credentials";
import type { VncCredentialResponse } from "@okouai/api-contracts/contracts/vnc-credentials";
import {
  editVncRsaPin$,
  importVncRsaKey$,
  chooseVncCredential$,
  chooseVncLoopbackHost$,
  editVncDestinationHost$,
  editVncServerName$,
  editVncCaBundle$,
  chooseVncProfile$,
  chooseVncSshConnection$,
  chooseVncTrust$,
  replaceVncAuthentication$,
  vncEditor$,
  vncDialog$,
  vncProfile$,
  vncTransport$,
  vncDestinationHost$,
  vncLoopbackHost$,
  vncTrust$,
  vncCaBundle$,
  vncAuthenticationReplacement$,
  vncCredentialSelection$,
  vncCredentials$,
  mountVncSecret$,
  mountVncCertificateSecret$,
  vncAuthMethodForProfile,
  vncCredentialMatchesProfile,
  requiresVncProtectiveRoute,
  type VncProfile,
} from "../../signals/vnc.ts";
import { sshConnections$ } from "../../signals/ssh.ts";
import {
  RSA_AES_PROFILES,
  isRsaAesProfile,
} from "../../signals/vnc-rsa-aes.ts";
import { rsaAesProfileLabels } from "./vnc-rsa-aes-labels.ts";
import {
  VNC_RSA_AES_FIELD_MAX_BYTES,
  VNC_RSA_PUBLIC_KEY_MAX_BYTES,
  isVncRsaAesAuthenticationOnly,
} from "@okouai/api-contracts/contracts/vnc-rsa-aes";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { isVncKerberosMethod } from "@okouai/api-contracts/contracts/vnc-kerberos";
import { VncNetworkFields } from "./vnc-network-fields.tsx";
import {
  KerberosCredentialInputs,
  kerberosProfileItems,
  useKerberosProfileItems,
} from "./vnc-kerberos-fields.tsx";

// Fast feedback for literal destinations; the API remains authoritative for
// canonicalization and all other host / route validation.
function isPrivateIpv4Literal(host: string): boolean {
  const parts = host.split(".");
  if (
    parts.length !== 4 ||
    !parts.every((part) => {
      return /^\d{1,3}$/u.test(part) && Number(part) <= 255;
    })
  ) {
    return false;
  }
  const first = Number(parts[0]);
  const second = Number(parts[1]);
  return (
    first === 0 ||
    first === 10 ||
    first === 127 ||
    (first === 100 && second >= 64 && second <= 127) ||
    (first === 169 && second === 254) ||
    (first === 172 && second >= 16 && second <= 31) ||
    (first === 192 && second === 168)
  );
}

export function isPrivateVncLiteral(host: string): boolean {
  // The API strips one terminal dot before classifying both IP versions.
  const value = host.endsWith(".") ? host.slice(0, -1) : host;
  if (isPrivateIpv4Literal(value)) {
    return true;
  }
  if (!value.includes(":")) {
    return false;
  }
  // Match the API's canonical IPv6 interpretation, including expanded and
  // IPv4-mapped forms; an invalid literal is left to form/API validation.
  const url = `http://[${value}]`;
  if (!URL.canParse(url)) {
    return false;
  }
  const address = new URL(url).hostname.slice(1, -1);
  if (address === "::" || address === "::1") {
    return true;
  }
  const first = Number.parseInt(address.split(":", 1)[0] ?? "", 16);
  if ((first & 0xfe_00) === 0xfc_00 || (first & 0xff_c0) === 0xfe_80) {
    return true;
  }
  const mapped = /^::ffff:([0-9a-f]{1,4}):([0-9a-f]{1,4})$/u.exec(address);
  if (!mapped?.[1] || !mapped[2]) {
    return false;
  }
  const high = Number.parseInt(mapped[1], 16);
  const low = Number.parseInt(mapped[2], 16);
  return isPrivateIpv4Literal(
    `${high >>> 8}.${high & 0xff}.${low >>> 8}.${low & 0xff}`,
  );
}

export function VncDisplayNameField({
  connection,
}: {
  readonly connection: VncConnectionResponse | null;
}) {
  const { t } = useTranslation();
  const setup = useGet(remoteSetup$);
  const destinationHost = useGet(vncDestinationHost$);
  if (!connection && setup?.fromComputer && setup.protocol === "vnc") {
    return (
      <RemoteDisclosure
        summary={t("remoteControlSetup.optionalName")}
        bodyClassName="gap-2"
      >
        <input type="hidden" name="displayName" />
        <Input
          name="connectionLabel"
          maxLength={VNC_DISPLAY_NAME_MAX_LENGTH}
          aria-label={t("remoteControlSetup.name")}
          aria-describedby="vnc-connection-name-help"
          placeholder={
            destinationHost || t("remoteControlSetup.namePlaceholder")
          }
        />
        <p
          id="vnc-connection-name-help"
          className="text-xs text-muted-foreground"
        >
          {t("remoteControlSetup.automaticNameHelp")}
        </p>
      </RemoteDisclosure>
    );
  }
  return (
    <label className="grid gap-2">
      <span className="text-sm font-medium text-foreground">
        {t("remoteControlSetup.name")}
      </span>
      <Input
        name="displayName"
        required
        maxLength={VNC_DISPLAY_NAME_MAX_LENGTH}
        defaultValue={connection?.displayName ?? ""}
        placeholder={t("remoteControlSetup.namePlaceholder")}
      />
      <span className="text-xs text-muted-foreground">
        {t("remoteControlSetup.nameHelp")}
      </span>
    </label>
  );
}

export function VncEndpointFields({
  connection,
}: {
  readonly connection: VncConnectionResponse | null;
}) {
  const { t } = useTranslation();
  const profile = useGet(vncProfile$);
  const transport = useGet(vncTransport$);
  const loopbackHost = useGet(vncLoopbackHost$);
  const destinationHost = useGet(vncDestinationHost$);
  const chooseLoopback = useSet(chooseVncLoopbackHost$);
  const editDestination = useSet(editVncDestinationHost$);
  const apple = requiresVncProtectiveRoute(profile) && transport === "ssh";
  const privateDirect =
    !apple && transport === "direct" && isPrivateVncLiteral(destinationHost);
  const loopbackItems = [
    { value: "127.0.0.1", label: "127.0.0.1" },
    { value: "::1", label: "::1" },
  ];
  return (
    <div className="grid gap-3">
      <div className="grid gap-4">
        {apple ? (
          <div className="grid min-w-0 gap-2 text-sm">
            <label
              htmlFor="vnc-loopback-host"
              className="text-sm font-medium text-foreground"
            >
              {t("remoteControlSetup.deviceAddress")}
            </label>
            <Select
              items={loopbackItems}
              value={loopbackHost}
              onValueChange={(value, details) => {
                if (value !== "127.0.0.1" && value !== "::1") {
                  details.cancel();
                  return;
                }
                chooseLoopback(value);
              }}
            >
              <SelectTrigger id="vnc-loopback-host">
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                {loopbackItems.map((item) => {
                  return (
                    <SelectItem key={item.value} value={item.value}>
                      {item.label}
                    </SelectItem>
                  );
                })}
              </SelectContent>
            </Select>
          </div>
        ) : (
          <div className="grid min-w-0 gap-2 text-sm">
            <div className="flex min-h-7 items-center gap-1">
              <label
                htmlFor="vnc-destination-host"
                className="text-sm font-medium text-foreground"
              >
                {t("remoteControlSetup.deviceAddress")}
              </label>
              <RemoteAddressHelp route={transport} />
            </div>
            <Input
              id="vnc-destination-host"
              name="host"
              required
              maxLength={VNC_HOST_MAX_LENGTH}
              value={destinationHost}
              onChange={(event) => {
                editDestination(event.currentTarget.value);
              }}
              placeholder={t("vnc.hostHint")}
              aria-describedby={
                privateDirect ? "vnc-direct-private-error" : undefined
              }
              aria-invalid={privateDirect}
            />
          </div>
        )}
        <VncPortSettings connection={connection} />
      </div>
      {privateDirect && (
        <p
          id="vnc-direct-private-error"
          role="alert"
          className="text-sm text-destructive"
        >
          {t("vnc.transport.privateDirectHelp")}
        </p>
      )}
    </div>
  );
}

function VncPortSettings({
  connection,
}: {
  readonly connection: VncConnectionResponse | null;
}) {
  const { t } = useTranslation();
  return (
    <RemoteDisclosure summary={t("remoteControlSetup.more")}>
      <VncPortField connection={connection} />
    </RemoteDisclosure>
  );
}

function VncPortField({
  connection,
}: {
  readonly connection: VncConnectionResponse | null;
}) {
  const { t } = useTranslation();
  const transport = useGet(vncTransport$);
  return (
    <label className="grid gap-2">
      <span className="text-sm font-medium text-foreground">
        {t("ssh.port")}
      </span>
      <Input
        key={transport}
        name="port"
        type="number"
        required
        min={1}
        max={65_535}
        defaultValue={
          transport === "cloudflare_access" ? 443 : (connection?.port ?? 5900)
        }
        readOnly={transport === "cloudflare_access"}
      />
    </label>
  );
}

export function VncClientCertificateWarning() {
  const { t } = useTranslation();
  return (
    <p
      role="alert"
      className="flex items-start gap-2.5 rounded-xl border border-divider bg-gray-50 px-3.5 py-2.5 text-sm leading-5 text-foreground"
    >
      <AlertTriangle
        size={15}
        className="mt-0.5 shrink-0 text-brand-text"
        aria-hidden
      />
      {t("vnc.security.clientCertificateHelp")}
    </p>
  );
}

export function VncX509NoneWarning() {
  const { t } = useTranslation();
  return (
    <p
      role="alert"
      className="flex items-start gap-2.5 rounded-xl border border-divider bg-gray-50 px-3.5 py-2.5 text-sm leading-5 text-foreground"
    >
      <AlertTriangle
        size={15}
        className="mt-0.5 shrink-0 text-brand-text"
        aria-hidden
      />
      {t("vnc.security.x509NoneHelp")}
    </p>
  );
}

function VncSecurityProfileHelp({ profile }: { readonly profile: VncProfile }) {
  const { t } = useTranslation();
  const transport = useGet(vncTransport$);
  if (
    requiresVncProtectiveRoute(profile) &&
    (transport === "cloudflare_access" || transport === "tailscale")
  ) {
    return (
      <div className="grid gap-2 text-sm text-muted-foreground">
        <p role="alert">{t("vnc.native.protectionHelp")}</p>
        {!isRsaAesProfile(profile) && <p>{t("vnc.native.macHelp")}</p>}
      </div>
    );
  }
  if (isRsaAesProfile(profile)) {
    return (
      <p
        role={
          isVncRsaAesAuthenticationOnly(RSA_AES_PROFILES[profile].type)
            ? "alert"
            : undefined
        }
        className="text-sm text-muted-foreground"
      >
        {t(($) => {
          return isVncRsaAesAuthenticationOnly(RSA_AES_PROFILES[profile].type)
            ? $.vnc.rsaAes.neHelp
            : $.vnc.rsaAes.fullHelp;
        })}
      </p>
    );
  }
  if (profile === "x509_none") {
    return <VncX509NoneWarning />;
  }
  if (isVncKerberosMethod(profile)) {
    return (
      <p className="text-sm text-muted-foreground">
        {profile === "qemu_kerberos_ticket"
          ? t("vnc.kerberos.offlineHelp")
          : t("vnc.kerberos.onlineHelp")}
      </p>
    );
  }
  if (
    profile === "client_certificate_none" ||
    profile === "client_certificate_vnc"
  ) {
    return <VncClientCertificateWarning />;
  }
  return (
    <p className="text-sm text-muted-foreground">
      {profile === "apple_vnc_password"
        ? t("vnc.security.appleVncSecurityHelp")
        : profile === "apple_dh"
          ? t("vnc.security.appleDhHelp")
          : profile === "apple_srp"
            ? t("vnc.security.appleSrpHelp")
            : profile === "apple_rsa_srp"
              ? t("vnc.security.appleRsaSrpHelp")
              : profile === "x509_vnc"
                ? t("vnc.security.x509VncHelp")
                : profile === "qemu_x509_sasl"
                  ? t("vnc.security.qemuX509SaslHelp")
                  : t("vnc.security.x509PlainHelp")}
    </p>
  );
}

function useVncSecurityProfileItems(group: ReturnType<typeof profileGroup>) {
  const { t } = useTranslation();
  if (group === "company") {
    return [
      ...kerberosProfileItems(t),
      {
        value: "qemu_x509_sasl",
        label: t("vnc.security.qemuX509Sasl"),
      },
    ];
  }
  if (group === "rsa") {
    const labels = rsaAesProfileLabels(t);
    return Object.keys(RSA_AES_PROFILES)
      .filter(isRsaAesProfile)
      .map((value) => {
        return {
          value,
          label: labels[value],
        };
      });
  }
  if (group === "apple") {
    return [
      {
        value: "apple_vnc_password",
        label: t("vnc.security.appleVncPassword"),
      },
      {
        value: "apple_dh",
        label: t("vnc.security.appleDh"),
      },
      {
        value: "apple_srp",
        label: t("vnc.security.appleSrp"),
      },
      {
        value: "apple_rsa_srp",
        label: t("vnc.security.appleRsaSrp"),
      },
    ];
  }
  return [
    {
      value: "x509_none",
      label: t("vnc.security.x509None"),
    },
    {
      value: "x509_vnc",
      label: t("vnc.security.x509Vnc"),
    },
    {
      value: "client_certificate_none",
      label: t("vnc.security.clientCertificateNone"),
    },
    {
      value: "client_certificate_vnc",
      label: t("vnc.security.clientCertificateVnc"),
    },
    {
      value: "x509_plain",
      label: t("vnc.security.x509Plain"),
    },
  ];
}

function profileGroup(profile: string) {
  if (profile.startsWith("apple_")) {
    return "apple";
  }
  if (isRsaAesProfile(profile)) {
    return "rsa";
  }
  if (profile.startsWith("qemu_")) {
    return "company";
  }
  return "certificate";
}

function useVncLoginDescription(profile: VncProfile) {
  const { t } = useTranslation();
  if (isRsaAesProfile(profile)) {
    return t(
      ($) => {
        return $.remoteConnectionHelp.rsaLogin;
      },
      {
        login: t(($) => {
          return RSA_AES_PROFILES[profile].method === "rsa_aes_password"
            ? $.remoteConnectionHelp.rsaPassword
            : $.remoteConnectionHelp.rsaAccount;
        }),
        protection: t(($) => {
          return isVncRsaAesAuthenticationOnly(RSA_AES_PROFILES[profile].type)
            ? $.remoteConnectionHelp.rsaAuthenticationOnly
            : $.remoteConnectionHelp.rsaFull;
        }),
      },
    );
  }
  const descriptions = {
    x509_none: t("remoteConnectionHelp.loginNone"),
    x509_vnc: t("remoteConnectionHelp.loginVnc"),
    x509_plain: t("remoteConnectionHelp.loginAccount"),
    client_certificate_none: t("remoteConnectionHelp.loginCertificate"),
    client_certificate_vnc: t("remoteConnectionHelp.loginCertificatePassword"),
    apple_vnc_password: t("remoteConnectionHelp.loginApplePassword"),
    apple_dh: t("remoteConnectionHelp.loginAppleAccount"),
    apple_srp: t("remoteConnectionHelp.loginAppleAccount"),
    apple_rsa_srp: t("remoteConnectionHelp.loginAppleAccount"),
    qemu_x509_sasl: t("remoteConnectionHelp.loginQemu"),
    qemu_kerberos_password: t("remoteConnectionHelp.loginCompanyPassword"),
    qemu_kerberos_ticket: t("remoteConnectionHelp.loginCompanyTicket"),
    qemu_kerberos_keytab: t("remoteConnectionHelp.loginCompanyKeytab"),
  };
  return descriptions[profile];
}

function VncLoginDifferences() {
  const { t } = useTranslation();
  return (
    <div className="grid gap-3 text-sm text-muted-foreground">
      <ul className="grid list-disc gap-2 pl-4">
        <li>{t("remoteConnectionHelp.certificateGroup")}</li>
        <li>{t("remoteConnectionHelp.rsaGroup")}</li>
        <li>{t("remoteConnectionHelp.companyGroup")}</li>
      </ul>
      <p>{t("remoteControlSetup.vncProfileConfirm")}</p>
    </div>
  );
}

function VncProfileGuidance({
  profile,
  compact = false,
}: {
  readonly profile: VncProfile;
  readonly compact?: boolean;
}) {
  const { t } = useTranslation();
  const description = useVncLoginDescription(profile);
  if (compact) {
    return (
      <div className="flex items-start justify-between gap-3 text-sm leading-relaxed text-muted-foreground">
        <p>{description}</p>
        <RemoteFieldHelp title={t("remoteConnectionHelp.technicalDetails")}>
          <VncSecurityProfileHelp profile={profile} />
          <VncLoginDifferences />
        </RemoteFieldHelp>
      </div>
    );
  }
  return (
    <>
      <div className="flex items-start gap-3 rounded-xl border border-divider bg-gray-50 px-3.5 py-2.5 text-sm text-muted-foreground">
        <Info size={16} className="mt-0.5 shrink-0" aria-hidden />
        <p>{description}</p>
      </div>
      <RemoteDisclosure summary={t("remoteConnectionHelp.loginDifferences")}>
        <VncLoginDifferences />
      </RemoteDisclosure>
      <RemoteDisclosure summary={t("remoteConnectionHelp.technicalDetails")}>
        <VncSecurityProfileHelp profile={profile} />
      </RemoteDisclosure>
    </>
  );
}

function useVncServiceGroups() {
  const { t } = useTranslation();
  return [
    {
      value: "apple",
      label: t("remoteControlSetup.appleGroup"),
    },
    {
      value: "certificate",
      label: t("remoteControlSetup.certificateGroup"),
    },
    {
      value: "rsa",
      label: t("remoteControlSetup.rsaGroup"),
    },
    {
      value: "company",
      label: t("remoteControlSetup.companyGroup"),
    },
  ];
}

export function ComputerScreenService({
  disabled,
}: {
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  const setup = useGet(remoteSetup$);
  const choose = useSet(chooseComputerScreenService$);
  const items = [
    {
      value: "mac",
      label: t("remoteControlSetup.appleGroup"),
    },
    {
      value: "other",
      label: t("remoteComputerSetup.otherScreenService"),
    },
  ];
  return (
    <div className="grid gap-5">
      <div className="grid gap-2">
        <label
          htmlFor="computer-screen-service"
          className="text-sm font-medium text-foreground"
        >
          {t("remoteComputerSetup.screenService")}
        </label>
        <Select
          items={items}
          value={setup?.computerScreenService ?? null}
          disabled={disabled}
          onValueChange={(value) => {
            if (value === "mac" || value === "other") {
              choose(value);
            }
          }}
        >
          <SelectTrigger id="computer-screen-service">
            <SelectValue
              placeholder={t("remoteComputerSetup.selectScreenService")}
            />
          </SelectTrigger>
          <SelectContent>
            {items.map((item) => {
              return (
                <SelectItem key={item.value} value={item.value}>
                  {item.label}
                </SelectItem>
              );
            })}
          </SelectContent>
        </Select>
      </div>
      {setup?.computerScreenService === "mac" && (
        <>
          <p className="text-sm leading-relaxed text-muted-foreground">
            {t("remoteComputerSetup.macScreenReady")}
          </p>
          <RemoteDisclosure summary={t("remoteControlSetup.more")}>
            <VncSecurityProfileField
              disabled={disabled}
              showServiceGroup={false}
            />
          </RemoteDisclosure>
        </>
      )}
      {setup?.computerScreenService === "other" && (
        <VncSecurityProfileField disabled={disabled} />
      )}
    </div>
  );
}

export function VncSecurityProfileField({
  disabled,
  showServiceGroup = true,
  compact = false,
}: {
  readonly disabled: boolean;
  readonly showServiceGroup?: boolean;
  readonly compact?: boolean;
}) {
  const { t } = useTranslation();
  const profile = useGet(vncProfile$);
  const chooseProfile = useSet(chooseVncProfile$);
  const group = profileGroup(profile);
  const profileItems = useVncSecurityProfileItems(group);
  const groups = useVncServiceGroups();
  return (
    <>
      <div className={compact ? "grid gap-4 sm:grid-cols-2" : "grid gap-4"}>
        {showServiceGroup && (
          <div className="grid gap-2">
            <label
              htmlFor="vnc-service-group"
              className="text-sm font-medium text-foreground"
            >
              {t("remoteControlSetup.vncGroup")}
            </label>
            <Select
              items={groups}
              value={group}
              disabled={disabled}
              onValueChange={(value) => {
                const defaultProfile = {
                  apple: "apple_dh",
                  certificate: "x509_vnc",
                  rsa: "rsa_aes_ra2",
                  company: "qemu_x509_sasl",
                } satisfies Record<string, VncProfile>;
                if (
                  value === "apple" ||
                  value === "certificate" ||
                  value === "rsa" ||
                  value === "company"
                ) {
                  chooseProfile(defaultProfile[value]);
                }
              }}
            >
              <SelectTrigger id="vnc-service-group">
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                {groups.map((item) => {
                  return (
                    <SelectItem key={item.value} value={item.value}>
                      {item.label}
                    </SelectItem>
                  );
                })}
              </SelectContent>
            </Select>
          </div>
        )}
        <div className="grid min-w-0 content-start gap-2">
          <label
            htmlFor="vnc-profile"
            className="text-sm font-medium text-foreground"
          >
            {t("remoteControlSetup.vncLoginMethod")}
          </label>
          <Select
            items={profileItems}
            value={profile}
            onValueChange={(value, details) => {
              if (
                value !== "x509_none" &&
                value !== "x509_vnc" &&
                value !== "client_certificate_none" &&
                value !== "client_certificate_vnc" &&
                value !== "x509_plain" &&
                value !== "qemu_x509_sasl" &&
                !(value !== null && isVncKerberosMethod(value)) &&
                value !== "apple_vnc_password" &&
                value !== "apple_dh" &&
                value !== "apple_srp" &&
                value !== "apple_rsa_srp" &&
                !isRsaAesProfile(value)
              ) {
                details.cancel();
                return;
              }
              chooseProfile(value);
            }}
            disabled={disabled}
          >
            <SelectTrigger id="vnc-profile">
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              {profileItems.map((item) => {
                return (
                  <SelectItem key={item.value} value={item.value}>
                    {item.label}
                  </SelectItem>
                );
              })}
            </SelectContent>
          </Select>
        </div>
      </div>
      <VncProfileGuidance profile={profile} compact={compact} />
    </>
  );
}

function SshConnectionLabel({
  connection,
}: {
  readonly connection: SshConnectionResponse;
}) {
  return (
    <span className="break-all">
      {connection.displayName} · {connection.host}:{connection.port}
    </span>
  );
}

function VncSshConnectionHelp({ isEmpty }: { readonly isEmpty: boolean }) {
  const { t } = useTranslation();
  return isEmpty ? (
    <p id="vnc-ssh-empty-help" className="text-xs text-muted-foreground">
      {t(
        ($) => {
          return $.remoteConnectionHelp.sshEmptyHelp;
        },
        {
          directory: t("connectors.catalog.remoteAccess"),
        },
      )}
    </p>
  ) : null;
}

function VncSshConnectionFields({ disabled }: { readonly disabled: boolean }) {
  const { t } = useTranslation();
  const editor = useGet(vncEditor$);
  const connections = useLoadable(sshConnections$);
  const chooseConnection = useSet(chooseVncSshConnection$);
  const isEmpty =
    connections.state === "hasData" && connections.data?.length === 0;
  const connectionItems =
    connections.state === "hasData" && connections.data !== null
      ? connections.data.map((connection) => {
          return {
            value: connection.id,
            label: `${connection.displayName} · ${connection.host}:${connection.port}`,
          };
        })
      : [];
  const selectedUnavailable =
    editor.transport === "ssh" &&
    editor.sshConnectionId !== "" &&
    connections.state === "hasData" &&
    connections.data !== null &&
    !connections.data.some((connection) => {
      return connection.id === editor.sshConnectionId;
    });
  return (
    <div className="grid min-w-0 gap-2">
      <label
        htmlFor="vnc-ssh-connection"
        className="text-sm font-medium text-foreground"
      >
        {t("vnc.transport.sshConnection")}
      </label>
      {connections.state === "hasError" ? (
        <div
          role="alert"
          className="flex items-center justify-between gap-3 text-sm"
        >
          <p>{t("vnc.transport.loadFailed")}</p>
        </div>
      ) : connections.state === "loading" ? (
        <Skeleton
          role="status"
          aria-busy="true"
          aria-label={t("vnc.transport.loading")}
          className="h-9 w-full"
        />
      ) : connections.data === null ? (
        <p role="alert" className="text-sm">
          {t("vnc.transport.unavailable")}
        </p>
      ) : (
        <Select
          items={connectionItems}
          value={editor.sshConnectionId || null}
          onValueChange={(value, details) => {
            if (
              !connectionItems.some((item) => {
                return item.value === value;
              })
            ) {
              details.cancel();
              return;
            }
            chooseConnection(value);
          }}
          disabled={disabled || isEmpty}
        >
          <SelectTrigger
            id="vnc-ssh-connection"
            className="min-w-0"
            aria-describedby={isEmpty ? "vnc-ssh-empty-help" : undefined}
          >
            <SelectValue
              placeholder={t(($) => {
                return isEmpty
                  ? $.remoteConnectionHelp.sshEmptyPlaceholder
                  : $.vnc.transport.select;
              })}
            />
          </SelectTrigger>
          <SelectContent className="w-(--anchor-width)">
            {connections.data.map((connection) => {
              return (
                <SelectItem key={connection.id} value={connection.id}>
                  <SshConnectionLabel connection={connection} />
                </SelectItem>
              );
            })}
          </SelectContent>
        </Select>
      )}
      {selectedUnavailable && (
        <p role="alert" className="text-sm text-muted-foreground">
          {t("vnc.transport.selectionUnavailable")}
        </p>
      )}
      <VncSshConnectionHelp isEmpty={isEmpty} />
    </div>
  );
}

export function VncTransportFields({
  disabled,
  hideConnectionDetails = false,
}: {
  readonly disabled: boolean;
  readonly hideConnectionDetails?: boolean;
}) {
  const profile = useGet(vncProfile$);
  const transport = useGet(vncTransport$);
  return (
    <div className="grid min-w-0 gap-4">
      <VncNetworkFields
        role="rfb"
        disabled={disabled}
        protectedRoute={requiresVncProtectiveRoute(profile)}
        hideConnectionDetails={hideConnectionDetails}
      />
      {transport === "ssh" && <VncSshConnectionFields disabled={disabled} />}
    </div>
  );
}

function VncRsaPinFields({ disabled }: { readonly disabled: boolean }) {
  const { t } = useTranslation();
  const editor = useGet(vncEditor$);
  const editPin = useSet(editVncRsaPin$);
  const importKey = useSet(importVncRsaKey$);
  const mountSecret = useSet(mountVncCertificateSecret$);
  const signal = useGet(pageSignal$);
  return (
    <div className="grid gap-3 text-sm">
      <label
        htmlFor="vnc-rsa-pin"
        className="text-sm font-medium text-foreground"
      >
        {t("vnc.rsaAes.pin")}
      </label>
      <Input
        id="vnc-rsa-pin"
        name="serverKeySha256"
        value={editor.rsaServerKeySha256}
        required
        maxLength={64}
        pattern="[a-fA-F0-9]{64}"
        disabled={disabled}
        className="font-mono text-xs"
        aria-describedby="vnc-rsa-pin-help"
        onChange={(event) => {
          editPin(event.currentTarget.value);
        }}
      />
      <p id="vnc-rsa-pin-help" className="text-xs text-muted-foreground">
        {t("vnc.rsaAes.pinHelp")}
      </p>
      <label
        htmlFor="vnc-rsa-public-key"
        className="text-sm font-medium text-foreground"
      >
        {t("vnc.rsaAes.publicKey")}
      </label>
      <Textarea
        id="vnc-rsa-public-key"
        name="serverPublicKeyPem"
        ref={mountSecret}
        maxLength={VNC_RSA_PUBLIC_KEY_MAX_BYTES}
        disabled={disabled}
        autoComplete="off"
        className="min-h-24 font-mono text-xs"
        aria-describedby="vnc-rsa-import-help"
      />
      <Button
        type="button"
        variant="outline"
        disabled={disabled}
        onClick={(event) => {
          const form = event.currentTarget.form;
          if (!form) {
            throw new Error("RSA key importer requires its VNC form");
          }
          detach(importKey(form, signal), Reason.DomCallback);
        }}
      >
        {t("vnc.rsaAes.importKey")}
      </Button>
      <p id="vnc-rsa-import-help" className="text-xs text-muted-foreground">
        {t("vnc.rsaAes.importHelp")}
      </p>
      {editor.rsaImportedModulusBits !== null && (
        <p role="status">
          {t(
            ($) => {
              return $.vnc.rsaAes.modulusBits;
            },
            {
              bits: editor.rsaImportedModulusBits,
            },
          )}
        </p>
      )}
    </div>
  );
}

function VncCertificateNameField() {
  const { t } = useTranslation();
  const editor = useGet(vncEditor$);
  const editServerName = useSet(editVncServerName$);
  return (
    <>
      <label
        htmlFor="vnc-server-name"
        className="text-sm font-medium text-foreground"
      >
        {t("remoteConnectionHelp.certificateLabel")}
      </label>
      <Input
        id="vnc-server-name"
        name="serverName"
        required={editor.transport === "cloudflare_access"}
        maxLength={VNC_HOST_MAX_LENGTH}
        value={editor.tlsServerName}
        onChange={(event) => {
          editServerName(event.currentTarget.value);
        }}
        placeholder={t("vnc.security.serverNameHint")}
      />
    </>
  );
}

export function VncTlsFields({ disabled }: { readonly disabled: boolean }) {
  const { t } = useTranslation();
  const profile = useGet(vncProfile$);
  const trust = useGet(vncTrust$);
  const caBundle = useGet(vncCaBundle$);
  const choose = useSet(chooseVncTrust$);
  const editCaBundle = useSet(editVncCaBundle$);
  const trustItems = [
    {
      value: "system",
      label: t("vnc.security.system"),
    },
    {
      value: "custom_ca",
      label: t("vnc.security.custom"),
    },
  ];
  if (isRsaAesProfile(profile)) {
    return <VncRsaPinFields disabled={disabled} />;
  }
  if (requiresVncProtectiveRoute(profile)) {
    return null;
  }
  return (
    <div className="grid gap-3">
      <VncCertificateNameField />
      <label
        htmlFor="vnc-trust"
        className="text-sm font-medium text-foreground"
      >
        {t("vnc.security.title")}
      </label>
      <Select
        items={trustItems}
        value={trust}
        onValueChange={(value, details) => {
          if (value !== "system" && value !== "custom_ca") {
            details.cancel();
            return;
          }
          choose(value);
        }}
        disabled={disabled}
      >
        <SelectTrigger id="vnc-trust">
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          {trustItems.map((item) => {
            return (
              <SelectItem key={item.value} value={item.value}>
                {item.label}
              </SelectItem>
            );
          })}
        </SelectContent>
      </Select>
      <p className="text-sm text-muted-foreground">
        {t("remoteConnectionHelp.certificateTrust")}
      </p>
      {trust === "custom_ca" && (
        <div className="grid gap-2 text-sm">
          <label
            htmlFor="vnc-ca-bundle"
            className="text-sm font-medium text-foreground"
          >
            {t("vnc.security.caBundle")}
          </label>
          <Textarea
            id="vnc-ca-bundle"
            name="caBundle"
            required
            maxLength={VNC_CA_BUNDLE_MAX_LENGTH}
            aria-describedby="vnc-ca-help"
            value={caBundle}
            onChange={(event) => {
              editCaBundle(event.currentTarget.value);
            }}
            placeholder={t("vnc.security.caHint")}
            className="min-h-32 font-mono text-xs"
          />
          <p id="vnc-ca-help" className="text-xs text-muted-foreground">
            {t("vnc.security.caHelp")}
          </p>
        </div>
      )}
    </div>
  );
}

function VncAuthenticationMethodSelector({
  disabled,
  profile,
}: {
  readonly disabled: boolean;
  readonly profile: VncProfile;
}) {
  const { t } = useTranslation();
  const chooseProfile = useSet(chooseVncProfile$);
  const kerberosItems = useKerberosProfileItems();
  const profileItems = [
    ...kerberosItems,
    {
      value: "rsa_aes_ra2",
      label: t("vnc.rsaAes.passwordMethod"),
    },
    {
      value: "rsa_aes_ra2_username_password",
      label: t("vnc.rsaAes.usernamePasswordMethod"),
    },
    {
      value: "x509_vnc",
      label: t("vnc.credential.method"),
    },
    {
      value: "x509_plain",
      label: t("vnc.credential.usernamePasswordMethod"),
    },
    {
      value: "qemu_x509_sasl",
      label: t("vnc.security.qemuX509Sasl"),
    },
    {
      value: "client_certificate_none",
      label: t("vnc.security.clientCertificateNone"),
    },
    {
      value: "client_certificate_vnc",
      label: t("vnc.security.clientCertificateVnc"),
    },
    {
      value: "apple_dh",
      label: t("vnc.credential.appleDhMethod"),
    },
    {
      value: "apple_srp",
      label: t("vnc.credential.appleSrpMethod"),
    },
    {
      value: "apple_rsa_srp",
      label: t("vnc.credential.appleRsaSrpMethod"),
    },
  ];
  return (
    <div className="grid gap-2 text-sm">
      <label
        htmlFor="vnc-auth-method"
        className="text-sm font-medium text-foreground"
      >
        {t("vnc.credential.authentication")}
      </label>
      <Select
        items={profileItems}
        value={profile}
        onValueChange={(value, details) => {
          if (
            value !== "x509_vnc" &&
            value !== "client_certificate_none" &&
            value !== "client_certificate_vnc" &&
            value !== "x509_plain" &&
            value !== "qemu_x509_sasl" &&
            !(value !== null && isVncKerberosMethod(value)) &&
            value !== "apple_dh" &&
            value !== "apple_srp" &&
            value !== "apple_rsa_srp" &&
            !isRsaAesProfile(value)
          ) {
            details.cancel();
            return;
          }
          chooseProfile(value);
        }}
        disabled={disabled}
      >
        <SelectTrigger id="vnc-auth-method">
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          {profileItems.map((item) => {
            return (
              <SelectItem key={item.value} value={item.value}>
                {item.label}
              </SelectItem>
            );
          })}
        </SelectContent>
      </Select>
    </div>
  );
}

function VncAuthenticationReplacement({
  disabled,
  replace,
}: {
  readonly disabled: boolean;
  readonly replace: boolean;
}) {
  const setReplace = useSet(replaceVncAuthentication$);
  return (
    <RemoteCredentialReplacement
      checked={replace}
      disabled={disabled}
      onCheckedChange={setReplace}
    />
  );
}

function VncClientCertificateInputs({
  optional = false,
}: {
  readonly optional?: boolean;
}) {
  const { t } = useTranslation();
  const mountSecret = useSet(mountVncCertificateSecret$);
  return (
    <>
      <label className="grid gap-2">
        <span className="text-sm font-medium text-foreground">
          {t("vnc.credential.certificateChain")}
        </span>
        <Textarea
          ref={mountSecret}
          name="certificateChain"
          required={!optional}
          maxLength={VNC_CLIENT_CHAIN_PEM_MAX_LENGTH}
          className="min-h-32 font-mono text-xs"
          autoComplete="off"
        />
      </label>
      <label className="grid gap-2">
        <span className="text-sm font-medium text-foreground">
          {t("vnc.credential.privateKey")}
        </span>
        <Textarea
          ref={mountSecret}
          name="privateKey"
          required={!optional}
          maxLength={VNC_CLIENT_KEY_PEM_MAX_LENGTH}
          className="min-h-32 font-mono text-xs"
          autoComplete="off"
        />
      </label>
      <p className="text-sm text-muted-foreground">
        {t("vnc.credential.clientKeyHelp")}
      </p>
    </>
  );
}

function VncPasswordInput({
  method,
  optional = false,
  compact = false,
}: {
  readonly method: VncCredentialResponse["authMethod"];
  readonly optional?: boolean;
  readonly compact?: boolean;
}) {
  const { t } = useTranslation();
  const profile = useGet(vncProfile$);
  const mountSecret = useSet(mountVncSecret$);
  const classic =
    method === "vnc_password" || method === "client_certificate_vnc_password";
  const rsa =
    method === "rsa_aes_password" || method === "rsa_aes_username_password";
  return (
    <div className="grid content-start gap-2 text-sm">
      <div
        className={cn("flex min-h-7 items-center gap-1", compact && "min-h-7")}
      >
        <label
          htmlFor="vnc-password"
          className="text-sm font-medium text-foreground"
        >
          {classic
            ? t("vnc.credential.password")
            : t("vnc.credential.usernamePassword")}
        </label>
        {classic && (
          <VncPasswordHelp apple={profile === "apple_vnc_password"} />
        )}
      </div>
      <RemoteSecretInput
        ref={mountSecret}
        id="vnc-password"
        name="password"
        required={!optional}
        autoComplete="new-password"
        maxLength={
          rsa
            ? VNC_RSA_AES_FIELD_MAX_BYTES
            : classic
              ? undefined
              : method === "apple_dh_username_password"
                ? APPLE_DH_FIELD_MAX_BYTES
                : VNC_USERNAME_PASSWORD_MAX_BYTES
        }
        pattern={
          classic
            ? "[ -~]{1,8}"
            : method === "qemu_scram_sha256"
              ? "[ -~]{1,1023}"
              : undefined
        }
        placeholder={
          optional
            ? t("remoteControlSetup.keepSavedSecret")
            : classic
              ? t("remoteConnectionHelp.passwordPlaceholder")
              : t("vnc.credential.usernamePasswordHint")
        }
      />
    </div>
  );
}

function VncUsernameInput({
  credential,
  method,
}: {
  readonly credential: VncCredentialResponse | null;
  readonly method: VncCredentialResponse["authMethod"];
}) {
  const { t } = useTranslation();
  return (
    <div className="grid content-start gap-2 text-sm">
      <div className="flex min-h-7 items-center gap-1">
        <label
          htmlFor="vnc-username"
          className="text-sm font-medium text-foreground"
        >
          {t("vnc.credential.username")}
        </label>
        <RemoteUsernameHelp />
      </div>
      <Input
        id="vnc-username"
        name="username"
        required
        maxLength={
          method === "apple_dh_username_password"
            ? APPLE_DH_FIELD_MAX_BYTES
            : method === "apple_rsa_srp_username_password"
              ? APPLE_RSA_SRP_USERNAME_MAX_BYTES
              : VNC_USERNAME_MAX_BYTES
        }
        defaultValue={
          credential && "username" in credential ? credential.username : ""
        }
        pattern={
          method === "qemu_scram_sha256" ? "(?!.*[,=])[!-~]{1,255}" : undefined
        }
        placeholder={t("vnc.credential.usernameHint")}
      />
    </div>
  );
}

function VncAuthenticationInputs({
  credential,
  method,
  optional = false,
}: {
  readonly credential: VncCredentialResponse | null;
  readonly method: VncCredentialResponse["authMethod"];
  readonly optional?: boolean;
}) {
  const certificate =
    method === "client_certificate" ||
    method === "client_certificate_vnc_password";
  const hasUsername =
    method !== "vnc_password" && method !== "rsa_aes_password" && !certificate;
  if (isVncKerberosMethod(method)) {
    return (
      <div key={method} className="grid gap-4">
        <KerberosCredentialInputs credential={credential} method={method} />
        {method === "qemu_kerberos_password" && (
          <VncPasswordInput method={method} optional={optional} />
        )}
      </div>
    );
  }
  return (
    <div key={method} className="grid gap-4">
      {certificate && <VncClientCertificateInputs optional={optional} />}
      {hasUsername && (
        <VncUsernameInput credential={credential} method={method} />
      )}
      {method !== "client_certificate" && (
        <VncPasswordInput method={method} optional={optional} compact />
      )}
    </div>
  );
}

function savedVncAuthenticationMethod(
  credential: VncCredentialResponse | null,
  profile: VncProfile,
) {
  const selectedMethod = vncAuthMethodForProfile(profile);
  return (
    credential?.authMethod ??
    (selectedMethod === "none" ? "vnc_password" : selectedMethod)
  );
}

export function VncCredentialFields({
  credential,
  disabled,
  showMethodSelection,
  connectionLogin = false,
}: {
  readonly credential: VncCredentialResponse | null;
  readonly disabled: boolean;
  readonly showMethodSelection: boolean;
  readonly connectionLogin?: boolean;
}) {
  const { t } = useTranslation();
  const profile = useGet(vncProfile$);
  const replace = useGet(vncAuthenticationReplacement$);
  const setup = useGet(remoteSetup$);
  const guided = connectionLogin || (setup !== null && !credential);
  const method = savedVncAuthenticationMethod(credential, profile);
  return (
    <div className="grid gap-5">
      {guided ? (
        <input
          type="hidden"
          name="credentialName"
          defaultValue={credential?.name ?? ""}
        />
      ) : (
        <label className="grid gap-2">
          <span className="text-sm font-medium text-foreground">
            {t("vnc.credential.name")}
          </span>
          <Input
            name="credentialName"
            required
            maxLength={VNC_DISPLAY_NAME_MAX_LENGTH}
            defaultValue={credential?.name ?? ""}
            placeholder={t("vnc.credential.nameHint")}
          />
        </label>
      )}
      {showMethodSelection && !credential && (
        <VncAuthenticationMethodSelector
          disabled={disabled}
          profile={profile}
        />
      )}
      {credential && connectionLogin && (
        <div className="flex flex-wrap items-center gap-x-2 gap-y-1 text-sm text-muted-foreground">
          <span>{t("vnc.credential.authentication")}</span>
          <span className="text-foreground">
            <VncAuthenticationLabel method={method} />
          </span>
          <RemoteFieldHelp title={t("remoteControlSetup.loginHeading")}>
            <p>{t("remoteControlSetup.keepSavedLoginHelp")}</p>
          </RemoteFieldHelp>
        </div>
      )}
      {credential && !connectionLogin && (
        <VncAuthenticationReplacement disabled={disabled} replace={replace} />
      )}
      {(!credential || replace || connectionLogin) && (
        <VncAuthenticationInputs
          credential={credential}
          method={method}
          optional={connectionLogin && credential !== null}
        />
      )}
    </div>
  );
}

function VncCredentialLoadError() {
  const { t } = useTranslation();
  return (
    <div
      role="alert"
      className="flex items-center justify-between gap-3 text-sm"
    >
      <p>{t("vnc.loadFailed")}</p>
    </div>
  );
}

function useVncCredentialSelection() {
  const credentials = useLastLoadable(vncCredentials$);
  const profile = useGet(vncProfile$);
  const selection = useGet(vncCredentialSelection$);
  const choose = useSet(chooseVncCredential$);
  const lastDialog = useLastResolved(vncDialog$);
  const sessionKey = useGet(authenticatedSessionKey$);
  const dialog = lastDialog?.sessionKey === sessionKey ? lastDialog : null;
  const login =
    dialog?.kind === "edit" &&
    dialog.loginCredential?.id === selection &&
    vncCredentialMatchesProfile(dialog.loginCredential, profile)
      ? dialog.loginCredential
      : null;
  const compatibleCredentials =
    credentials.state === "hasData" && credentials.data
      ? credentials.data.filter((credential) => {
          return vncCredentialMatchesProfile(credential, profile);
        })
      : [];
  const selectedCredentialUnavailable =
    selection !== "" &&
    selection !== "new" &&
    credentials.state === "hasData" &&
    credentials.data !== null &&
    !compatibleCredentials.some((credential) => {
      return credential.id === selection;
    });
  return {
    selection,
    login,
    choose,
    compatibleCredentials,
    selectedCredentialUnavailable,
  };
}

function VncSavedLoginPicker({
  disabled,
  credentials,
}: {
  readonly disabled: boolean;
  readonly credentials: readonly VncCredentialResponse[];
}) {
  const { t } = useTranslation();
  const saved = useLastLoadable(vncCredentials$);
  const choose = useSet(chooseVncCredential$);
  if (saved.state === "loading") {
    return (
      <LoadingSkeleton
        variant="text"
        className="min-w-0 max-w-28 flex-1 w-auto"
        label={t("vnc.loading")}
      />
    );
  }
  return (
    <RemoteLoginPicker
      protocol="vnc"
      disabled={disabled || saved.state !== "hasData" || saved.data === null}
      choose={(value) => {
        choose(value);
      }}
      items={credentials.map((credential) => {
        return {
          value: credential.id,
          name: credential.name,
          hosts: credential.hosts
            .map((host) => {
              return host.displayName;
            })
            .join(", "),
          username: "username" in credential ? (credential.username ?? "") : "",
          description: (
            <>
              <VncAuthenticationLabel method={credential.authMethod} />
              {"username" in credential ? ` · ${credential.username}` : ""}
            </>
          ),
        };
      })}
    />
  );
}

function VncCredentialStatus() {
  const { t } = useTranslation();
  const credentials = useLoadable(vncCredentials$);
  if (credentials.state === "hasError") {
    return <VncCredentialLoadError />;
  }
  if (credentials.state === "loading") {
    return null;
  }
  if (credentials.data === null) {
    return (
      <p role="alert" className="text-sm">
        {t("vnc.unavailable")}
      </p>
    );
  }
  return null;
}

export function VncCredentialSelection({
  disabled,
}: {
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  const {
    selection,
    login,
    choose,
    compatibleCredentials,
    selectedCredentialUnavailable,
  } = useVncCredentialSelection();
  const selectedCredential = compatibleCredentials.find((credential) => {
    return credential.id === selection;
  });
  return (
    <fieldset className="grid min-w-0 gap-4">
      <div className="flex min-h-9 flex-wrap items-center justify-between gap-2">
        <h3 className="font-semibold">
          {t("remoteControlSetup.loginHeading")}
        </h3>
        <VncSavedLoginPicker
          disabled={disabled}
          credentials={compatibleCredentials}
        />
      </div>
      <VncCredentialStatus />
      {selectedCredentialUnavailable && (
        <p role="alert" className="text-sm text-muted-foreground">
          {t("vnc.errors.credentialUnavailable")}
        </p>
      )}
      {login && (
        <VncCredentialFields
          credential={login}
          disabled={disabled}
          showMethodSelection={false}
          connectionLogin
        />
      )}
      {!login && selection && selection !== "new" && (
        <RemoteSelectedLogin
          disabled={disabled}
          label={
            selectedCredential?.hosts
              .map((host) => {
                return host.displayName;
              })
              .join(", ") || selectedCredential?.name
          }
          description={
            selectedCredential && (
              <>
                <VncAuthenticationLabel
                  method={selectedCredential.authMethod}
                />
                {"username" in selectedCredential
                  ? ` · ${selectedCredential.username}`
                  : ""}
              </>
            )
          }
          chooseNew={() => {
            choose("new");
          }}
        />
      )}
      {selection === "new" && (
        <div className="grid gap-4">
          <VncCredentialFields
            credential={null}
            disabled={disabled}
            showMethodSelection={false}
            connectionLogin
          />
        </div>
      )}
    </fieldset>
  );
}

export function VncCredentialImpact({
  credential,
}: {
  readonly credential: VncCredentialResponse;
}) {
  const { t } = useTranslation();
  return (
    <div className="grid gap-2 rounded-xl border border-divider bg-gray-50 p-4 text-sm text-muted-foreground">
      <p>
        {credential.hosts.length > 0
          ? t(
              ($) => {
                return $.vnc.credential.sharedHelp;
              },
              { count: credential.hosts.length },
            )
          : t("vnc.credential.unused")}
      </p>
      {credential.hosts.length > 0 && (
        <ul className="grid list-disc gap-1 pl-5 leading-6 marker:text-muted-foreground">
          {credential.hosts.map((host) => {
            return (
              <li key={host.id} className="break-all">
                {host.displayName}
              </li>
            );
          })}
        </ul>
      )}
    </div>
  );
}
