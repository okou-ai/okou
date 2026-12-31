import { ConnectorConnectionError } from "../../signals/okou-page/settings/connector-accounts.ts";
import { ScopeChanges } from "./components/settings/scope-review-modal.tsx";
import { useConnectorAccountLabel } from "./components/settings/use-connector-account-label.ts";
import {
  Button,
  buttonVariants,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuTrigger,
} from "@okouai/ui";
import { useGet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { switchWorkspaceAndRetry$ } from "../../signals/auth.ts";
import { openClerkAddAccount$ } from "../../signals/clerk-add-account.ts";
import {
  confirmConnectorAuthorization$,
  type ConnectorConfirmation,
} from "../../signals/connectors-page/connector-authorization.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  ConnectorFlowActions,
  ConnectorFlowCard,
  ConnectorRetryLink,
} from "./connector-flow-card.tsx";
import { useOtherMemberships, WorkspaceMenuItems } from "./org-switcher.tsx";

function ConnectedAccount({
  selected,
  workspace,
}: Pick<ConnectorConfirmation, "selected" | "workspace">) {
  const label = useConnectorAccountLabel();
  return selected ? label(selected) : workspace;
}

function ConfirmationNotice({
  workspace,
  user,
}: Pick<ConnectorConfirmation, "workspace" | "user">) {
  const { t } = useTranslation();
  return t(
    ($) => {
      return $.connectors.callback.oauthConfirm;
    },
    { workspace, user },
  );
}

function AuthorizationDetails({
  pending,
  selected,
  changes,
}: ConnectorConfirmation) {
  const { t } = useTranslation();
  const label = useConnectorAccountLabel();
  const { account, source, authMethod, scopes } = pending;
  const adding = account.intent === "add";
  const sourceLabel =
    source === "ios"
      ? t(($) => {
          return $.connectors.authorizationWindow.source.ios;
        })
      : source === "cli"
        ? t(($) => {
            return $.connectors.authorizationWindow.source.cli;
          })
        : t(($) => {
            return $.connectors.authorizationWindow.source.agent;
          });
  return (
    <div className="grid w-full gap-2 rounded-xl bg-muted/60 p-4 text-sm wrap-anywhere mac-window:select-text">
      <p className="font-medium">
        {sourceLabel} ·{" "}
        {authMethod === "oauth"
          ? t(($) => {
              return $.connectors.authorizationWindow.oauth;
            })
          : authMethod}
      </p>
      {selected ? (
        <p>{label(selected)}</p>
      ) : (
        adding && account.displayName && <p>{account.displayName}</p>
      )}
      {changes && <ScopeChanges scopeDiff={changes} />}
      {scopes.length > 0 && (
        <ul className="grid gap-1 text-xs leading-relaxed text-muted-foreground">
          {scopes.map((scope) => {
            return <li key={scope}>{scope}</li>;
          })}
        </ul>
      )}
    </div>
  );
}

