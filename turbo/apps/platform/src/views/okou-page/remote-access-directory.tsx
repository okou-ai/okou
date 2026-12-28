import { useGet, useSet } from "ccstate-react";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { useTranslation } from "react-i18next";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  connectorsSearch$,
  setConnectorsSearch$,
} from "../../signals/okou-page/settings/connectors.ts";
import { ConnectorDirectorySearch } from "./connector-directory-controls.tsx";
import { RemoteControlPanel } from "./connectors-remote-panels.tsx";

export function ResourceControls() {
  const { t } = useTranslation();
  const search = useGet(connectorsSearch$);
  const setSearch = useSet(setConnectorsSearch$);
  const pageSignal = useGet(pageSignal$);

  return (
    <div className="flex min-w-0 max-w-sm flex-1 basis-72 items-center gap-2">
      <div className="min-w-0 flex-1">
        <ConnectorDirectorySearch
          label={t(($) => {
            return $.remoteDevices.find;
          })}
          value={search}
          onChange={(value) => {
            setSearch(value, pageSignal);
          }}
        />
      </div>
    </div>
  );
}

export function RemoteAccessDirectory() {
  const session = useGet(authenticatedSessionKey$);
  return session ? (
    <div key={session} className="@container grid min-w-0 gap-4">
      <RemoteControlPanel />
    </div>
  ) : null;
}
