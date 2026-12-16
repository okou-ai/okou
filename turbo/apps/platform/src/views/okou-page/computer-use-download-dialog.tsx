import type { OrgResponse } from "@okouai/api-contracts/contracts/orgs";
import { computerAllowance$ } from "../../signals/remote-devices.ts";
import { openSettingsBillingPlansDialog$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { LinuxInstall } from "./linux-install.tsx";
import { computersEnabled$ } from "../../signals/computers.ts";
import { useLastResolved, useGet, useLoadable, useSet } from "ccstate-react";
import type { ComponentProps } from "react";
import { RemoteBackButton, RemoteDialogFooter } from "./remote-form-footer.tsx";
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
import { computerUseProductName$ } from "../../signals/branding.ts";
import {
  computerUseSetupStep$,
  setComputerUseSetupStep$,
} from "../../signals/computer-use-setup.ts";
import {
  OKOU_DESKTOP_DOWNLOAD_URL,
  desktopDownloadSupportStatus$,
} from "../../signals/okou-page/computer-use-hosts.ts";
import { ComputerUseChatIllustration } from "./computer-use-chat-illustration.tsx";
import {
  computerUseInstallIllustrationImg,
  computerUsePermissionsIllustrationImg,
} from "./platform-assets.ts";

function ChatSetupVisual() {
  return (
    <figure className="flex h-44 items-center justify-center rounded-xl bg-gray-50 p-3">
      <ComputerUseChatIllustration />
    </figure>
  );
}

function DesktopDownload({
  downloadUrl,
  compact,
}: {
  readonly downloadUrl: string;
  readonly compact?: boolean;
}) {
  const { t } = useTranslation();
  const support = useLoadable(desktopDownloadSupportStatus$);
  return (
    <div
      className={
        compact
          ? "ml-auto min-w-0"
          : "grid w-full min-w-0 justify-items-start gap-3 sm:flex-1"
      }
    >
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
            size: compact ? "sm" : "default",
          })}
        >
          <Download size={16} />
          {t(($) => {
            return $.chat.computerUse.downloadMacos;
          })}
        </a>
      )}
      {!compact && (
        <p className="text-xs leading-5 text-muted-foreground">
          {t(($) => {
            return $.chat.computerUse.macosRequirement;
          })}
        </p>
      )}
    </div>
  );
}

function DesktopSetupVisual({
  step,
  downloadUrl,
}: {
  readonly step: "install" | "permissions";
  readonly downloadUrl: string;
}) {
  return (
    <div className="flex min-h-44 flex-col items-center justify-center gap-5 rounded-xl bg-gray-50 p-4 sm:flex-row sm:gap-6">
      <figure className="flex shrink-0 justify-center">
        <img
          src={
            step === "install"
              ? computerUseInstallIllustrationImg
              : computerUsePermissionsIllustrationImg
          }
          alt=""
          width={step === "install" ? 208 : 144}
          height={step === "install" ? 127 : 144}
          className={
            step === "install"
              ? "h-28 w-44 object-contain sm:h-32 sm:w-52"
              : "size-28 object-contain sm:size-36"
          }
        />
      </figure>
      {step === "install" && <DesktopDownload downloadUrl={downloadUrl} />}
    </div>
  );
}

function SetupProgress({ currentStep }: { readonly currentStep: number }) {
  return (
    <div className="flex gap-2" aria-hidden="true">
      {[1, 2, 3].map((number) => {
        return (
          <div
            key={number}
            className={
              number <= currentStep
                ? "h-1 flex-1 rounded-full bg-primary"
                : "h-1 flex-1 rounded-full bg-muted"
            }
          />
        );
      })}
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

function InstallNode({ downloadUrl }: { readonly downloadUrl: string }) {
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
            return $.remoteDevices.addNode;
          })}
        </DialogTitle>
      </DialogHeader>
      <DialogBody>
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
            <DesktopDownload downloadUrl={downloadUrl} compact />
          </div>
          <div className="border-t border-divider pt-4">
            <LinuxInstall />
          </div>
        </div>
      </DialogBody>
    </>
  );
}

export function AddNodeDialog() {
  const { t } = useTranslation();
  return (
    <Dialog>
      <DialogTrigger
        render={
          <Button
            id="remote-directory-add"
            size="sm"
            variant="neutral"
            className="ml-auto h-9 gap-2"
          />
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
  finalFocus,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  downloadUrl: string;
  finalFocus?: ComponentProps<typeof DialogContent>["finalFocus"];
}) {
  const sidebar = useLastResolved(computersEnabled$);
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent
        maxWidth={560}
        scrollable={false}
        contentClassName="flex flex-col"
        finalFocus={finalFocus}
      >
        {sidebar ? (
          <InstallNode downloadUrl={downloadUrl} />
        ) : (
          <ComputerUseGuideContent downloadUrl={downloadUrl} />
        )}
      </DialogContent>
    </Dialog>
  );
}

function ComputerUseGuideContent({
  downloadUrl,
}: {
  readonly downloadUrl: string;
}) {
  const { t } = useTranslation();
  const productName = useGet(computerUseProductName$);
  const step = useGet(computerUseSetupStep$);
  const setStep = useSet(setComputerUseSetupStep$);
  const copy = {
    install: {
      title: t(($) => {
        return $.chat.computerUse.setupSteps.installTitle;
      }),
      description: t(
        ($) => {
          return $.chat.computerUse.setupSteps.installDescription;
        },
        {
          desktopProductName: productName,
        },
      ),
      number: 1,
    },
    permissions: {
      title: t(($) => {
        return $.chat.computerUse.setupSteps.permissionsTitle;
      }),
      description: t(($) => {
        return $.chat.computerUse.setupSteps.permissionsDescription;
      }),
      number: 2,
    },
    chat: {
      title: t(($) => {
        return $.chat.computerUse.setupSteps.chatTitle;
      }),
      description: t(($) => {
        return $.chat.computerUse.setupSteps.chatDescription;
      }),
      number: 3,
    },
  }[step];

  return (
    <>
      <DialogHeader className="shrink-0 gap-2.5 text-left">
        <div className="flex items-center justify-between gap-3 pr-8">
          <DialogTitle className="min-w-0 break-words">
            {copy.title}
          </DialogTitle>
          <span
            aria-live="polite"
            className="shrink-0 text-sm leading-6 tabular-nums text-muted-foreground"
          >
            {copy.number} / 3
          </span>
        </div>
        <SetupProgress currentStep={copy.number} />
        <DialogDescription>{copy.description}</DialogDescription>
      </DialogHeader>
      <DialogBody className="grid auto-rows-min content-start gap-4">
        {step === "chat" ? (
          <ChatSetupVisual />
        ) : (
          <DesktopSetupVisual step={step} downloadUrl={downloadUrl} />
        )}
      </DialogBody>
      <RemoteDialogFooter>
        {step !== "install" && (
          <RemoteBackButton
            onClick={() => {
              return setStep(step === "chat" ? "permissions" : "install");
            }}
          />
        )}
        {step === "chat" ? (
          <DialogClose render={<Button />}>
            {t(($) => {
              return $.chat.computerUse.setupSteps.done;
            })}
          </DialogClose>
        ) : (
          <Button
            onClick={() => {
              return setStep(step === "install" ? "permissions" : "chat");
            }}
          >
            {t(($) => {
              return $.remoteControlSetup.next;
            })}
          </Button>
        )}
      </RemoteDialogFooter>
    </>
  );
}
