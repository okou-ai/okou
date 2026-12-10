import { useGet, useLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Download, QrCode, X } from "lucide-react";
import { QRCodeSVG } from "qrcode.react";
import { Badge, Button, IconButton, surfaceVariants } from "@okouai/ui";
import {
  Popover,
  PopoverClose,
  PopoverContent,
  PopoverTrigger,
} from "@okouai/ui/components/ui/popover";
import { buttonVariants } from "@okouai/ui/components/ui/button";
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
        <div className="mt-3 flex justify-center rounded-lg bg-white p-2">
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
      className={buttonVariants({
        variant: "neutral",
        size: "xs",
        className: "h-auto min-h-7 max-w-full whitespace-normal text-left",
      })}
    >
      <Download size={16} aria-hidden="true" />
      {t(($) => {
        return $.chat.computerUse.downloadMacos;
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
          "relative grid grid-cols-1 gap-x-10 gap-y-5 bg-gray-50 p-5 lg:grid-cols-2 lg:gap-y-1",
      })}
    >
      <span
        aria-hidden="true"
        className="pointer-events-none absolute inset-y-5 left-1/2 hidden border-l border-border lg:block"
      />
      <article className="grid min-w-0 grid-cols-[5rem_minmax(0,1fr)] gap-x-4 gap-y-1 border-b border-border pb-5 lg:row-span-3 lg:grid-rows-subgrid lg:border-b-0 lg:pb-0">
        <img
          src={channelIosAppIllustrationImg}
          alt=""
          width={80}
          height={80}
          className="row-span-3 size-20 self-center object-contain"
        />
        <div className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1">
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
      </article>
      <article className="grid min-w-0 grid-cols-[5rem_minmax(0,1fr)] gap-x-4 gap-y-1 lg:row-span-3 lg:grid-rows-subgrid">
        <img
          src={channelDesktopAppIllustrationImg}
          alt=""
          width={80}
          height={80}
          className="row-span-3 size-20 self-center object-contain"
        />
        <div className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1">
          <h2 className="text-sm font-medium">
            {t(
              ($) => {
                return $.works.apps.desktop.title;
              },
              { brandName },
            )}
          </h2>
          <span className="text-xs text-muted-foreground">
            {t(($) => {
              return $.works.apps.desktop.requirement;
            })}
          </span>
        </div>
        <p className="text-xs leading-5 text-muted-foreground">
          {t(($) => {
            return $.works.apps.desktop.description;
          })}
        </p>
        <div className="flex min-w-0 flex-wrap items-center gap-2 pt-1">
          <DesktopDownload />
        </div>
      </article>
    </section>
  );
}
