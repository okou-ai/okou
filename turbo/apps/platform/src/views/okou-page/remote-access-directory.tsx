import { computersEnabled$ } from "../../signals/computers.ts";
import { RemoteGuideButton } from "./remote-guide-button.tsx";
import { cn } from "@okouai/ui";
import { useGet, useSet, useLastResolved } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  connectorsSearch$,
  setConnectorsSearch$,
} from "../../signals/okou-page/settings/connectors.ts";
import { ConnectorDirectorySearch } from "./connector-directory-controls.tsx";
import { RemoteControlPanel } from "./connectors-remote-panels.tsx";

export function ResourceControls({
  computers = false,
}: {
  readonly computers?: boolean;
}) {
  const { t } = useTranslation();
  const search = useGet(connectorsSearch$);
  const setSearch = useSet(setConnectorsSearch$);

  return (
    <div
      className={cn(
        "flex min-w-0 flex-1 basis-72 items-center gap-2",
        computers ? "max-w-sm" : "justify-end",
      )}
    >
      {!computers && <RemoteGuideButton />}
      <div className={cn("min-w-0 flex-1", !computers && "max-w-64")}>
        <ConnectorDirectorySearch
          label={t(($) => {
            return computers ? $.computers.search : $.remoteDevices.find;
          })}
          value={search}
          onChange={setSearch}
        />
      </div>
    </div>
  );
}

export function RemoteAccessDirectory() {
  const session = useGet(authenticatedSessionKey$);
  const sidebar = useLastResolved(computersEnabled$);
  const { t } = useTranslation();
  return session ? (
    <div key={session} className="@container grid min-w-0 gap-4">
      {!sidebar && (
        <div className="flex min-w-0 flex-wrap items-center gap-3">
          <p className="text-xs text-muted-foreground">
            {t(($) => {
              return $.remoteDevices.accessScope;
            })}
          </p>
          <ResourceControls />
        </div>
      )}
      <RemoteControlPanel />
    </div>
  ) : null;
}
