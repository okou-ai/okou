import { LinuxInstall } from "./linux-install.tsx";
import { useGet, useLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Download, QrCode, Terminal, X } from "lucide-react";
import { QRCodeSVG } from "qrcode.react";
import { Badge, Button, IconButton, surfaceVariants } from "@okouai/ui";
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
import {
  channelDesktopAppIllustrationImg,
  channelIosAppIllustrationImg,
} from "./platform-assets.ts";

const IOS_TESTFLIGHT_URL = "https://testflight.apple.com/join/3PE6Vyrz";

function IosDownload() {
  const { t } = useTranslation();
  const brandName = useGet(brandName$);

  return (
    <Popover>
      <PopoverTrigger render={<Button variant="neutral" size="xs" />}>
        <QrCode size={16} aria-hidden="true" />
        {t(($) => {
          return $.works.apps.ios.download;
        })}
      </PopoverTrigger>
      <PopoverContent
        align="start"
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
              <IconButton
                className="size-7 shrink-0"
                aria-label={t(($) => {
                  return $.actions.close;
                })}
              />
            }
          >
            <X size={16} aria-hidden="true" />
          </PopoverClose>
        </div>
        <p className="mt-2 text-xs leading-5 text-muted-foreground">
          {t(($) => {
            return $.works.apps.ios.scan;
          })}
        </p>
        <div className="mt-3 flex justify-center rounded-lg bg-[#ffffff] p-2">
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
        size="xs"
        className="h-auto min-h-7 max-w-full whitespace-normal text-left"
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
        size="xs"
        className="h-auto min-h-7 max-w-full whitespace-normal text-left"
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
        buttonVariants({ variant: "neutral", size: "xs" }),
        "h-auto min-h-7 max-w-full wrap-anywhere whitespace-normal text-left",
      )}
    >
      <Download size={16} aria-hidden="true" />
      {t(($) => {
        return $.works.apps.desktop.macos;
      })}
    </a>
  );
}

export function ChannelAppDownloads() {
  const { t } = useTranslation();
  const brandName = useGet(brandName$);

  return (
    <section
      aria-label={t(
        ($) => {
          return $.works.apps.title;
        },
        { brandName },
      )}
      className={surfaceVariants({
        className:
          "flex flex-col justify-between overflow-hidden bg-gray-50 lg:flex-row",
      })}
    >
      <article className="flex min-w-0 items-center gap-4 border-b border-border p-5 lg:w-1/2 lg:border-b-0 lg:border-r">
        <img
          src={channelIosAppIllustrationImg}
          alt=""
          width={80}
          height={80}
          className="size-20 shrink-0 object-contain"
        />
        <div className="flex min-w-0 flex-col justify-between gap-1 self-stretch">
          <div className="flex min-h-6 min-w-0 flex-wrap items-center gap-x-2 gap-y-1">
            <h2 className="text-sm font-medium">
              {t(
                ($) => {
                  return $.works.apps.ios.title;
                },
                { brandName },
              )}
            </h2>
            <Badge className="text-xs text-muted-foreground">
              {t(($) => {
                return $.works.apps.ios.beta;
              })}
            </Badge>
          </div>
          <p className="text-xs leading-5 text-muted-foreground">
            {t(($) => {
              return $.works.apps.ios.description;
            })}
          </p>
          <div className="flex min-w-0 flex-wrap items-center gap-2 pt-1">
            <IosDownload />
          </div>
        </div>
      </article>
      <article className="flex min-w-0 items-center gap-4 p-5 lg:w-1/2 lg:justify-end">
        <img
          src={channelDesktopAppIllustrationImg}
          alt=""
          width={720}
          height={440}
          className="size-20 shrink-0 object-contain sm:w-auto"
        />
        <div className="flex min-w-0 flex-col justify-between gap-1 self-stretch">
          <div className="flex min-h-6 min-w-0 flex-wrap items-center gap-x-2 gap-y-1">
            <h2 className="text-sm font-medium">
              {t(
                ($) => {
                  return $.works.apps.desktop.title;
                },
                { brandName },
              )}
            </h2>
          </div>
          <p className="text-xs leading-5 text-muted-foreground">
            {t(($) => {
              return $.works.apps.desktop.description;
            })}
          </p>
          <div className="flex min-w-0 flex-wrap items-center gap-2 pt-1">
            <DesktopDownload />
            <Popover>
              <PopoverTrigger render={<Button variant="neutral" size="xs" />}>
                <Terminal size={16} aria-hidden="true" />
                {t(($) => {
                  return $.remoteDevices.linux;
                })}
              </PopoverTrigger>
              <PopoverContent
                align="end"
                className="w-max max-w-[calc(100vw-2rem)]"
                aria-label={t(($) => {
                  return $.remoteDevices.linux;
                })}
              >
                <LinuxInstall />
              </PopoverContent>
            </Popover>
          </div>
        </div>
      </article>
    </section>
  );
}
