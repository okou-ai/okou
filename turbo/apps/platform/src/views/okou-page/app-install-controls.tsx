import { Button, CopyButton } from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { cn } from "@okouai/ui/lib/utils";
import { useGet, useLoadable } from "ccstate-react";
import {
  AlertTriangle,
  Check,
  Copy,
  Download,
  Link2,
  type LucideIcon,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  desktopDownloadSupportStatus$,
  installDevice$,
  OKOU_DESKTOP_DOWNLOAD_URL,
} from "../../signals/okou-page/computer-use-hosts.ts";

const LINUX_INSTALL_COMMAND = "curl -fsSL https://node.okou.ai | sh";

// The longest translations wrap inside a narrow row instead of leaving it.
const installControlClassName =
  "h-auto min-h-8 max-w-full py-1.5 wrap-anywhere whitespace-normal text-left";

interface InstallControlProps {
  /** The one action this page recommends. */
  readonly primary?: boolean;
  /** Runs when the member takes the download, the link or the command. */
  readonly onInstall?: () => void;
}

function CopyInstaller({
  text,
  label,
  icon: Icon,
  primary,
  onInstall,
}: InstallControlProps & {
  readonly text: string;
  readonly label: string;
  readonly icon: LucideIcon;
}) {
  const { t } = useTranslation();
  return (
    <CopyButton
      text={text}
      render={({ onClick, ...props }, { copied }) => {
        return (
          <Button
            {...props}
            // The text names the button, both before and after copying.
            aria-label={undefined}
            variant={primary ? "default" : "neutral"}
            size="sm"
            className={installControlClassName}
            onClick={(event) => {
              onClick?.(event);
              onInstall?.();
            }}
          >
            {copied ? <Check aria-hidden /> : <Icon aria-hidden />}
            {copied
              ? t(($) => {
                  return $.chat.toasts.copied;
                })
              : label}
          </Button>
        );
      }}
    />
  );
}

function MacDownload({ primary, onInstall }: InstallControlProps) {
  const { t } = useTranslation();
  const support = useLoadable(desktopDownloadSupportStatus$);
  if (support.state !== "hasData") {
    return (
      <Button
        variant="neutral"
        size="sm"
        className={installControlClassName}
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
        className={installControlClassName}
        disabled
      >
        <AlertTriangle aria-hidden />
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
        buttonVariants({
          variant: primary ? "default" : "neutral",
          size: "sm",
        }),
        installControlClassName,
      )}
      onClick={onInstall}
    >
      <Download aria-hidden />
      {t(($) => {
        return $.chat.computerUse.downloadMacos;
      })}
    </a>
  );
}

/** A phone cannot open the installer, and the Mac app already has it. */
export function MacInstallControl(props: InstallControlProps) {
  const { t } = useTranslation();
  const device = useGet(installDevice$);
  if (device === "other" || device === "linux") {
    return <MacDownload {...props} />;
  }
  return (
    <CopyInstaller
      {...props}
      text={OKOU_DESKTOP_DOWNLOAD_URL}
      icon={Link2}
      label={t(($) => {
        return $.works.apps.mac.copyLink;
      })}
    />
  );
}

export function LinuxInstallControl(props: InstallControlProps) {
  const { t } = useTranslation();
  return (
    <CopyInstaller
      {...props}
      text={LINUX_INSTALL_COMMAND}
      icon={Copy}
      label={t(($) => {
        return $.remoteDevices.copyCommand;
      })}
    />
  );
}

export function LinuxInstallCommand() {
  return (
    <code
      dir="ltr"
      className="block rounded-lg bg-muted px-3 py-2.5 font-mono text-xs wrap-anywhere select-all"
    >
      {LINUX_INSTALL_COMMAND}
    </code>
  );
}
