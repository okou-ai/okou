import { useLoadableSet } from "ccstate-react/experimental";
import { Button, buttonVariants, cn } from "@okouai/ui";
import { useLastLoadable, useLoadable } from "ccstate-react";
import { ArrowUpRight, Loader2, Wallet } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";

import type {
  WalletActionDescriptor,
  WalletActionSignals,
  WalletConnectSignals,
  WalletApprovalSignals,
} from "../../signals/chat-page/wallet-action-block.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import {
  ChatActionCard,
  ChatActionCardBody,
} from "./components/chat-action-card.tsx";
import { PermissionResult } from "./components/permission-card.tsx";

function WalletCard({
  title,
  description,
  children,
}: {
  readonly title: string;
  readonly description: string;
  readonly children: ReactNode;
}) {
  return (
    <ChatActionCard data-markdown-ui>
      <ChatActionCardBody
        icon={<Wallet size={22} aria-hidden="true" />}
        title={title}
        description={description}
      >
        {children}
      </ChatActionCardBody>
    </ChatActionCard>
  );
}

function WalletActionLink({
  descriptor,
  label,
  waiting = false,
  onClick,
}: {
  readonly descriptor: WalletActionDescriptor;
  readonly label: string;
  readonly waiting?: boolean;
  readonly onClick?: () => void;
}) {
  return (
    <a
      href={descriptor.originalUrl}
      target="_blank"
      rel="noopener noreferrer"
      onClick={onClick}
      className={cn(
        buttonVariants({ variant: "neutral" }),
        "shrink-0 gap-1.5 px-3",
      )}
    >
      {waiting ? (
        <Loader2 size={14} className="animate-spin" aria-hidden="true" />
      ) : null}
      {label}
      <ArrowUpRight size={14} aria-hidden="true" />
    </a>
  );
}

function WalletConnectCard({
  descriptor,
  connect,
}: {
  readonly descriptor: WalletActionDescriptor;
  readonly connect: WalletConnectSignals;
}) {
  const { t } = useTranslation();
  const current = useLoadable(connect.status$);
  const last = useLastLoadable(connect.status$);
  const status =
    current.state === "hasData"
      ? current.data
      : last.state === "hasData"
        ? last.data
        : null;
  const viewSignal = useViewSignal();
  const [continuation, start] = useLoadableSet(connect.start$);
  const busy = continuation.state === "loading";
  const continued = continuation.state === "hasData" && continuation.data;
  const title = t(($) => {
    return $.chat.walletAction.connectTitle;
  });
  const statusLabels = {
    authorized: t(($) => {
      return $.chat.walletAction.authorized;
    }),
    pending: t(($) => {
      return $.chat.walletAction.waiting;
    }),
    expired: t(($) => {
      return $.chat.walletAction.expired;
    }),
    failed: t(($) => {
      return $.chat.walletAction.failed;
    }),
    unavailable: t(($) => {
      return $.chat.walletAction.unavailable;
    }),
  };
  const description =
    continuation.state === "hasError" && status?.status === "authorized"
      ? t(($) => {
          return $.chat.walletAction.callbackFailed;
        })
      : current.state === "hasError" || continuation.state === "hasError"
        ? t(($) => {
            return $.chat.walletAction.checkFailed;
          })
        : status && !continued && (status.status !== "pending" || busy)
          ? statusLabels[status.status]
          : descriptor.hostname;
  const activate = () => {
    if (busy || continuation.state === "hasError" || continued) {
      return;
    }
    detach(
      start(viewSignal),
      Reason.DomCallback,
      "continue after Link wallet authorization",
    );
  };
  return (
    <WalletCard title={title} description={description}>
      {status?.status === "authorized" ? (
        continued ? (
          <PermissionResult allowed>{statusLabels.authorized}</PermissionResult>
        ) : (
          <Button
            className="shrink-0 px-3"
            disabled={continuation.state !== "idle"}
            pending={busy}
            onClick={activate}
          >
            {t(($) => {
              return $.chat.walletAction.continueButton;
            })}
          </Button>
        )
      ) : status && status.status !== "pending" ? null : (
        <WalletActionLink
          descriptor={descriptor}
          label={t(($) => {
            return $.chat.walletAction.connectButton;
          })}
          waiting={busy}
          onClick={activate}
        />
      )}
    </WalletCard>
  );
}

function WalletApprovalCard({
  descriptor,
  approval,
}: {
  readonly descriptor: WalletActionDescriptor;
  readonly approval: WalletApprovalSignals;
}) {
  const { t } = useTranslation();
  const current = useLastLoadable(approval.status$);
  const status =
    current.state === "hasData" ? current.data.status : "unavailable";
  const title = t(($) => {
    return $.chat.walletAction.approveTitle;
  });
  const descriptions = {
    pending: t(($) => {
      return $.chat.walletAction.approvalWaiting;
    }),
    approved: t(($) => {
      return $.chat.walletAction.approvalApproved;
    }),
    continued: t(($) => {
      return $.chat.walletAction.approvalContinued;
    }),
    stopped: t(($) => {
      return $.chat.walletAction.approvalStopped;
    }),
    unavailable: descriptor.hostname,
  };
  return (
    <div>
      <WalletCard title={title} description={descriptions[status]}>
        {status === "pending" || status === "unavailable" ? (
          <WalletActionLink
            descriptor={descriptor}
            label={t(($) => {
              return $.chat.walletAction.approveButton;
            })}
          />
        ) : status === "stopped" ? null : (
          <PermissionResult allowed>
            {t(($) => {
              return $.chat.permissions.allowed;
            })}
          </PermissionResult>
        )}
      </WalletCard>
    </div>
  );
}

export function WalletActionCard({
  signals,
}: {
  readonly signals: WalletActionSignals;
}) {
  const { t } = useTranslation();
  const labels = {
    connect: {
      title: t(($) => {
        return $.chat.walletAction.connectTitle;
      }),
      button: t(($) => {
        return $.chat.walletAction.connectButton;
      }),
    },
    approve: {
      title: t(($) => {
        return $.chat.walletAction.approveTitle;
      }),
      button: t(($) => {
        return $.chat.walletAction.approveButton;
      }),
    },
    continue: {
      title: t(($) => {
        return $.chat.walletAction.continueTitle;
      }),
      button: t(($) => {
        return $.chat.walletAction.continueButton;
      }),
    },
  }[signals.action];

  if (signals.connect) {
    return <WalletConnectCard descriptor={signals} connect={signals.connect} />;
  }
  if (signals.approval) {
    return (
      <WalletApprovalCard descriptor={signals} approval={signals.approval} />
    );
  }

  return (
    <WalletCard title={labels.title} description={signals.hostname}>
      <WalletActionLink descriptor={signals} label={labels.button} />
    </WalletCard>
  );
}
