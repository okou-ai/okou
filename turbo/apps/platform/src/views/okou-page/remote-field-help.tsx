import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import {
  IconButton,
  Popover,
  PopoverContent,
  PopoverTrigger,
} from "@okouai/ui";
import { CircleHelp } from "lucide-react";

export function RemoteFieldHelp({
  title,
  children,
}: {
  readonly title: string;
  readonly children: ReactNode;
}) {
  return (
    <Popover>
      <PopoverTrigger
        render={
          <IconButton
            type="button"
            aria-label={title}
            className="size-7 text-muted-foreground"
          />
        }
      >
        <CircleHelp size={16} aria-hidden />
      </PopoverTrigger>
      <PopoverContent
        aria-label={title}
        className="grid max-h-96 w-80 max-w-[calc(100vw-2rem)] gap-3 overflow-y-auto text-sm leading-6"
      >
        {children}
      </PopoverContent>
    </Popover>
  );
}

export function RemoteAddressHelp({
  route,
}: {
  readonly route:
    "direct" | "tailscale" | "tailscale_ssh" | "cloudflare_access" | "ssh";
}) {
  const { t } = useTranslation();
  return (
    <RemoteFieldHelp title={t("remoteConnectionHelp.addressWhere")}>
      {route === "tailscale" || route === "tailscale_ssh" ? (
        <>
          <p>{t("remoteControlSetup.addressHelp")}</p>
          <ul className="grid list-disc gap-3 pl-4">
            <li>{t("remoteControlSetup.addressMac")}</li>
            <li>{t("remoteControlSetup.addressWindows")}</li>
            <li>{t("remoteControlSetup.addressLinux")}</li>
          </ul>
        </>
      ) : route === "cloudflare_access" ? (
        <ul className="grid list-disc gap-3 pl-5 marker:text-muted-foreground">
          <li>{t("remoteControlSetup.cfAddressActions")}</li>
          <li>{t("remoteControlSetup.cfAddressHelp")}</li>
          <li className="text-muted-foreground">
            {t("remoteControlSetup.cfAddressMissing")}
          </li>
        </ul>
      ) : route === "ssh" ? (
        <p>{t("remoteConnectionHelp.sshAddress")}</p>
      ) : (
        <ul className="grid list-disc gap-3 pl-5 marker:text-muted-foreground">
          <li>{t("remoteConnectionHelp.directAddress")}</li>
          <li className="text-muted-foreground">
            {t("remoteConnectionHelp.homeAddress")}
          </li>
        </ul>
      )}
    </RemoteFieldHelp>
  );
}

export function SshPrivateKeyHelp() {
  const { t } = useTranslation();
  return (
    <RemoteFieldHelp title={t("remoteConnectionHelp.privateKeyWhere")}>
      <ul className="grid list-disc gap-3 pl-5 marker:text-muted-foreground">
        <li>{t("remoteConnectionHelp.privateKeyLocal")}</li>
        <li>{t("remoteConnectionHelp.privateKeyCloud")}</li>
        <li className="text-muted-foreground">
          {t("remoteConnectionHelp.privateKeyMissing")}
        </li>
      </ul>
    </RemoteFieldHelp>
  );
}

export function RemoteConnectionMethodHelp() {
  const { t } = useTranslation();
  const items = [
    [t("remoteControlSetup.direct"), t("remoteConnectionHelp.directRoute")],
    [t("vnc.transport.ssh"), t("remoteConnectionHelp.sshRoute")],
    [t("tailscale.title"), t("remoteConnectionHelp.tailscaleRoute")],
    [t("cloudflareAccess.title"), t("remoteConnectionHelp.cloudflareRoute")],
  ];
  return (
    <RemoteFieldHelp title={t("remoteConnectionHelp.methodWhere")}>
      <dl className="grid gap-3">
        {items.map(([title, description]) => {
          return (
            <div key={title}>
              <dt className="font-medium">{title}</dt>
              <dd className="text-muted-foreground">{description}</dd>
            </div>
          );
        })}
      </dl>
    </RemoteFieldHelp>
  );
}

export function VncPasswordHelp({ apple }: { readonly apple: boolean }) {
  const { t } = useTranslation();
  return (
    <RemoteFieldHelp title={t("remoteConnectionHelp.passwordWhere")}>
      <ul className="grid list-disc gap-3 pl-5 marker:text-muted-foreground">
        <li>{t("remoteConnectionHelp.passwordSource")}</li>
        <li>
          {t(($) => {
            return apple
              ? $.remoteConnectionHelp.passwordMac
              : $.remoteConnectionHelp.passwordSoftware;
          })}
        </li>
        <li className="text-muted-foreground">
          {t("remoteConnectionHelp.passwordMissing")}
        </li>
      </ul>
    </RemoteFieldHelp>
  );
}