export function ConnectorAuthorizationPage({
  threadId,
  ...details
}: ConnectorConfirmation & { readonly threadId: string | null }) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const [request, confirm] = useLoadableSet(confirmConnectorAuthorization$);
  const { pending, workspace, user } = details;
  const { target, account, connector } = pending;
  const adding = account.intent === "add";
  const popup = request.state === "hasData" ? request.data : undefined;
  const connected = popup === "connected";
  const waiting = popup === "opened" || request.state === "loading";
  const failure = request.state === "hasError" ? request.error : null;
  const failed = popup === "blocked" || request.state === "hasError";
  const connectionError =
    failure instanceof ConnectorConnectionError ? failure : null;
  const slug = target.kind === "builtin" ? target.connectorSlug : null;
  const title = t(
    ($) => {
      if (popup === "cancelled") {
        return $.connectors.directed.requestCancelled;
      }
      if (connected) {
        return $.connectors.callback.connected;
      }
      if (failed) {
        return $.connectors.callback.failedTitle;
      }
      if (waiting) {
        return $.connectors.callback.connecting;
      }
      return adding
        ? $.connectors.authorizationWindow.titleConnect
        : $.connectors.authorizationWindow.titleReconnect;
    },
    { connector },
  );
  if (popup === "cancelled" || connectionError) {
    return (
      <ConnectorFlowCard
        connectorSlug={slug}
        status={connectionError ? "error" : "cancelled"}
        title={title}
        description={connectionError?.message ?? connector}
      >
        <ConnectorFlowActions
          threadId={threadId}
          primary={<ConnectorRetryLink slug={slug} />}
        />
      </ConnectorFlowCard>
    );
  }
  if (connected || popup === "opened") {
    return (
      <ConnectorFlowCard
        connectorSlug={slug}
        status={connected ? "success" : "loading"}
        title={title}
        description={
          connected ? (
            <ConnectedAccount {...details} />
          ) : (
            t(
              ($) => {
                return $.connectors.authorizationWindow.description;
              },
              { connector },
            )
          )
        }
      >
        <ConnectorFlowActions threadId={threadId} />
      </ConnectorFlowCard>
    );
  }
  return (
    <ConnectorFlowCard
      connectorSlug={slug}
      status={failed ? "error" : waiting ? "loading" : "idle"}
      title={title}
      description={
        failed ? (
          t(($) => {
            return popup === "blocked"
              ? $.connectors.authorizationWindow.blocked
              : $.connectors.connectDialog.errors.failed;
          })
        ) : (
          <ConfirmationNotice workspace={workspace} user={user} />
        )
      }
    >
      {failed && (
        <p className="text-center text-sm leading-relaxed text-muted-foreground wrap-anywhere">
          <ConfirmationNotice workspace={workspace} user={user} />
        </p>
      )}
      <AuthorizationDetails {...details} />
      <ConnectorFlowActions
        threadId={threadId}
        primary={
          <Button
            disabled={waiting}
            onClick={() => {
              detach(confirm(details, signal), Reason.DomCallback);
            }}
          >
            {t(
              ($) => {
                if (popup === "ready") {
                  return $.connectors.authorizationWindow.open;
                }
                return waiting
                  ? $.connectors.actions.connecting
                  : adding && !failed
                    ? $.connectors.actions.connect
                    : $.connectors.actions.reconnect;
              },
              { connector },
            )}
          </Button>
        }
      />
    </ConnectorFlowCard>
  );
}

export function ConnectorRecoveryPage({
  approval = false,
  threadId = null,
  connectorSlug,
}: {
  readonly approval?: boolean;
  readonly threadId?: string | null;
  readonly connectorSlug?: string | null | undefined;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const memberships = useOtherMemberships();
  const [switching, switchWorkspace] = useLoadableSet(switchWorkspaceAndRetry$);
  const [account, switchAccount] = useLoadableSet(openClerkAddAccount$);
  return (
    <ConnectorFlowCard
      connectorSlug={connectorSlug ?? null}
      status="error"
      title={t(($) => {
        return approval ? $.chat.approval.title : $.connectors.callback.failed;
      })}
      description={t(($) => {
        return approval
          ? $.chat.approval.unavailable
          : $.connectors.callback.oauthRecovery;
      })}
    >
      <ConnectorFlowActions
        threadId={threadId}
        primary={
          <>
            {memberships.length > 0 && (
              <DropdownMenu>
                <DropdownMenuTrigger
                  render={<Button pending={switching.state === "loading"} />}
                >
                  {t(($) => {
                    return $.appShell.sidebar.workspaceSwitcher.switch;
                  })}
                </DropdownMenuTrigger>
                <DropdownMenuContent className="w-64">
                  <WorkspaceMenuItems
                    memberships={memberships}
                    onSwitch={(id) => {
                      detach(switchWorkspace(id, signal), Reason.DomCallback);
                    }}
                  />
                </DropdownMenuContent>
              </DropdownMenu>
            )}
            <Button
              variant={memberships.length > 0 ? "outline" : "default"}
              pending={account.state === "loading"}
              onClick={() => {
                detach(
                  switchAccount(window.location.href, signal),
                  Reason.DomCallback,
                );
              }}
            >
              {t(($) => {
                return $.artifacts.access.switchAccount;
              })}
            </Button>
          </>
        }
      />
    </ConnectorFlowCard>
  );
}

export function ConnectorHandoffPage({
  href,
  connectorSlug,
}: {
  readonly href: string;
  readonly connectorSlug: string | null;
}) {
  const { t } = useTranslation();
  return (
    <ConnectorFlowCard
      connectorSlug={connectorSlug}
      status="loading"
      title={t(($) => {
        return $.connectors.callback.finishing;
      })}
      description={t(($) => {
        return $.connectors.callback.oauthReturn;
      })}
    >
      <a
        href={href}
        target="_blank"
        rel="noopener noreferrer"
        className={buttonVariants({ className: "w-full" })}
      >
        {t(($) => {
          return $.connectors.actions.returnToOkou;
        })}
      </a>
    </ConnectorFlowCard>
  );
}
