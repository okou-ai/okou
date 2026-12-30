import {
  Button,
  Dialog,
  DialogBody,
  DialogClose,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  Skeleton,
} from "@okouai/ui";
import { useGet, useLastLoadable, useLoadable, useSet } from "ccstate-react";
import { Plus, Search } from "lucide-react";
import { useTranslation } from "react-i18next";
import { withConnectorCompletion } from "../../signals/external/connectors.ts";
import { connectedConnectorTargetKeys$ } from "../../signals/okou-page/connector-accounts.ts";
import {
  builtinPollingOAuthDeviceAuthSlug$,
  matchesConnectorSearch,
} from "../../signals/okou-page/settings/connectors.ts";
import {
  manageWorkspaceConnector$,
  pickerCatalog$,
  pickerCategory$,
  pickerKeyword$,
  pickerLimit$,
  resetConnectorPicker$,
  searchConnectorPicker$,
  selectPickerCategory$,
  showMorePickerResults$,
} from "../../signals/okou-page/workspace-connector-picker.ts";
import {
  createSidebarConnector$,
  openDirectoryResource$,
} from "../../signals/okou-page/workspace-directory.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { launchConnectorConnect } from "./components/settings/launch-connector-connect.ts";
import { useBuiltinConnectorConnectHandlers } from "./connector-account-dialogs.tsx";
import {
  DirectoryCategoryFilterMenu,
  useDirectoryCategories,
} from "./connectors-page.tsx";
import { SearchField } from "./search-field.tsx";

function PickerResults() {
  const { t } = useTranslation();
  const catalog = useLoadable(pickerCatalog$);
  const accounts = useLoadable(connectedConnectorTargetKeys$);
  const polling = useGet(builtinPollingOAuthDeviceAuthSlug$);
  const keyword = useGet(pickerKeyword$);
  const category = useGet(pickerCategory$);
  const limit = useGet(pickerLimit$);
  const more = useSet(showMorePickerResults$);
  const page = useGet(pageSignal$);
  const open = useSet(openDirectoryResource$);
  const manage = useSet(manageWorkspaceConnector$);
  const { accountConnectHandlers, connecting } =
    useBuiltinConnectorConnectHandlers();
  if (catalog.state === "hasError" || accounts.state === "hasError") {
    return (
      <p role="status">
        {t(($) => {
          return $.appShell.sidebar.workspace.unavailable;
        })}
      </p>
    );
  }
  if (catalog.state !== "hasData" || accounts.state !== "hasData") {
    return <Skeleton className="h-14 rounded-lg" />;
  }
  const matches = catalog.data.connectors.filter((item) => {
    return (
      (!category || item.category === category) &&
      matchesConnectorSearch(keyword, item)
    );
  });
  if (!matches.length) {
    return (
      <p
        role="status"
        className="py-6 text-center text-sm text-muted-foreground"
      >
        {t(($) => {
          return $.sidebar.noResults;
        })}
      </p>
    );
  }
  return (
    <>
      {matches.slice(0, limit).map((item) => {
        const connector = withConnectorCompletion(item);
        const saved = accounts.data.has("builtin:" + item.slug);
        return (
          <DialogClose
            key={item.slug}
            render={
              <Button
                variant="quiet"
                className="h-auto w-full justify-start gap-3 px-2 py-2 text-left"
                disabled={connecting || polling === item.slug}
                aria-label={t(
                  ($) => {
                    return saved
                      ? $.connectors.accounts.managerTitle
                      : $.connectors.card.connectAria;
                  },
                  { connector: item.label },
                )}
                onClick={() => {
                  if (saved) {
                    manage(connector, page, true);
                  } else {
                    open({ type: "connector", connectorSlug: item.slug });
                    launchConnectorConnect({
                      connector,
                      ...accountConnectHandlers(connector),
                    });
                  }
                }}
              />
            }
          >
            <ConnectorIcon icon={item.icon} size={22} />
            <span className="min-w-0 flex-1">
              <span className="block truncate">{item.label}</span>
              <span className="block truncate text-xs font-normal text-muted-foreground">
                {item.description}
              </span>
            </span>
            <span className="max-w-1/2 truncate rounded-md border border-divider px-2 py-1 text-xs font-medium text-foreground">
              {t(($) => {
                return saved
                  ? $.connectors.accounts.manage
                  : $.connectors.actions.connect;
              })}
            </span>
          </DialogClose>
        );
      })}
      {matches.length > limit && (
        <Button
          size="sm"
          variant="quiet"
          className="w-full"
          onClick={() => {
            more();
          }}
        >
          {t(($) => {
            return $.connectors.accounts.loadMore;
          })}
        </Button>
      )}
    </>
  );
}

function PickerBody() {
  const { t } = useTranslation();
  const keyword = useGet(pickerKeyword$);
  const category = useGet(pickerCategory$);
  const search = useSet(searchConnectorPicker$);
  const select = useSet(selectPickerCategory$);
  const create = useSet(createSidebarConnector$);
  const page = useGet(pageSignal$);
  const { categories, categoryCounts, active } = useDirectoryCategories(
    useLastLoadable(pickerCatalog$),
    category,
  );
  return (
    <>
      <DialogHeader>
        <DialogTitle>
          {t(($) => {
            return $.appShell.sidebar.workspace.addConnector;
          })}
        </DialogTitle>
      </DialogHeader>
      <div className="flex flex-wrap items-center gap-2">
        <SearchField
          className="min-w-0 grow basis-48"
          type="search"
          label={t(($) => {
            return $.connectors.catalog.search;
          })}
          value={keyword}
          onChange={(value) => {
            search(value, page);
          }}
        />
        <DirectoryCategoryFilterMenu
          categories={categories}
          categoryCounts={categoryCounts}
          categoryFilter={category}
          activeMenuLabel={active?.menuLabel}
          customScope={false}
          onSelect={select}
        />
      </div>
      <DialogBody
        className="-mx-2 min-h-0 flex-1"
        key={JSON.stringify([category, keyword])}
      >
        <PickerResults />
      </DialogBody>
      <div className="border-t border-divider pt-2">
        <DialogClose
          render={
            <Button
              variant="quiet"
              className="w-full justify-start"
              onClick={() => {
                create(keyword);
              }}
            />
          }
        >
          <Plus aria-hidden />
          {t(($) => {
            return $.connectors.custom.create.title;
          })}
        </DialogClose>
      </div>
    </>
  );
}

export function WorkspaceConnectorPicker({
  search = false,
}: {
  readonly search?: boolean;
}) {
  const { t } = useTranslation();
  const reset = useSet(resetConnectorPicker$);
  return (
    <Dialog
      onOpenChange={(open) => {
        if (open) {
          reset();
        }
      }}
    >
      {search ? (
        <DialogTrigger
          render={
            <Button
              variant="quiet"
              size="sm"
              className="mt-2 justify-start text-muted-foreground"
            />
          }
        >
          <Search aria-hidden />
          {t(($) => {
            return $.connectors.catalog.directory.searchAll;
          })}
        </DialogTrigger>
      ) : (
        <DialogTrigger
          render={
            <Button
              variant="quiet"
              size="icon-sm"
              iconSize="md"
              aria-label={t(($) => {
                return $.appShell.sidebar.workspace.addConnector;
              })}
              showTooltip
              tooltipSide="bottom"
            />
          }
        >
          <Plus aria-hidden />
        </DialogTrigger>
      )}
      <DialogContent
        maxWidth={560}
        height={600}
        scrollable={false}
        contentClassName="flex flex-col gap-3"
      >
        <PickerBody />
      </DialogContent>
    </Dialog>
  );
}
