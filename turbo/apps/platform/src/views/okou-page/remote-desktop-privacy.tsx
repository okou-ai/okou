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
import {
  BriefcaseBusiness,
  Cloud,
  Search,
  ShieldCheck,
  Square,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  privacyStyles,
  type DesktopPrivacy,
} from "../../lib/desktop/privacy.ts";
import type { DesktopSignals } from "../../signals/remote-desktop.ts";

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
  const styles = [
    {
      style: "work",
      icon: BriefcaseBusiness,
      label: t(($) => {
        return $.remoteDesktop.privacyWork;
      }),
    },
    {
      style: "cloud",
      icon: Cloud,
      label: t(($) => {
        return $.remoteDesktop.privacyCloud;
      }),
    },
    {
      style: "peek",
      icon: Search,
      label: t(($) => {
        return $.remoteDesktop.privacyPeek;
      }),
    },
    {
      style: "black",
      icon: Square,
      label: t(($) => {
        return $.remoteDesktop.privacyBlack;
      }),
    },
  ] as const;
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
        value={privacy.current}
        onValueChange={(next) => {
          const style = privacyStyles.find((item) => {
            return item === next;
          });
          if (style) {
            select(style);
          }
        }}
      >
        {styles.map(({ style, icon: Icon, label: name }) => {
          return (
            <DropdownMenuRadioItem
              key={style}
              value={style}
              closeOnClick={false}
              disabled={busy}
            >
              <Icon />
              {name}
              <DropdownMenuRadioItemIndicator />
            </DropdownMenuRadioItem>
          );
        })}
      </DropdownMenuRadioGroup>
      <div
        role="status"
        className="max-w-56 px-2 py-1.5 text-xs text-muted-foreground"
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
