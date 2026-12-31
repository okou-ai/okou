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
import { ConnectorFlowCard } from "./connector-flow-card.tsx";
import { useOtherMemberships, WorkspaceMenuItems } from "./org-switcher.tsx";

export function ConnectorAuthorizationPage(details: ConnectorConfirmation) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const [request, confirm] = useLoadableSet(confirmConnectorAuthorization$);
  const { pending, workspace, user, selected, changes } = details;
  const label = useConnectorAccountLabel();
  const { target, account, connector, source, authMethod, scopes } = pending;
  const adding = account.intent === "add";
  const popup = request.state === "hasData" ? request.data : undefined;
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
  const title = adding
    ? t(
        ($) => {
          return $.connectors.authorizationWindow.titleConnect;
        },
        { connector },
      )
    : t(
        ($) => {
          return $.connectors.authorizationWindow.titleReconnect;
        },
        { connector },
      );
  return (
    <ConnectorFlowCard
      connectorSlug={target.kind === "builtin" ? target.connectorSlug : null}
      connectorIcon={undefined}
      title={title}
      description={t(
        ($) => {
          return $.connectors.callback.oauthConfirm;
        },
        {
          workspace,
          user,
        },
      )}
    >
      <div className="grid w-full gap-2 text-sm wrap-anywhere mac-window:select-text">
        <p>
          {sourceLabel} · {authMethod}
        </p>
        {selected ? (
          <p>{label(selected)}</p>
        ) : (
          adding && <p>{account.displayName}</p>
        )}
        {changes && <ScopeChanges scopeDiff={changes} />}
        {scopes.length > 0 && (
          <ul className="text-xs text-muted-foreground">
            {scopes.map((scope) => {
              return <li key={scope}>{scope}</li>;
            })}
          </ul>
        )}
      </div>
      {popup === "blocked" && (
        <p role="alert">
          {t(($) => {
            return $.connectors.connectDialog.errors.authorizationWindow;
          })}
        </p>
      )}
      {request.state === "hasError" && (
        <p role="alert">
          {t(($) => {
            return $.connectors.callback.oauthRecovery;
          })}
        </p>
      )}
      {popup === "connected" ? (
        <p role="status">
          {t(
            ($) => {
              return $.connectors.callback.connected;
            },
            { connector },
          )}
        </p>
      ) : popup === "expired" ? (
        <p role="alert">
          {t(($) => {
            return $.connectors.callback.oauthRecovery;
          })}
        </p>
      ) : popup === "opened" ? (
        <p role="status">
          {t(
            ($) => {
              return $.connectors.authorizationWindow.description;
            },
            { connector },
          )}
        </p>
      ) : (
        <Button
          pending={request.state === "loading"}
          disabled={request.state === "loading"}
          onClick={() => {
            detach(confirm(details, signal), Reason.DomCallback);
          }}
        >
          {adding
            ? t(($) => {
                return $.connectors.actions.connect;
              })
            : t(($) => {
                return $.connectors.actions.reconnect;
              })}
        </Button>
      )}
    </ConnectorFlowCard>
  );
}

export function ConnectorRecoveryPage({
  approval = false,
}: {
  approval?: boolean;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const memberships = useOtherMemberships();
  const [switching, switchWorkspace] = useLoadableSet(switchWorkspaceAndRetry$);
  const [account, switchAccount] = useLoadableSet(openClerkAddAccount$);
  return (
    <ConnectorFlowCard
      connectorSlug={null}
      connectorIcon={undefined}
      title={t(($) => {
        return approval ? $.chat.approval.title : $.connectors.callback.failed;
      })}
      description={t(($) => {
        return approval
          ? $.chat.approval.unavailable
          : $.connectors.callback.oauthRecovery;
      })}
    >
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
        variant="outline"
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
    </ConnectorFlowCard>
  );
}

export function ConnectorHandoffPage({ href }: { readonly href: string }) {
  const { t } = useTranslation();
  return (
    <ConnectorFlowCard
      connectorSlug={null}
      connectorIcon={undefined}
      title={t(($) => {
        return $.connectors.callback.finishing;
      })}
      description={t(($) => {
        return $.connectors.callback.oauthReturn;
      })}
    >
      <a
        href={href}
        rel="noreferrer"
        className={buttonVariants({ variant: "outline" })}
      >
        {t(($) => {
          return $.connectors.actions.returnToOkou;
        })}
      </a>
    </ConnectorFlowCard>
  );
}
