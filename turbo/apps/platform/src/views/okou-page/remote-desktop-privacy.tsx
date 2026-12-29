import {
  DropdownMenuCheckboxItem,
  DropdownMenuCheckboxItemIndicator,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuSeparator,
  DropdownMenuSub,
  DropdownMenuSubContent,
  DropdownMenuSubTrigger,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { ChevronRight, ShieldCheck } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  privacyStyles,
  type DesktopPrivacy,
} from "../../lib/desktop/privacy.ts";
import { platformStaticAssetUrl } from "../../lib/static-assets.ts";
import type { DesktopSignals } from "../../signals/remote-desktop.ts";

const coverStyles = privacyStyles.filter((style) => {
  return style !== "off";
});

const previewUrls = Object.freeze({
  work: platformStaticAssetUrl(
    "views/okou-page/assets/privacy-screen/work-ee99a6aa4aa7.png",
  ),
  cloud: platformStaticAssetUrl(
    "views/okou-page/assets/privacy-screen/cloud-3609590a3b4a.png",
  ),
  peek: platformStaticAssetUrl(
    "views/okou-page/assets/privacy-screen/peek-87ce448c50b4.png",
  ),
  black: platformStaticAssetUrl(
    "views/okou-page/assets/privacy-screen/black-533be88ae775.png",
  ),
});

function PrivacyHint({ privacy }: { readonly privacy: DesktopPrivacy }) {
  const { t } = useTranslation();
  if (privacy.pending) {
    return t(($) => {
      return $.remoteDesktop.privacyWaiting;
    });
  }
  switch (privacy.event) {
    case "locked": {
      return t(($) => {
        return $.remoteDesktop.privacyLocked;
      });
    }
    case "lockFailed": {
      return t(($) => {
        return $.remoteDesktop.privacyLockFailed;
      });
    }
    case "unavailable": {
      return t(($) => {
        return $.remoteDesktop.privacyUnavailable;
      });
    }
    default: {
      return privacy.current === "off"
        ? t(($) => {
            return $.remoteDesktop.privacyChoose;
          })
        : t(($) => {
            return $.remoteDesktop.privacyHint;
          });
    }
  }
}

export function PrivacyChoices({
  signals,
  compact,
}: {
  readonly signals: DesktopSignals;
  readonly compact?: boolean;
}) {
  const { t } = useTranslation();
  const catalog = useGet(signals.displays$);
  const select = useSet(signals.selectPrivacy$);
  const privacy = catalog?.privacy;
  if (!privacy) {
    return null;
  }
  const label = t(($) => {
    return $.remoteDesktop.privacy;
  });
  const labels = {
    work: t(($) => {
      return $.remoteDesktop.privacyWork;
    }),
    cloud: t(($) => {
      return $.remoteDesktop.privacyCloud;
    }),
    peek: t(($) => {
      return $.remoteDesktop.privacyPeek;
    }),
    black: t(($) => {
      return $.remoteDesktop.privacyBlack;
    }),
  };
  const busy =
    Boolean(privacy.pending) || (catalog.selected !== 0 && !catalog.ready);
  const choices = (
    <>
      <DropdownMenuCheckboxItem
        checked={privacy.current !== "off"}
        disabled={busy}
        onCheckedChange={(checked) => {
          select(checked ? privacy.last : "off");
        }}
        closeOnClick={false}
      >
        <ShieldCheck />
        {label}
        <DropdownMenuCheckboxItemIndicator className="text-primary" />
      </DropdownMenuCheckboxItem>
      <DropdownMenuRadioGroup
        className="grid w-60 max-w-full grid-cols-2 gap-x-1 px-1"
        value={privacy.current}
        onValueChange={(next) => {
          const style = coverStyles.find((item) => {
            return item === next;
          });
          if (style) {
            select(style);
          }
        }}
      >
        {coverStyles.map((style) => {
          return (
            <DropdownMenuRadioItem
              key={style}
              value={style}
              className="group min-w-0 flex-col gap-1 px-1 text-center text-xs"
              closeOnClick={false}
              disabled={busy}
            >
              <span className="relative block w-full">
                <img
                  src={previewUrls[style]}
                  width={252}
                  height={144}
                  alt=""
                  draggable={false}
                  className="aspect-[7/4] w-full rounded-lg border-(length:--border-width-emphasis) border-transparent object-cover group-aria-checked:border-primary"
                />
                <DropdownMenuRadioItemIndicator className="absolute end-1 top-1 hidden size-5 rounded-full bg-primary text-primary-foreground group-aria-checked:flex" />
              </span>
              {labels[style]}
            </DropdownMenuRadioItem>
          );
        })}
      </DropdownMenuRadioGroup>
      <div
        role="status"
        className="max-w-60 px-2 py-1.5 text-xs text-muted-foreground"
      >
        <PrivacyHint privacy={privacy} />
      </div>
    </>
  );
  if (compact) {
    return (
      <DropdownMenuSub>
        <DropdownMenuSubTrigger>
          <ShieldCheck />
          {label}
          <ChevronRight aria-hidden className="ml-auto text-muted-foreground" />
        </DropdownMenuSubTrigger>
        <DropdownMenuSubContent>{choices}</DropdownMenuSubContent>
      </DropdownMenuSub>
    );
  }
  return (
    <>
      <DropdownMenuSeparator />
      {choices}
    </>
  );
}
