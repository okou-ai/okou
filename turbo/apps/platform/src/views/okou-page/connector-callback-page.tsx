import { Plug, WalletCards } from "lucide-react";
import { useLoadable } from "ccstate-react";
import type { PublicConnectorCatalogIcon } from "@okouai/api-contracts/contracts/connector-catalog";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import { Button, buttonVariants } from "@okouai/ui/components/ui/button";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import {
  CONNECTOR_ICON_SIZE,
  ConnectorFlowActions,
  ConnectorFlowCard,
  ConnectorRetryLink,
} from "./connector-flow-card.tsx";
import { MercuryDisclosure } from "./components/settings/mercury-disclosure.tsx";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";
import { callbackCustomConnector$ } from "../../signals/connectors-page/custom-connector-callback.ts";

type ConnectorCallbackPageStatus = "loading" | "success" | "error";

interface ConnectorCallbackPageProps {
  readonly connectorIcon?: PublicConnectorCatalogIcon | undefined;
  readonly iconContent?: ReactNode;
  readonly connectorSlug: ConnectorSlug | null;
  readonly connectorLabel: string;
  readonly status: ConnectorCallbackPageStatus;
  readonly username: string | null;
  readonly errorMessage: string | null;
  readonly nativeReturnUrl?: string;
}

function linkWalletIcon(label: string) {
  return (
    <WalletCards size={CONNECTOR_ICON_SIZE} role="img" aria-label={label} />
  );
}

export function CustomConnectorCallbackPage(props: ConnectorCallbackPageProps) {
  const loadable = useLoadable(callbackCustomConnector$);
  const connector = loadable.state === "hasData" ? loadable.data : null;
  return (
    <ConnectorCallbackPage
      {...props}
      custom
      connectorLabel={connector?.displayName ?? props.connectorLabel}
      iconContent={
        connector ? (
          <CustomConnectorIcon
            id={connector.id}
            displayName={connector.displayName}
            iconDataUrl={connector.iconDataUrl}
            size={CONNECTOR_ICON_SIZE}
          />
        ) : (
          <Plug
            size={CONNECTOR_ICON_SIZE}
            role="img"
            aria-label={props.connectorLabel}
          />
        )
      }
    />
  );
}

export function ConnectorCallbackPage({
  custom = false,
  connectorIcon,
  iconContent,
  connectorSlug,
  connectorLabel,
  status,
  username,
  errorMessage,
  nativeReturnUrl,
}: ConnectorCallbackPageProps & {
  readonly custom?: boolean;
}): React.JSX.Element {
  const { t } = useTranslation();
  const title =
    status === "success"
      ? t(
          ($) => {
            return $.connectors.callback.connected;
          },
          { connector: connectorLabel },
        )
      : status === "error"
        ? t(
            ($) => {
              return connectorSlug || iconContent
                ? $.connectors.callback.failedTitle
                : $.connectors.callback.failed;
            },
            { connector: connectorLabel },
          )
        : t(
            ($) => {
              return $.connectors.callback.connecting;
            },
            { connector: connectorLabel },
          );

  return (
    <ConnectorFlowCard
      status={status}
      connectorSlug={connectorSlug}
      connectorIcon={connectorIcon}
      iconContent={
        connectorSlug === "link" ? linkWalletIcon(connectorLabel) : iconContent
      }
      title={title}
      description={
        <ConnectorCallbackDescription
          status={status}
          username={username}
          errorMessage={errorMessage}
          nativeReturnUrl={nativeReturnUrl}
        />
      }
    >
      {nativeReturnUrl ? (
        <a
          className={buttonVariants({ className: "w-full" })}
          href={nativeReturnUrl}
        >
          {t(($) => {
            return $.connectors.actions.returnToOkou;
          })}
        </a>
      ) : (
        <ConnectorFlowActions
          primary={
            status === "error" &&
            (connectorSlug || custom) &&
            connectorSlug !== "link" && (
              <ConnectorRetryLink slug={connectorSlug} />
            )
          }
          secondary={status !== "loading" && <CloseWindowButton />}
        />
      )}
      {connectorSlug === "mercury" ? (
        <MercuryDisclosure className="w-full border-t border-border/50 pt-4 text-left" />
      ) : null}
    </ConnectorFlowCard>
  );
}

function ConnectorCallbackDescription({
  status,
  username,
  errorMessage,
  nativeReturnUrl,
}: Pick<
  ConnectorCallbackPageProps,
  "status" | "username" | "errorMessage" | "nativeReturnUrl"
>): string {
  const { t } = useTranslation();
  if (status === "loading") {
    return t(($) => {
      return $.connectors.callback.connectingDescription;
    });
  }
  if (status === "error") {
    const error =
      errorMessage ??
      t(($) => {
        return $.connectors.callback.errorFallback;
      });
    return nativeReturnUrl
      ? t(
          ($) => {
            return $.connectors.callback.nativeErrorDescription;
          },
          { error },
        )
      : error;
  }
  if (username) {
    return nativeReturnUrl
      ? t(
          ($) => {
            return $.connectors.callback.nativeConnectedAs;
          },
          { username },
        )
      : t(
          ($) => {
            return $.connectors.callback.connectedAs;
          },
          { username },
        );
  }
  return nativeReturnUrl
    ? t(($) => {
        return $.connectors.callback.nativeConnectedDescription;
      })
    : t(($) => {
        return $.connectors.callback.connectedDescription;
      });
}

function CloseWindowButton() {
  const { t } = useTranslation();
  return (
    <Button
      variant="quiet"
      onClick={() => {
        window.close();
      }}
    >
      {t(($) => {
        return $.connectors.actions.closeWindow;
      })}
    </Button>
  );
}
