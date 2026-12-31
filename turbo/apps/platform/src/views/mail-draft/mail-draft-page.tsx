import { useTranslation } from "react-i18next";
import {
  Button,
  buttonVariants,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuTrigger,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ChevronDown, RotateCcw } from "lucide-react";

import { switchWorkspaceAndRetry$ } from "../../signals/auth.ts";
import type { MailDraftSignals } from "../../signals/chat-page/mail-draft.ts";
import { mailReviewRecovery$ } from "../../signals/external/feature-switch.ts";
import { retryMailReview$ } from "../../signals/mail-draft/mail-draft-page-state.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ProductBrandMark } from "../components/product-brand-mark.tsx";
import { AttachmentLightbox } from "../okou-page/attachment-chips.tsx";
import { MailDraftPanel } from "../okou-page/mail-draft-panel.tsx";
import {
  useOtherMemberships,
  WorkspaceMenuItems,
} from "../okou-page/org-switcher.tsx";
import { Link } from "../router/link.tsx";

function UnavailableMailReview() {
  const { t } = useTranslation();
  const memberships = useOtherMemberships();
  const signal = useGet(pageSignal$);
  const retry = useSet(retryMailReview$);
  const [switching, switchWorkspace] = useLoadableSet(switchWorkspaceAndRetry$);
  const pending = switching.state === "loading";
  return (
    <div className="grid min-w-0 justify-items-center gap-4 text-sm">
      <p role="status" className="text-muted-foreground">
        {switching.state === "hasError"
          ? t(($) => {
              return $.chat.mail.switchFailed;
            })
          : t(($) => {
              return $.chat.mail.reviewUnavailable;
            })}
      </p>
      <div className="flex flex-wrap items-center justify-center gap-2">
        {memberships.length > 0 && (
          <DropdownMenu>
            <DropdownMenuTrigger
              disabled={pending}
              render={<Button pending={pending} />}
            >
              {t(($) => {
                return $.appShell.sidebar.workspaceSwitcher.switch;
              })}
              <ChevronDown />
            </DropdownMenuTrigger>
            <DropdownMenuContent className="w-64">
              <WorkspaceMenuItems
                memberships={memberships}
                onSwitch={(orgId) => {
                  detach(switchWorkspace(orgId, signal), Reason.DomCallback);
                }}
              />
            </DropdownMenuContent>
          </DropdownMenu>
        )}
        <Button variant="neutral" disabled={pending} onClick={retry}>
          <RotateCcw />
          {t(($) => {
            return $.chat.errors.recovery.tryAgain;
          })}
        </Button>
      </div>
    </div>
  );
}

export function MailDraftPage({
  signals,
  validBatchLink = false,
}: {
  readonly signals: MailDraftSignals | null;
  readonly validBatchLink?: boolean;
}) {
  const { t } = useTranslation();
  const unavailable =
    useGet(mailReviewRecovery$) && (signals || validBatchLink) ? (
      <UnavailableMailReview />
    ) : undefined;
  return (
    <main className="fixed inset-0 box-border flex h-viewport max-h-viewport min-h-viewport flex-col overflow-hidden bg-background p-safe">
      <header className="flex h-14 shrink-0 items-center border-b border-border/60 px-2">
        <Link
          pathname="/"
          target="_blank"
          rel="noopener noreferrer"
          className={buttonVariants({ variant: "quiet", size: "sm" })}
        >
          <ProductBrandMark size="compact" />
        </Link>
      </header>
      <div className="mx-auto flex min-h-0 w-full max-w-3xl flex-1 flex-col overflow-hidden sm:my-6 sm:rounded-xl sm:border sm:border-border/60">
        {signals ? (
          <MailDraftPanel signals={signals} unavailableMessage={unavailable} />
        ) : (
          <div className="flex flex-1 items-center justify-center p-6 text-center text-sm text-muted-foreground">
            {unavailable ??
              t(($) => {
                return $.chat.mail.unavailable;
              })}
          </div>
        )}
      </div>
      <AttachmentLightbox />
    </main>
  );
}
