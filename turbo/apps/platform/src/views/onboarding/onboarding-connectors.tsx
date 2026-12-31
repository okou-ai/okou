import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { useLoadableSet } from "ccstate-react/experimental";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { ChevronRight, Loader2, Plus } from "lucide-react";
import { cn, Button, Card, surfaceVariants } from "@okouai/ui";
import {
  connectorSlugSchema,
  type ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import {
  connectBuiltinConnectorNoAuth$,
  connectBuiltinConnectorOAuthAuthCode$,
  builtinPollingOAuthDeviceAuthSlug$,
  getBuiltinConnectorStatusDirectConnectMethod,
  selectedBuiltinConnectorCatalogItem$,
  selectedBuiltinConnectorSlug$,
  setSelectedBuiltinConnectorSlug$,
} from "../../signals/okou-page/settings/connectors.ts";
import {
  connectBuiltinConnectorNoAuthAndContinue$,
  connectBuiltinConnectorOAuthAuthCodeAndContinue$,
} from "../../signals/okou-page/settings/connector-connect-continuation.ts";
import { onboardingSourceConnectors$ } from "../../signals/onboarding/onboarding-sources-first-catalog.ts";
import { onboardingMakeConnectorItems$ } from "../../signals/onboarding/onboarding-connector-items.ts";
import type {
  PlatformConnectorCatalogConnectItem,
  PlatformConnectorCatalogStatusItem,
} from "../../signals/connector-domain.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ConnectModal } from "../okou-page/components/settings/add-connection-dialog.tsx";
import {
  ConnectorEntryCard,
  ConnectorEntryStatus,
} from "../okou-page/components/settings/connector-entry-card.tsx";
import { ConnectorIcon } from "../okou-page/components/settings/connector-icons.tsx";
import {
  launchConnectorConnect,
  type ConnectorConnectHandlers,
} from "../okou-page/components/settings/launch-connector-connect.ts";
import { defaultBuiltinConnectorAccountOptions } from "../../signals/okou-page/settings/connector-account-dialogs.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { useMobileOnboarding } from "./use-mobile-onboarding.ts";

interface ConnectorSetupBaseProps {
  readonly connectorSlugs: readonly string[];
  /**
   * The sources grid reports its own funnel events. The list layouts belong to
   * other flows and pass neither.
   */
  readonly onConnectStart?: (connectorSlug: ConnectorSlug) => void;
  /** The sources step records each connection it completes. */
  readonly captureSourceConnections?: boolean;
}

/** The source step's grid: its connectors come from the onboarding sources. */
type SourcesConnectorSetupProps = ConnectorSetupBaseProps & {
  readonly variant: "sources";
};

/** Show compact cards in the handoff sheet or rows inside a permission panel. */
type ListConnectorSetupProps = ConnectorSetupBaseProps & {
  readonly variant: "sheet" | "inline";
  readonly catalog$?: typeof onboardingMakeConnectorItems$;
};

type ConnectorSetupProps = SourcesConnectorSetupProps | ListConnectorSetupProps;

function parseConnectorSlugs(values: readonly string[]): ConnectorSlug[] {
  return values.flatMap((value) => {
    const parsed = connectorSlugSchema.safeParse(value);
    return parsed.success ? [parsed.data] : [];
  });
}

/**
 * The source step's card: the connector directory's own entry card, showing the
 * catalog description until the source is connected and an account status strip
 * after that. Without `onActivate` the card only reports its status.
 */
interface SourceConnectorCardProps {
  readonly connectorSlug: ConnectorSlug;
  readonly connector: PlatformConnectorCatalogConnectItem;
  readonly connected: boolean;
  readonly busy: boolean;
  readonly onActivate?: () => void;
}

function useSourceActionLabel({
  connector,
  connected,
}: SourceConnectorCardProps) {
  const { t } = useTranslation();
  if (connected) {
    return t(
      ($) => {
        return $.connectors.catalog.access.manage;
      },
      { connector: connector.label },
    );
  }
  if (connector.connection) {
    const repair = t(($) => {
      return connector.scopeMismatch
        ? $.connectors.card.reviewPermissions
        : $.connectors.actions.reconnect;
    });
    return [repair, connector.label].join(" ");
  }
  return t(
    ($) => {
      return $.connectors.card.connectAria;
    },
    { connector: connector.label },
  );
}

function CompactSourceConnectorCard(
  props: SourceConnectorCardProps & { readonly inline?: boolean },
) {
  const { connectorSlug, connector, connected, busy, onActivate } = props;
  const actionLabel = useSourceActionLabel(props);
  const { t } = useTranslation();
  const Row = props.inline ? "div" : Card;
  return (
    <Row
      data-slot={props.inline ? "connector-row" : "connector-card"}
      className={
        props.inline
          ? "flex min-w-0 flex-wrap items-center gap-3 border-t border-divider pt-4 text-left"
          : surfaceVariants({
              className: "flex min-h-16 items-center gap-3 p-3 text-left",
            })
      }
    >
      <ConnectorIcon icon={connector.icon} size={20} />
      <span className="min-w-0 flex-1 whitespace-normal text-sm font-medium">
        {connector.label}
      </span>
      <Button
        type="button"
        variant={connected ? "quiet" : props.inline ? "default" : "ghost"}
        size="sm"
        className="shrink-0"
        disabled={onActivate === undefined}
        pending={busy}
        aria-label={actionLabel}
        data-connector-slug={connectorSlug}
        onClick={onActivate}
      >
        {connected ? (
          <ConnectorEntryStatus
            tone="success"
            label={t(($) => {
              return $.connectors.card.connected;
            })}
          />
        ) : (
          t(($) => {
            return connector.scopeMismatch
              ? $.connectors.card.reviewPermissions
              : connector.connection
                ? $.connectors.actions.reconnect
                : $.onboarding.sourcesFirst.mobile.connect;
          })
        )}
      </Button>
    </Row>
  );
}

function SourceConnectorCard(props: SourceConnectorCardProps) {
  const { connectorSlug, connector, connected, busy, onActivate } = props;
  const { t } = useTranslation();
  const interactive = !busy && onActivate !== undefined;
  const mobile = useMobileOnboarding();
  const actionLabel = useSourceActionLabel(props);

  if (mobile) {
    return <CompactSourceConnectorCard {...props} />;
  }

  return (
    <ConnectorEntryCard
      icon={<ConnectorIcon icon={connector.icon} size={20} />}
      label={connector.label}
      description={connector.description}
      showDescription={!connected && !connector.connection}
      interactive={interactive}
      indicator={
        connected ? null : (
          <span
            className={cn(
              "flex h-7 w-7 shrink-0 items-center justify-center rounded-md text-muted-foreground",
              !busy && "border border-border/60",
            )}
            aria-hidden="true"
          >
            {busy ? (
              <Loader2 size={16} className="animate-spin" />
            ) : (
              <Plus size={14} />
            )}
          </span>
        )
      }
      status={
        connected || connector.connection ? (
          <ConnectorEntryStatus
            tone={connected ? "success" : "warning"}
            label={t(($) => {
              return connected
                ? $.connectors.card.connected
                : connector.scopeMismatch
                  ? $.connectors.card.updatePermissions
                  : $.connectors.accounts.reconnectRequired;
            })}
            className="min-w-0 flex-1 text-xs text-muted-foreground"
          />
        ) : null
      }
      trailingAction={
        connected && onActivate ? (
          <span
            className="flex h-7 w-7 shrink-0 items-center justify-center rounded-md text-muted-foreground"
            aria-hidden="true"
          >
            <ChevronRight size={16} />
          </span>
        ) : null
      }
      action={
        onActivate ? (
          <button
            type="button"
            aria-label={actionLabel}
            data-connector-slug={connectorSlug}
            className="absolute inset-0 z-10 rounded-[inherit] border-0 bg-transparent p-0 outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2"
            disabled={busy}
            onClick={onActivate}
          />
        ) : null
      }
    />
  );
}

export function OnboardingConnectorSetup(props: ConnectorSetupProps) {
  if (props.variant === "sources") {
    return <SourcesConnectorGrid {...props} />;
  }
  return <ListConnectorSetup {...props} />;
}

/** The picked connector's full entry, for the connect modal it opens. */
function useSelectedConnector(): {
  readonly selectedConnector: PlatformConnectorCatalogStatusItem | undefined;
  readonly setSelectedConnectorSlug: (slug: ConnectorSlug | null) => void;
} {
  const selectedConnectorSlug = useGet(selectedBuiltinConnectorSlug$);
  const setSelectedConnectorSlug = useSet(setSelectedBuiltinConnectorSlug$);
  const selectedLoadable = useLastLoadable(
    selectedBuiltinConnectorCatalogItem$,
  );
  const selectedConnector =
    selectedConnectorSlug !== null &&
    selectedLoadable.state === "hasData" &&
    selectedLoadable.data?.slug === selectedConnectorSlug
      ? selectedLoadable.data
      : undefined;
  return { selectedConnector, setSelectedConnectorSlug };
}

function useSourceConnectorActivate(
  onConnectStart: ConnectorSetupProps["onConnectStart"],
  captureSourceConnections: boolean,
) {
  const pageSignal = useGet(pageSignal$);
  const selectConnector = useSet(setSelectedBuiltinConnectorSlug$);
  const [noAuth, connectNoAuth] = useLoadableSet(
    connectBuiltinConnectorNoAuthAndContinue$,
  );
  const [connection, directConnect] = useLoadableSet(
    connectBuiltinConnectorOAuthAuthCodeAndContinue$,
  );

  const activate = (
    item: PlatformConnectorCatalogConnectItem,
    connected: boolean,
  ) => {
    onConnectStart?.(item.slug);
    const direct = getBuiltinConnectorStatusDirectConnectMethod(item);
    const accountOptions = defaultBuiltinConnectorAccountOptions(item);
    const origin = {
      kind: "selected-connector" as const,
      captureOnboardingSource: captureSourceConnections,
    };
    if (!connected && direct?.kind === "no-auth" && accountOptions) {
      detach(
        connectNoAuth(
          {
            connectorSlug: item.slug,
            authMethod: direct.authMethod,
            options: { connectorLabel: item.label, ...accountOptions },
            origin,
          },
          pageSignal,
        ),
        Reason.DomCallback,
      );
      return;
    }
    if (!connected && direct?.kind === "browser-auth" && accountOptions) {
      detach(
        directConnect(
          {
            connectorSlug: item.slug,
            method: direct.authMethod,
            options: {
              connectorLabel: item.label,
              connectorIcon: item.icon,
              displayAccount: item.connection ?? undefined,
              ...accountOptions,
            },
            origin,
          },
          pageSignal,
        ),
        Reason.DomCallback,
      );
      return;
    }
    selectConnector(item.slug);
  };
  return {
    activate,
    busy: connection.state === "loading" || noAuth.state === "loading",
  };
}

function ConnectorCatalogReadError() {
  const { t } = useTranslation();
  return (
    <div
      role="alert"
      className="flex items-center justify-between gap-3 text-sm text-muted-foreground"
    >
      <p>
        {t(($) => {
          return $.connectors.catalog.directory.builtinLoadFailed;
        })}
      </p>
    </div>
  );
}

/** The source step's grid, on the connector directory's own entry card. */
function SourcesConnectorGrid({
  connectorSlugs,
  onConnectStart,
  captureSourceConnections = false,
}: SourcesConnectorSetupProps) {
  const validConnectorSlugs = parseConnectorSlugs(connectorSlugs);
  const connectorCatalogItemsLoadable = useLastLoadable(
    onboardingSourceConnectors$,
  );
  const { t } = useTranslation();
  const { selectedConnector, setSelectedConnectorSlug } =
    useSelectedConnector();
  const { activate, busy } = useSourceConnectorActivate(
    onConnectStart,
    captureSourceConnections,
  );
  const pollingDeviceAuthSlug = useGet(builtinPollingOAuthDeviceAuthSlug$);
  const connectorCatalogItems =
    connectorCatalogItemsLoadable.state === "hasData"
      ? connectorCatalogItemsLoadable.data
      : [];
  const selectedAccountOptions =
    defaultBuiltinConnectorAccountOptions(selectedConnector);

  if (connectorCatalogItemsLoadable.state === "hasError") {
    return <ConnectorCatalogReadError />;
  }

  if (connectorCatalogItemsLoadable.state === "loading") {
    return (
      <LoadingSkeleton
        label={t(($) => {
          return $.connectors.catalog.directory.loading;
        })}
        variant="cards"
      />
    );
  }

  return (
    <>
      <section className="grid grid-cols-1 gap-3 sm:grid-cols-2">
        {validConnectorSlugs.map((connectorSlug) => {
          const item = connectorCatalogItems.find((candidate) => {
            return candidate.slug === connectorSlug;
          });
          if (!item) {
            return null;
          }
          const connected = item.connected === true;
          return (
            <SourceConnectorCard
              key={connectorSlug}
              connectorSlug={connectorSlug}
              connector={item}
              connected={connected}
              busy={busy || pollingDeviceAuthSlug === connectorSlug}
              onActivate={() => {
                activate(item, connected);
              }}
            />
          );
        })}
      </section>
      {selectedConnector && selectedAccountOptions ? (
        <ConnectModal
          item={selectedConnector}
          accountOptions={selectedAccountOptions}
          onClose={() => {
            setSelectedConnectorSlug(null);
          }}
          origin={{
            kind: "selected-connector",
            captureOnboardingSource: captureSourceConnections,
          }}
        />
      ) : null}
    </>
  );
}

/**
 * How a list card connects its tool: the connect modal when the tool needs
 * one, and the tool's own browser or no-auth connection otherwise.
 */
function useListConnectHandlers(
  setSelectedConnectorSlug: (slug: ConnectorSlug | null) => void,
) {
  const pageSignal = useGet(pageSignal$);
  const [browser, connect] = useLoadableSet(
    connectBuiltinConnectorOAuthAuthCode$,
  );
  const [noAuth, connectNoAuth] = useLoadableSet(
    connectBuiltinConnectorNoAuth$,
  );

  const connectHandlersFor = (
    connectorSlug: ConnectorSlug,
    item: PlatformConnectorCatalogStatusItem | undefined,
  ): ConnectorConnectHandlers | undefined => {
    const accountOptions = defaultBuiltinConnectorAccountOptions(item);
    return item && accountOptions
      ? {
          openModal: () => {
            setSelectedConnectorSlug(connectorSlug);
          },
          connectBrowserAuth: (authMethod) => {
            return connect(
              {
                connectorSlug,
                method: authMethod,
                options: {
                  connectorLabel: item.label,
                  connectorIcon: item.icon,
                  displayAccount: item.connection ?? undefined,
                  ...accountOptions,
                },
              },
              pageSignal,
            );
          },
          connectNoAuth: (authMethod) => {
            return connectNoAuth(
              {
                connectorSlug,
                authMethod,
                options: {
                  connectorLabel: item.label,
                  ...accountOptions,
                },
              },
              pageSignal,
            );
          },
        }
      : undefined;
  };
  return {
    connectHandlersFor,
    busy: browser.state === "loading" || noAuth.state === "loading",
  };
}

function ListConnectorSetup({
  variant,
  connectorSlugs,
  catalog$ = onboardingMakeConnectorItems$,
}: ListConnectorSetupProps) {
  const { t } = useTranslation();
  const validConnectorSlugs = parseConnectorSlugs(connectorSlugs);
  const connectorCatalogItemsLoadable = useLastLoadable(catalog$);
  const { selectedConnector, setSelectedConnectorSlug } =
    useSelectedConnector();
  const { connectHandlersFor, busy } = useListConnectHandlers(
    setSelectedConnectorSlug,
  );
  const pollingDeviceAuthSlug = useGet(builtinPollingOAuthDeviceAuthSlug$);

  if (validConnectorSlugs.length === 0) {
    return null;
  }

  if (connectorCatalogItemsLoadable.state === "hasError") {
    return <ConnectorCatalogReadError />;
  }

  if (connectorCatalogItemsLoadable.state === "loading") {
    return (
      <LoadingSkeleton
        label={t(($) => {
          return $.connectors.catalog.directory.loading;
        })}
        variant="cards"
      />
    );
  }

  const connectorCatalogItems =
    connectorCatalogItemsLoadable.state === "hasData"
      ? connectorCatalogItemsLoadable.data
      : [];
  const selectedAccountOptions =
    defaultBuiltinConnectorAccountOptions(selectedConnector);

  return (
    <>
      <div
        className={cn(
          "grid grid-cols-1 gap-3",
          (catalog$ === onboardingMakeConnectorItems$ ||
            validConnectorSlugs.length > 1) &&
            "sm:grid-cols-2",
        )}
      >
        {validConnectorSlugs.map((connectorSlug) => {
          const item = connectorCatalogItems.find((candidate) => {
            return candidate.slug === connectorSlug;
          });
          // A card draws only once the catalog knows the tool. It connects
          // through the tool's own flow, and once connected it only reports
          // that.
          if (!item) {
            return null;
          }
          const connected = item.connected === true;
          const connecting = busy || pollingDeviceAuthSlug === connectorSlug;
          const connectHandlers = connectHandlersFor(connectorSlug, item);
          return (
            <CompactSourceConnectorCard
              key={connectorSlug}
              inline={variant === "inline"}
              connectorSlug={connectorSlug}
              connector={item}
              connected={connected}
              busy={connecting}
              onActivate={
                connected || !connectHandlers
                  ? undefined
                  : () => {
                      launchConnectorConnect({
                        connector: item,
                        ...connectHandlers,
                      });
                    }
              }
            />
          );
        })}
      </div>
      {selectedConnector && selectedAccountOptions ? (
        <ConnectModal
          item={selectedConnector}
          accountOptions={selectedAccountOptions}
          onClose={() => {
            setSelectedConnectorSlug(null);
          }}
          origin={{
            kind: "selected-connector",
            captureOnboardingSource: false,
          }}
        />
      ) : null}
    </>
  );
}
