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
import { managedByDesktop } from "../../lib/desktop-chat.ts";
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
  const { pending, workspace, user } = details;
  const { target, account, connector, source, authMethod, scopes } = pending;
  const adding = account.intent === "add";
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
      <div className="grid w-full gap-2 text-sm wrap-anywhere">
        <p>
          {source === "ios" ? "iOS" : source === "cli" ? "CLI" : "Agent"} ·{" "}
          {authMethod}
        </p>
        <p>{adding ? account.displayName : account.connectionId}</p>
        {scopes.length > 0 && (
          <ul className="max-h-40 overflow-y-auto text-xs text-muted-foreground">
            {scopes.map((scope) => {
              return <li key={scope}>{scope}</li>;
            })}
          </ul>
        )}
      </div>
      {request.state === "hasError" && (
        <p role="alert">
          {t(($) => {
            return $.connectors.callback.oauthRecovery;
          })}
        </p>
      )}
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
    </ConnectorFlowCard>
  );
}

export function ConnectorRecoveryPage() {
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
        return $.connectors.callback.failed;
      })}
      description={t(($) => {
        return $.connectors.callback.oauthRecovery;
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
      {!managedByDesktop() && (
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
      )}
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
