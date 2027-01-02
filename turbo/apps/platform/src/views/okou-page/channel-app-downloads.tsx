import { Badge, Button } from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import {
  Popover,
  PopoverClose,
  PopoverContent,
  PopoverTrigger,
} from "@okouai/ui/components/ui/popover";
import { useGet, useSet } from "ccstate-react";
import {
  ExternalLink,
  Laptop,
  QrCode,
  Smartphone,
  Terminal,
  X,
} from "lucide-react";
import { QRCodeSVG } from "qrcode.react";
import { useTranslation } from "react-i18next";
import type { DesktopComputer } from "../../lib/desktop-chat.ts";
import { brandName$ } from "../../signals/branding.ts";
import { thisMac$ } from "../../signals/desktop-computer.ts";
import { installDevice$ } from "../../signals/okou-page/computer-use-hosts.ts";
import { openSettingsDialogAt$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  LinuxInstallControl,
  MacInstallControl,
} from "./app-install-controls.tsx";
import { MacStatusText } from "./components/settings/sections/this-mac-section.tsx";
import {
  SettingsGroup,
  SettingsRow,
} from "./components/settings/settings-list.tsx";

const IOS_TESTFLIGHT_URL = "https://testflight.apple.com/join/3PE6Vyrz";

type AppHeading = "h3" | "h4";

interface AppRowProps {
  readonly heading: AppHeading;
  /** The app for the device this page is open on. */
  readonly primary: boolean;
}

function IosQrCode() {
  const { t } = useTranslation();
  const brandName = useGet(brandName$);
  const title = t(
    ($) => {
      return $.works.apps.ios.qrTitle;
    },
    { brandName },
  );

  return (
    <Popover>
      <PopoverTrigger render={<Button variant="neutral" size="sm" />}>
        <QrCode aria-hidden />
        {t(($) => {
          return $.works.apps.ios.showQr;
        })}
      </PopoverTrigger>
      <PopoverContent align="end" className="w-64" aria-label={title}>
        <div className="flex items-center justify-between gap-2">
          <h3 className="text-sm font-medium">{title}</h3>
          <PopoverClose
            render={
              <Button
                variant="quiet"
                size="icon-xs"
                aria-label={t(($) => {
                  return $.actions.close;
                })}
              />
            }
          >
            <X aria-hidden="true" />
          </PopoverClose>
        </div>
        <p className="mt-2 text-xs leading-5 text-muted-foreground">
          {t(($) => {
            return $.works.apps.ios.scan;
          })}
        </p>
        <div className="mt-3 flex justify-center rounded-surface-compact bg-[#ffffff] p-2">
          <QRCodeSVG
            value={IOS_TESTFLIGHT_URL}
            size={192}
            level="M"
            marginSize={4}
            bgColor="#ffffff"
            fgColor="#242321"
            role="img"
            aria-label={t(($) => {
              return $.works.apps.ios.qrLabel;
            })}
          />
        </div>
        <p className="mt-2 text-center text-xs leading-5 text-muted-foreground">
          {t(($) => {
            return $.works.apps.ios.instructions;
          })}
        </p>
      </PopoverContent>
    </Popover>
  );
}

function IosRow({ heading: Heading, primary }: AppRowProps) {
  const { t } = useTranslation();
  const brandName = useGet(brandName$);
  return (
    <SettingsRow
      setting="ios-app"
      below
      icon={Smartphone}
      title={
        <span className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1">
          <Heading>
            {t(
              ($) => {
                return $.works.apps.ios.title;
              },
              { brandName },
            )}
          </Heading>
          <Badge className="py-0 text-xs font-normal text-muted-foreground">
            {t(($) => {
              return $.works.apps.ios.beta;
            })}
          </Badge>
        </span>
      }
      description={t(($) => {
        return $.works.apps.ios.description;
      })}
    >
      {primary ? (
        <a
          href={IOS_TESTFLIGHT_URL}
          target="_blank"
          rel="noreferrer"
          className={buttonVariants({ size: "sm" })}
        >
          <ExternalLink aria-hidden />
          {t(($) => {
            return $.works.apps.ios.open;
          })}
        </a>
      ) : (
        <IosQrCode />
      )}
    </SettingsRow>
  );
}

function MacRow({ heading: Heading, primary }: AppRowProps) {
  const { t } = useTranslation();
  const brandName = useGet(brandName$);
  return (
    <SettingsRow
      setting="desktop-app"
      below
      icon={Laptop}
      title={
        <Heading>
          {t(
            ($) => {
              return $.works.apps.mac.title;
            },
            { brandName },
          )}
        </Heading>
      }
      description={t(($) => {
        return $.works.apps.mac.requirement;
      })}
    >
      <MacInstallControl primary={primary} />
    </SettingsRow>
  );
}

/** The Mac app is already here, so its row manages this Mac instead. */
function ThisMacRow({
  heading: Heading,
  mac,
}: {
  readonly heading: AppHeading;
  readonly mac: DesktopComputer;
}) {
  const { t } = useTranslation();
  const open = useSet(openSettingsDialogAt$);
  const signal = useGet(pageSignal$);
  return (
    <SettingsRow
      setting="desktop-app"
      below
      icon={Laptop}
      title={
        <Heading>
          {t(($) => {
            return $.thisMac.title;
          })}
        </Heading>
      }
      description={<MacStatusText mac={mac} />}
    >
      <Button
        variant="neutral"
        size="sm"
        onClick={() => {
          detach(
            open(mac.settings ? "app-general" : "this-mac", signal),
            Reason.DomCallback,
          );
        }}
      >
        {t(($) => {
          return $.thisMac.manage;
        })}
      </Button>
    </SettingsRow>
  );
}

function LinuxRow({ heading: Heading, primary }: AppRowProps) {
  const { t } = useTranslation();
  const brandName = useGet(brandName$);
  return (
    <SettingsRow
      setting="linux-app"
      below
      icon={Terminal}
      title={
        <Heading>
          {t(
            ($) => {
              return $.works.apps.linux.title;
            },
            { brandName },
          )}
        </Heading>
      }
      description={t(($) => {
        return $.works.apps.linux.description;
      })}
    >
      <LinuxInstallControl primary={primary} />
    </SettingsRow>
  );
}

const APPS = ["mac", "ios", "linux"] as const;

export function ChannelAppDownloads({ level }: { readonly level: 2 | 3 }) {
  const { t } = useTranslation();
  const brandName = useGet(brandName$);
  const device = useGet(installDevice$);
  const mac = useGet(thisMac$);
  const heading = level === 2 ? "h3" : "h4";
  const title = t(
    ($) => {
      return $.works.apps.title;
    },
    { brandName },
  );
  const current = device === "ios" || device === "linux" ? device : "mac";
  const apps = [
    current,
    ...APPS.filter((app) => {
      return app !== current;
    }),
  ];

  return (
    <SettingsGroup title={title} label={title} level={level}>
      {apps.map((app) => {
        const primary = app === current;
        if (app === "ios") {
          return <IosRow key={app} heading={heading} primary={primary} />;
        }
        if (app === "linux") {
          return <LinuxRow key={app} heading={heading} primary={primary} />;
        }
        return mac ? (
          <ThisMacRow key={app} heading={heading} mac={mac} />
        ) : (
          <MacRow key={app} heading={heading} primary={primary} />
        );
      })}
    </SettingsGroup>
  );
}
