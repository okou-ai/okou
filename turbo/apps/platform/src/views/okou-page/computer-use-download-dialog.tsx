import { LinuxInstall } from "./linux-install.tsx";
import { useLoadable } from "ccstate-react";

import { useTranslation } from "react-i18next";
import { AlertTriangle, Download, Laptop, Plus } from "lucide-react";
import {
  Button,
  Dialog,
  DialogBody,
  DialogTrigger,
  DialogContent,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";

import {
  OKOU_DESKTOP_DOWNLOAD_URL,
  desktopDownloadSupportStatus$,
} from "../../signals/okou-page/computer-use-hosts.ts";

import { computerUseInstallIllustrationImg } from "./platform-assets.ts";

export function DesktopDownload({
  downloadUrl,
  size = "sm",
  variant = "neutral",
}: {
  readonly downloadUrl: string;
  readonly size?: "sm" | "default";
  readonly variant?: "default" | "neutral";
}) {
  const { t } = useTranslation();
  const support = useLoadable(desktopDownloadSupportStatus$);
  return (
    <div className="ml-auto min-w-0">
      {support.state !== "hasData" ? (
        <Button disabled size={size}>
          {t(($) => {
            return $.chat.computerUse.checkingCompatibility;
          })}
        </Button>
      ) : support.data === "unsupported-intel-mac" ? (
        <Button disabled size={size}>
          <AlertTriangle size={16} />
          {t(($) => {
            return $.chat.computerUse.unsupportedIntelMac;
          })}
        </Button>
      ) : (
        <a
          href={downloadUrl}
          target="_blank"
          rel="noreferrer"
          className={buttonVariants({
            variant,
            size,
          })}
        >
          <Download size={16} />
          {t(($) => {
            return $.chat.computerUse.downloadMacos;
          })}
        </a>
      )}
    </div>
  );
}

export function ComputerInstallOptions({
  downloadUrl = OKOU_DESKTOP_DOWNLOAD_URL,
}: {
  readonly downloadUrl?: string;
}) {
  const { t } = useTranslation();
  return (
    <div className="grid min-w-0 gap-4">
      <figure className="flex justify-center rounded-xl bg-muted p-4">
        <img
          src={computerUseInstallIllustrationImg}
          alt=""
          width={216}
          height={132}
          className="h-32 w-auto object-contain"
        />
      </figure>
      <div className="flex flex-wrap items-center gap-2">
        <Laptop size={18} aria-hidden />
        <h3 className="text-sm font-medium">
          {t(($) => {
            return $.remoteDevices.mac;
          })}
        </h3>
        <DesktopDownload downloadUrl={downloadUrl} />
      </div>
      <div className="border-t border-divider pt-4">
        <LinuxInstall />
      </div>
    </div>
  );
}

function InstallNode({ downloadUrl }: { readonly downloadUrl: string }) {
  const { t } = useTranslation();
  return (
    <>
      <DialogHeader>
        <DialogTitle>
          {t(($) => {
            return $.computers.connect;
          })}
        </DialogTitle>
      </DialogHeader>
      <DialogBody>
        <ComputerInstallOptions downloadUrl={downloadUrl} />
      </DialogBody>
    </>
  );
}

export function AddNodeDialog({
  trigger,
  iconOnly = false,
}: {
  readonly trigger?: React.ReactElement;
  readonly iconOnly?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <Dialog>
      <DialogTrigger
        render={
          trigger ?? (
            <Button
              id="remote-directory-add"
              variant="neutral"
              className="ml-auto max-[360px]:gap-1 max-[360px]:px-2 max-[360px]:text-xs"
            />
          )
        }
      >
        <Plus size={16} aria-hidden />
        {!iconOnly &&
          t(($) => {
            return $.computers.connect;
          })}
      </DialogTrigger>
      <AddNodeDialogContent />
    </Dialog>
  );
}

export function AddNodeDialogContent() {
  return (
    <DialogContent maxWidth={560}>
      <InstallNode downloadUrl={OKOU_DESKTOP_DOWNLOAD_URL} />
    </DialogContent>
  );
}

export function ComputerUseDownloadDialog({
  open,
  onOpenChange,
  downloadUrl,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  downloadUrl: string;
}) {
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent
        maxWidth={560}
        scrollable={false}
        contentClassName="flex flex-col"
      >
        <InstallNode downloadUrl={downloadUrl} />
      </DialogContent>
    </Dialog>
  );
}
