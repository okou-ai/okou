import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { surfaceVariants } from "@okouai/ui";
import { noConnectorImg } from "./platform-assets.ts";

const gridClass = "grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3";

/** The card grid before the catalog answers. */
export function ConnectorCardSkeletons() {
  return (
    <div className={gridClass}>
      {Array.from({ length: 6 }, (_, index) => {
        return (
          <div
            key={index}
            data-testid="connector-skeleton"
            className={surfaceVariants({
              className: "flex flex-col animate-pulse",
            })}
          >
            <div className="flex h-14 items-center gap-2.5 px-5">
              <span className="h-5 w-5 shrink-0 rounded-lg bg-muted/50" />
              <span className="h-4 w-24 rounded bg-muted/50" />
            </div>
            <div className="flex h-11 items-center border-t border-border/30 px-5">
              <span className="h-3 w-16 rounded bg-muted/30" />
            </div>
          </div>
        );
      })}
    </div>
  );
}

/** What a list says when it has nothing to show and knows why. */
function ConnectorEmptyState({ message }: { readonly message: string }) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-col items-center gap-3 py-12">
      <img
        src={noConnectorImg}
        alt={t(($) => {
          return $.connectors.catalog.noConnectorsAlt;
        })}
        className="h-20 w-30 object-contain"
      />
      <p className="text-center text-sm text-muted-foreground">{message}</p>
    </div>
  );
}

/**
 * Connected built-in and custom connector accounts.
 */
export function ConnectorsConnectedPanel({
  children,
  empty,
  ready,
  accountsUnavailable = false,
}: {
  readonly children: ReactNode;
  readonly empty: boolean;
  readonly ready: boolean;
  readonly accountsUnavailable?: boolean;
}) {
  const { t } = useTranslation();
  if (accountsUnavailable) {
    return (
      <ConnectorEmptyState
        message={t(($) => {
          return $.connectors.accounts.accountsUnavailable;
        })}
      />
    );
  }
  if (!ready) {
    return <ConnectorCardSkeletons />;
  }
  if (empty) {
    return (
      <ConnectorEmptyState
        message={t(($) => {
          return $.connectors.catalog.empty.connected;
        })}
      />
    );
  }
  return (
    <div data-testid="connectors-connected-grid" className={gridClass}>
      {children}
    </div>
  );
}
