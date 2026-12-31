import {
  ChannelConnectButton,
  WorksChannelCardContent,
} from "./components/works-channel-card-content.tsx";
import { ConnectedIndicator } from "./components/connected-indicator.tsx";
import { ProviderCardMenu } from "./components/provider-card-menu.tsx";
import { useLastLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { surfaceVariants } from "@okouai/ui";
import {
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from "@okouai/ui/components/ui/tooltip";
import { useTranslation } from "react-i18next";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import {
  agentPhoneLinkStatus$,
  openAgentPhoneConnection$,
  disconnectAgentPhone$,
} from "../../signals/okou-page/agentphone.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { settingsIcon } from "./components/settings/settings-icon-assets.ts";
import { AgentPhoneConnectDialog } from "./agentphone-connect-dialog.tsx";

const imessageIcon = settingsIcon("imessage");

function AgentPhoneStatus({ phone }: { readonly phone: string | null }) {
  const { t } = useTranslation();
  return (
    <TooltipProvider>
      <Tooltip>
        <TooltipTrigger
          render={
            <span className="flex min-w-0">
              <ConnectedIndicator
                variant="text"
                wrap
                testId="agentphone-connected-indicator"
                connectedDetail={phone}
              />
            </span>
          }
        />
        <TooltipContent>
          {t(($) => {
            return $.connectors.providerSettings.agentphone.authorizedSender;
          })}
        </TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}

export function AgentPhoneCard() {
  const { t } = useTranslation();
  const statusLoadable = useLastLoadable(agentPhoneLinkStatus$);
  const [connectionCodeLoadable, createConnectionCode] = useLoadableSet(
    openAgentPhoneConnection$,
  );
  const [disconnectLoadable, disconnect] = useLoadableSet(
    disconnectAgentPhone$,
  );
  const viewSignal = useViewSignal();
  const status =
    statusLoadable.state === "hasData" ? statusLoadable.data : null;
  const agentPhoneNumber = status?.agentPhoneNumber ?? null;
  const connectionCode =
    connectionCodeLoadable.state === "hasData"
      ? connectionCodeLoadable.data
      : null;
  const requestConnectionCode = () => {
    detach(createConnectionCode(viewSignal), Reason.DomCallback);
  };

  return (
    <>
      <div
        data-slot="integration-card"
        className={surfaceVariants({ className: "flex min-w-0 flex-col" })}
      >
        <WorksChannelCardContent
          channel="agentphone"
          loading={statusLoadable.state === "loading"}
          status={
            status?.linked ? (
              <AgentPhoneStatus phone={status.phoneHandle} />
            ) : null
          }
          icon={<ConnectorIcon icon={imessageIcon} size={20} />}
          title={t(($) => {
            return $.connectors.providerSettings.agentphone.phoneLabel;
          })}
          description={t(($) => {
            return $.works.channelExamples.phone;
          })}
          action={
            status?.linked ? (
              <ProviderCardMenu
                moreOptionsLabel={t(($) => {
                  return $.connectors.providerSettings.agentphone.options;
                })}
                disconnectLabel={t(($) => {
                  return $.connectors.actions.disconnect;
                })}
                disconnecting={disconnectLoadable.state === "loading"}
                onDisconnect={() => {
                  return detach(disconnect(viewSignal), Reason.DomCallback);
                }}
              />
            ) : agentPhoneNumber !== null ? (
              <ChannelConnectButton
                aria-label={t(($) => {
                  return $.connectors.providerSettings.agentphone.connectAria;
                })}
                onClick={requestConnectionCode}
              />
            ) : null
          }
        />
      </div>
      <AgentPhoneConnectDialog
        connectionCode={connectionCode}
        connectionCodeFailed={connectionCodeLoadable.state === "hasError"}
      />
    </>
  );
}
