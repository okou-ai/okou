import { workspaceComputers$ } from "../../signals/external/feature-switch.ts";
import type { OrgResponse } from "@okouai/api-contracts/contracts/orgs";
import { computerAllowance$ } from "../../signals/remote-devices.ts";
import { openSettingsBillingPlansDialog$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { LinuxInstall } from "./linux-install.tsx";
import { useLastResolved, useGet, useLoadable, useSet } from "ccstate-react";

import { useTranslation } from "react-i18next";
import { AlertTriangle, Download, Laptop, Plus } from "lucide-react";
import {
  Button,
  Dialog,
  DialogBody,
  DialogTrigger,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogFooter,
  DialogTitle,
} from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";

import {
  OKOU_DESKTOP_DOWNLOAD_URL,
  desktopDownloadSupportStatus$,
} from "../../signals/okou-page/computer-use-hosts.ts";

import { computerUseInstallIllustrationImg } from "./platform-assets.ts";

function DesktopDownload({ downloadUrl }: { readonly downloadUrl: string }) {
  const { t } = useTranslation();
  const support = useLoadable(desktopDownloadSupportStatus$);
  return (
    <div className="ml-auto min-w-0">
      {support.state !== "hasData" ? (
        <Button disabled>
          {t(($) => {
            return $.chat.computerUse.checkingCompatibility;
          })}
        </Button>
      ) : support.data === "unsupported-intel-mac" ? (
        <Button disabled>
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
            variant: "neutral",
            size: "sm",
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

function ComputerLimitNotice({
  limit,
  admin,
  upgrade: next,
}: {
  readonly limit: number;
  readonly admin: boolean;
  readonly upgrade: OrgResponse["computerUpgrade"];
}) {
  const { t } = useTranslation();
  const openPlans = useSet(openSettingsBillingPlansDialog$);
  const pageSignal = useGet(pageSignal$);
  const upgrade = next && admin;
  const plan =
    next?.tier === "pro"
      ? t(($) => {
          return $.billing.plans.pro.name;
        })
      : t(($) => {
          return $.billing.plans.team.name;
        });
  return (
    <>
      <DialogHeader>
        <DialogTitle>
          {t(($) => {
            return $.computers.fullTitle;
          })}
        </DialogTitle>
        <DialogDescription>
          {next
            ? t(
                ($) => {
                  return $.computers.fullUpgrade;
                },
                {
                  limit,
                  plan,
                  next: next.limit,
                },
              )
            : t(
                ($) => {
                  return $.computers.fullRemove;
                },
                { limit },
              )}
          {next && !admin && (
            <span className="mt-2 block">
              {t(($) => {
                return $.computers.fullAdmin;
              })}
            </span>
          )}
        </DialogDescription>
      </DialogHeader>
      <DialogFooter>
        <DialogClose
          render={<Button variant={upgrade ? "outline" : "default"} />}
        >
          {upgrade
            ? t(($) => {
                return $.remoteDevices.cancel;
              })
            : t(($) => {
                return $.actions.close;
              })}
        </DialogClose>
        {upgrade && (
          <DialogClose
            render={<Button />}
            onClick={() => {
              detach(
                openPlans("computer_limit", pageSignal),
                Reason.DomCallback,
              );
            }}
          >
            {t(
              ($) => {
                return $.billing.plans.upgradeTo;
              },
              { plan },
            )}
          </DialogClose>
        )}
      </DialogFooter>
    </>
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
  const separate = useGet(workspaceComputers$);
  const { t } = useTranslation();
  const allowance = useLastResolved(computerAllowance$);
  if (allowance && allowance.used >= allowance.limit) {
    return (
      <ComputerLimitNotice
        limit={allowance.limit}
        upgrade={allowance.upgrade}
        admin={allowance.admin}
      />
    );
  }
  return (
    <>
      <DialogHeader>
        <DialogTitle>
          {t(($) => {
            return separate ? $.computers.connect : $.remoteDevices.addNode;
          })}
        </DialogTitle>
      </DialogHeader>
      <DialogBody>
        <ComputerInstallOptions downloadUrl={downloadUrl} />
        {separate && allowance && (
          <p className="mt-4 text-xs text-muted-foreground">
            {t(
              ($) => {
                return $.computers.registered;
              },
              { used: allowance.used, limit: allowance.limit },
            )}
          </p>
        )}
      </DialogBody>
    </>
  );
}

export function AddNodeDialog({
  trigger,
}: {
  readonly trigger?: React.ReactElement;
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
        {t(($) => {
          return $.computers.connect;
        })}
      </DialogTrigger>
      <DialogContent maxWidth={560}>
        <InstallNode downloadUrl={OKOU_DESKTOP_DOWNLOAD_URL} />
      </DialogContent>
    </Dialog>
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
