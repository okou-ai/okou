import type { ChatActionView } from "@okouai/api-contracts/contracts/chat-actions";
import { connectorSlugSchema } from "@okouai/api-contracts/contracts/connector-identity";
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  buttonVariants,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { connectorDisplayName } from "../../signals/connectors-page/connector-display-name.ts";
import { Link } from "../router/link.tsx";
import {
  ConnectorFlowCard,
  ConnectorFlowActions,
  ConnectorRetryLink,
} from "./connector-flow-card.tsx";

// Reopening a receipt must not initiate a new authorization or imply that
// the account is still connected. The action only records its own outcome.
export function ConnectorRequestPage({
  view,
}: {
  readonly view: ChatActionView;
}) {
  const { t } = useTranslation();
  const { status, request, dialog, continued, threadId } = view;
  const target = dialog.connectorTarget;
  const slug =
    request.actionType === "connector.connect"
      ? (connectorSlugSchema.safeParse(request.arguments.connectorSlug).data ??
        null)
      : target?.kind === "builtin"
        ? target.connectorSlug
        : null;
  const custom =
    !slug &&
    (target?.kind === "custom" || request.actionType === "connector.connect");
  const name = connectorDisplayName(custom ? "custom" : slug);
  const title = {
    completed: t(($) => {
      return $.connectors.directed.requestCompleted;
    }),
    expired: t(($) => {
      return $.connectors.directed.requestExpired;
    }),
    cancelled: t(($) => {
      return $.connectors.directed.requestCancelled;
    }),
    denied: t(($) => {
      return $.chat.approval.denied;
    }),
    approved: t(($) => {
      return $.chat.approval.approved;
    }),
    pending: t(($) => {
      return $.chat.approval.title;
    }),
  }[status];
  const description = continued
    ? name +
      " · " +
      t(($) => {
        return $.chat.approval.queued;
      })
    : name;
  const expired = status === "expired";
  const success = status === "completed" || status === "approved";
  return (
    <ConnectorFlowCard
      status={success ? "success" : expired ? "error" : "cancelled"}
      connectorSlug={slug}
      title={title}
      description={description}
    >
      <ConnectorFlowActions
        threadId={threadId}
        secondary={
          request.actionType === "connector.connect" && (
            <Dialog>
              <DialogTrigger render={<Button variant="quiet" />}>
                {t(($) => {
                  return $.chat.approval.details;
                })}
              </DialogTrigger>
              <DialogContent maxWidth="md">
                <DialogHeader>
                  <DialogTitle className="wrap-anywhere">
                    {dialog.title}
                  </DialogTitle>
                  <DialogDescription className="wrap-anywhere">
                    {dialog.description}
                  </DialogDescription>
                </DialogHeader>
                {dialog.details.map((item) => {
                  return (
                    <p key={item} className="text-sm wrap-anywhere">
                      {item}
                    </p>
                  );
                })}
              </DialogContent>
            </Dialog>
          )
        }
        primary={
          expired && (slug || custom) && <ConnectorRetryLink slug={slug} />
        }
      />
    </ConnectorFlowCard>
  );
}

export function InvalidActionPage() {
  const { t } = useTranslation();
  return (
    <ConnectorFlowCard
      status="error"
      title={t(($) => {
        return $.connectors.providerConnect.common.invalidLink;
      })}
      description={t(($) => {
        return $.chat.approval.unavailable;
      })}
    >
      <ConnectorFlowActions
        secondary={
          <Link
            pathname="/workflows"
            className={buttonVariants({ variant: "quiet" })}
          >
            {t(($) => {
              return $.shared.notFound.browse;
            })}
          </Link>
        }
      />
    </ConnectorFlowCard>
  );
}
