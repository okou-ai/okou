import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { useGet } from "ccstate-react";
import { BuiltinConnectorAccountDialogs } from "./builtin-connector-account-dialogs.tsx";
import { CustomAccountDialogs } from "./components/settings/custom-connectors-panel.tsx";
import { ConnectorAccountNameDialog } from "./components/settings/connector-account-name-dialog.tsx";

export function ChatConnectorAccountDialogs({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const active = useGet(signals.connector.chatAccess.accountManager.active$);
  return active ? (
    <>
      <BuiltinConnectorAccountDialogs />
      <CustomAccountDialogs />
      <ConnectorAccountNameDialog />
    </>
  ) : null;
}
