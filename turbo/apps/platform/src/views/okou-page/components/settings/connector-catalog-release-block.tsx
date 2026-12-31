import { LoadingSkeleton } from "../../../components/loading-skeleton.tsx";
import { cn, listRowDividerClassName } from "@okouai/ui";
import { useLoadable } from "ccstate-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";

import { connectorCatalogRelease$ } from "../../../../signals/okou-page/settings/connector-catalog-release.ts";
import { SettingsGroup } from "./settings-list.tsx";

function CatalogFact({
  label,
  children,
}: {
  readonly label: string;
  readonly children: ReactNode;
}) {
  return (
    <div
      className={cn(
        listRowDividerClassName,
        "flex min-h-12 flex-wrap items-center justify-between gap-x-6 gap-y-0.5 py-3",
      )}
    >
      <dt className="text-sm font-medium text-foreground">{label}</dt>
      <dd className="min-w-0 font-mono text-xs break-all text-muted-foreground mac-window:select-text">
        {children}
      </dd>
    </div>
  );
}

export function ConnectorCatalogReleaseBlock() {
  const { t } = useTranslation();
  const release = useLoadable(connectorCatalogRelease$);
  const catalog = release.state === "hasData" ? release.data : null;
  const unavailable = t(($) => {
    return $.settings.buildInfo.unavailable;
  });
  const placeholder =
    release.state === "loading" ? (
      <LoadingSkeleton
        variant="text"
        label={t(($) => {
          return $.settings.buildInfo.loading;
        })}
      />
    ) : (
      unavailable
    );

  return (
    <SettingsGroup
      setting="connector-catalog"
      aria-labelledby="connector-catalog-release-title"
      title={
        <span id="connector-catalog-release-title">
          {t(($) => {
            return $.settings.connectorCatalog.title;
          })}
        </span>
      }
    >
      <dl>
        <CatalogFact
          label={t(($) => {
            return $.settings.connectorCatalog.version;
          })}
        >
          {catalog?.catalogVersion ?? placeholder}
        </CatalogFact>
        <CatalogFact
          label={t(($) => {
            return $.settings.connectorCatalog.schemaVersion;
          })}
        >
          {catalog?.schemaVersion ?? placeholder}
        </CatalogFact>
        <CatalogFact
          label={t(($) => {
            return $.settings.connectorCatalog.hash;
          })}
        >
          {catalog?.catalogDigest ?? placeholder}
        </CatalogFact>
      </dl>
    </SettingsGroup>
  );
}
