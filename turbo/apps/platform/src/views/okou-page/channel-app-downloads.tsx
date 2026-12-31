import { LinuxInstall } from "./linux-install.tsx";
import {
  SettingsGroup,
  SettingsRow,
} from "./components/settings/settings-list.tsx";
import { useGet, useLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Download,
  Laptop,
  QrCode,
  Smartphone,
  Terminal,
  X,
} from "lucide-react";
import { QRCodeSVG } from "qrcode.react";
import { Badge, Button } from "@okouai/ui";
import {
  Popover,
  PopoverClose,
  PopoverContent,
  PopoverTrigger,
} from "@okouai/ui/components/ui/popover";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { cn } from "@okouai/ui/lib/utils";
import { brandName$ } from "../../signals/branding.ts";
import {
  desktopDownloadSupportStatus$,
  OKOU_DESKTOP_DOWNLOAD_URL,
} from "../../signals/okou-page/computer-use-hosts.ts";

const IOS_TESTFLIGHT_URL = "https://testflight.apple.com/join/3PE6Vyrz";

function IosDownload() {
  const { t } = useTranslation();
  const brandName = useGet(brandName$);

  return (
    <Popover>
      <PopoverTrigger render={<Button variant="neutral" size="sm" />}>
        <QrCode size={16} aria-hidden="true" />
        {t(($) => {
          return $.works.apps.ios.download;
        })}
      </PopoverTrigger>
      <PopoverContent
        align="end"
        className="w-64"
        aria-label={t(
          ($) => {
            return $.works.apps.ios.qrTitle;
          },
          { brandName },
        )}
      >
        <div className="flex items-center justify-between gap-2">
          <h3 className="text-sm font-medium">
            {t(
              ($) => {
                return $.works.apps.ios.qrTitle;
              },
              { brandName },
            )}
          </h3>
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

function DesktopDownload() {
  const { t } = useTranslation();
  const support = useLoadable(desktopDownloadSupportStatus$);

  if (support.state !== "hasData") {
    return (
      <Button
        variant="neutral"
        size="sm"
        className="h-auto min-h-8 max-w-full whitespace-normal text-left"
        disabled
      >
        {t(($) => {
          return $.chat.computerUse.checkingCompatibility;
        })}
      </Button>
    );
  }
  if (support.data === "unsupported-intel-mac") {
    return (
      <Button
        variant="neutral"
        size="sm"
        className="h-auto min-h-8 max-w-full whitespace-normal text-left"
        disabled
      >
        {t(($) => {
          return $.chat.computerUse.unsupportedIntelMac;
        })}
      </Button>
    );
  }
  return (
    <a
      href={OKOU_DESKTOP_DOWNLOAD_URL}
      target="_blank"
      rel="noreferrer"
      className={cn(
        buttonVariants({ variant: "neutral", size: "sm" }),
        "h-auto min-h-8 max-w-full wrap-anywhere whitespace-normal text-left",
      )}
    >
      <Download size={16} aria-hidden="true" />
      {t(($) => {
        return $.works.apps.desktop.macos;
      })}
    </a>
  );
}

function LinuxDownload() {
  const { t } = useTranslation();
  const label = t(($) => {
    return $.remoteDevices.linux;
  });
  return (
    <Popover>
      <PopoverTrigger render={<Button variant="neutral" size="sm" />}>
        <Terminal size={16} aria-hidden="true" />
        {label}
      </PopoverTrigger>
      <PopoverContent
        align="end"
        className="w-max max-w-[calc(100vw-2rem)]"
        aria-label={label}
      >
        <LinuxInstall />
      </PopoverContent>
    </Popover>
  );
}

export function ChannelAppDownloads({ level }: { readonly level: 2 | 3 }) {
  const { t } = useTranslation();
  const brandName = useGet(brandName$);
  const AppHeading = level === 2 ? "h3" : "h4";
  const title = t(
    ($) => {
      return $.works.apps.title;
    },
    { brandName },
  );

  return (
    <SettingsGroup title={title} label={title} level={level}>
      <SettingsRow
        setting="ios-app"
        below
        icon={Smartphone}
        title={
          <span className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1">
            <AppHeading>
              {t(
                ($) => {
                  return $.works.apps.ios.title;
                },
                { brandName },
              )}
            </AppHeading>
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
        <IosDownload />
      </SettingsRow>
      <SettingsRow
        setting="desktop-app"
        below
        icon={Laptop}
        title={
          <AppHeading>
            {t(
              ($) => {
                return $.works.apps.desktop.title;
              },
              { brandName },
            )}
          </AppHeading>
        }
        description={t(($) => {
          return $.works.apps.desktop.description;
        })}
      >
        <DesktopDownload />
        <LinuxDownload />
      </SettingsRow>
    </SettingsGroup>
  );
}
