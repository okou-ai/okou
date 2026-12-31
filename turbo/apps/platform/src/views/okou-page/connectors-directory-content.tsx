import { DirectoryAddButton } from "./connector-directory-controls.tsx";
import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import type { ReactNode } from "react";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Button, LoadErrorRow } from "@okouai/ui";
import type { CustomConnectorResponse } from "@okouai/api-contracts/contracts/custom-connectors";
import {
  connectorDirectoryCustomScope$,
  openConnectorDirectoryScope$,
} from "../../signals/okou-page/settings/connector-directory-route.ts";
import {
  connectorsCategoryFilter$,
  connectorsSearch$,
  filteredConnectorCatalogItems$,
} from "../../signals/okou-page/settings/connectors.ts";
import { openCustomConnectorCreateDialog$ } from "../../signals/okou-page/settings/custom-connectors.ts";
import { filteredDirectoryCustomConnectors$ } from "../../signals/okou-page/settings/connector-directory-custom.ts";
import { CustomConnectorGrid } from "./components/settings/custom-connectors-panel.tsx";

type SourceState = "loading" | "hasData" | "hasError";

export function NewCustomConnectorButton() {
  const { t } = useTranslation();
  const openCreate = useSet(openCustomConnectorCreateDialog$);
  return (
    <DirectoryAddButton
      label={t(($) => {
        return $.connectors.custom.create.title;
      })}
      onClick={() => {
        openCreate();
      }}
    />
  );
}

function DirectoryLoadError({ message }: { readonly message: string }) {
  useTranslation();
  return <LoadErrorRow message={message} />;
}

function DirectoryCustomSection({
  connectors,
  sourceState,
  customOnly,
  searching,
}: {
  readonly connectors: readonly CustomConnectorResponse[];
  readonly sourceState: SourceState;
  readonly customOnly: boolean;
  readonly searching: boolean;
}) {
  const { t } = useTranslation();
  if (
    sourceState === "hasData" &&
    connectors.length === 0 &&
    !customOnly &&
    searching
  ) {
    return null;
  }
  return (
    <section
      aria-label={t(($) => {
        return $.connectors.catalog.directory.custom;
      })}
      className="flex flex-col gap-3"
    >
      <h2 className="text-sm font-medium text-muted-foreground">
        {t(($) => {
          return $.connectors.catalog.directory.custom;
        })}
      </h2>
      {sourceState === "hasError" ? (
        <DirectoryLoadError
          message={t(($) => {
            return $.connectors.catalog.directory.customLoadFailed;
          })}
        />
      ) : sourceState === "loading" ? (
        <LoadingSkeleton
          label={t(($) => {
            return $.connectors.catalog.directory.loading;
          })}
          variant="cards"
        />
      ) : connectors.length > 0 ? (
        <CustomConnectorGrid connectors={connectors} />
      ) : (
        <p className="text-sm text-muted-foreground">
          {searching
            ? t(($) => {
                return $.connectors.catalog.directory.noCustomMatches;
              })
            : t(($) => {
                return $.connectors.catalog.directory.emptyCustom;
              })}
        </p>
      )}
    </section>
  );
}

function DirectoryEmpty({ scoped }: { readonly scoped: boolean }) {
  const { t } = useTranslation();
  const search = useGet(connectorsSearch$);
  const openScope = useSet(openConnectorDirectoryScope$);
  return (
    <div className="flex flex-col items-center gap-3 py-12 text-sm text-muted-foreground">
      <p>
        {scoped
          ? t(($) => {
              return $.connectors.catalog.directory.noCategoryMatches;
            })
          : t(
              ($) => {
                return $.connectors.catalog.empty.search;
              },
              { search: search.trim() },
            )}
      </p>
      {scoped ? (
        <Button
          variant="outline"
          size="sm"
          onClick={() => {
            openScope({ kind: "all" });
          }}
        >
          {t(($) => {
            return $.connectors.catalog.directory.searchAll;
          })}
        </Button>
      ) : (
        <NewCustomConnectorButton />
      )}
    </div>
  );
}

export function ConnectorsDirectoryContent({
  builtin,
}: {
  readonly builtin: ReactNode;
}) {
  const customOnly = useGet(connectorDirectoryCustomScope$);
  return customOnly ? (
    <CustomOnlyDirectoryContent />
  ) : (
    <DiscoverDirectoryContent builtin={builtin} />
  );
}

function CustomOnlyDirectoryContent() {
  const search = useGet(connectorsSearch$).trim();
  const custom = useLoadable(filteredDirectoryCustomConnectors$);
  return (
    <DirectoryCustomSection
      connectors={custom.state === "hasData" ? custom.data : []}
      sourceState={custom.state}
      customOnly
      searching={Boolean(search)}
    />
  );
}

function DiscoverDirectoryContent({
  builtin,
}: {
  readonly builtin: ReactNode;
}) {
  const { t } = useTranslation();
  const search = useGet(connectorsSearch$).trim().toLowerCase();
  const category = useGet(connectorsCategoryFilter$);
  const custom = useLoadable(filteredDirectoryCustomConnectors$);
  const catalog = useLoadable(filteredConnectorCatalogItems$);
  const builtinState = catalog.state;
  const builtinCount = catalog.state === "hasData" ? catalog.data.length : 0;
  const connectors = custom.state === "hasData" ? custom.data : [];
  // Custom is its own scope, so browsing the catalog does not list custom
  // connectors. Browsing is scoped; searching is not, so a keyword reaches
  // across and reports its custom matches in their own section.
  const showCustom = Boolean(search) && category === null;
  const sources = [
    { visible: showCustom, state: custom.state, count: connectors.length },
    { visible: true, state: builtinState, count: builtinCount },
  ];
  const empty = sources.every((source) => {
    return (
      !source.visible || (source.state === "hasData" && source.count === 0)
    );
  });
  return (
    <>
      {builtinState === "hasError" ? (
        <DirectoryLoadError
          message={t(($) => {
            return $.connectors.catalog.directory.builtinLoadFailed;
          })}
        />
      ) : search && category === null && builtinCount > 0 ? (
        <section
          aria-label={t(($) => {
            return $.connectors.catalog.directory.builtin;
          })}
          className="flex flex-col gap-3"
        >
          <h2 className="text-sm font-medium text-muted-foreground">
            {t(($) => {
              return $.connectors.catalog.directory.builtin;
            })}
          </h2>
          {builtin}
        </section>
      ) : (
        builtin
      )}
      {showCustom && (
        <DirectoryCustomSection
          connectors={connectors}
          sourceState={custom.state}
          customOnly={false}
          searching={Boolean(search)}
        />
      )}
      {empty && (Boolean(search) || category !== null) && (
        <DirectoryEmpty scoped={category !== null} />
      )}
    </>
  );
}
