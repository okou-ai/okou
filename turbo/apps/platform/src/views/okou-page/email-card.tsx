import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  ChannelConnectButton,
  ChannelMenuButton,
  WorksChannelCardContent,
} from "./components/works-channel-card-content.tsx";
import { ConnectedIndicator } from "./components/connected-indicator.tsx";
import { useLastLoadable, useSet, useGet } from "ccstate-react";
import { Mail } from "lucide-react";
import { surfaceVariants } from "@okouai/ui";
import {
  Popover,
  PopoverContent,
  PopoverClose,
  PopoverTrigger,
} from "@okouai/ui/components/ui/popover";
import {
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from "@okouai/ui/components/ui/tooltip";
import { useTranslation } from "react-i18next";
import {
  addEmailConnection$,
  emailLinkStatus$,
  setEmailConnectDialogOpen$,
} from "../../signals/okou-page/email.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { EmailConnectDialog } from "./email-connect-dialog.tsx";
import { EmailMark } from "./components/email-mark.tsx";

export function EmailCard() {
  const { t } = useTranslation();
  const status = useLastLoadable(emailLinkStatus$);
  const setConnectOpen = useSet(setEmailConnectDialogOpen$);
  const addEmail = useSet(addEmailConnection$);
  const signal = useGet(pageSignal$);
  const emails = status.state === "hasData" ? status.data.emails : [];
  const email = emails[0];
  const address =
    status.state === "hasData" && status.data.configured
      ? status.data.address
      : null;
  return (
    <>
      <div
        data-slot="integration-card"
        className={surfaceVariants({ className: "flex min-w-0 flex-col" })}
      >
        <WorksChannelCardContent
          channel="email"
          loading={status.state === "loading"}
          status={email ? <EmailAccountSummary emails={emails} /> : null}
          icon={<EmailMark />}
          title={t(($) => {
            return $.works.email.title;
          })}
          description={
            <>
              {t(($) => {
                return $.works.channelExamples.email;
              })}
              {address ? (
                <>
                  {" "}
                  <a
                    data-mac-app-link=""
                    href={`mailto:${address}`}
                    className="wrap-anywhere text-foreground underline underline-offset-4 decoration-border transition-colors hover:decoration-current"
                  >
                    {address}
                  </a>
                </>
              ) : null}
            </>
          }
          action={
            email ? (
              <Popover>
                <PopoverTrigger
                  render={
                    <ChannelMenuButton
                      aria-label={t(($) => {
                        return $.works.email.options;
                      })}
                    />
                  }
                />
                <PopoverContent
                  align="end"
                  className="flex w-40 flex-col gap-0.5 p-2"
                >
                  {address ? (
                    <PopoverClose
                      nativeButton={false}
                      role="link"
                      render={
                        <a data-mac-app-link="" href={`mailto:${address}`} />
                      }
                      className="flex w-full items-center gap-2 rounded-md px-3 py-2 text-left text-sm transition-colors hover:bg-state-hover hover:text-accent-foreground"
                    >
                      <Mail size={16} className="shrink-0" aria-hidden="true" />
                      <span className="min-w-0 break-all">{address}</span>
                    </PopoverClose>
                  ) : null}
                  <PopoverClose
                    className="flex w-full items-center gap-2 rounded-md px-3 py-2 text-left text-sm transition-colors hover:bg-state-hover hover:text-accent-foreground"
                    onClick={() => {
                      setConnectOpen(true);
                    }}
                  >
                    {t(($) => {
                      return $.works.email.manage;
                    })}
                  </PopoverClose>
                </PopoverContent>
              </Popover>
            ) : status.state === "hasData" && status.data.configured ? (
              <ChannelConnectButton
                onClick={() => {
                  detach(addEmail(signal), Reason.DomCallback);
                }}
              />
            ) : null
          }
        />
      </div>
      <EmailConnectDialog />
    </>
  );
}

function EmailAccountSummary({
  emails,
}: {
  readonly emails: readonly string[];
}) {
  return (
    <TooltipProvider>
      <Tooltip>
        <TooltipTrigger
          render={
            <span className="flex min-w-0 gap-1.5">
              <ConnectedIndicator
                variant="text"
                wrap
                connectedDetail={emails[0]}
              />
              {emails.length > 1 ? (
                <span className="shrink-0">+{emails.length - 1}</span>
              ) : null}
            </span>
          }
        />
        <TooltipContent>{emails.join(", ")}</TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}
