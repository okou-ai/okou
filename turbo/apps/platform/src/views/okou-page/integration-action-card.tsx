import { Button, buttonVariants } from "@okouai/ui";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { Loader2, Mail } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { IntegrationChannel } from "@okouai/core/integration-routes";
import type {
  IntegrationActionSignals,
  IntegrationPhoneCode,
} from "../../signals/chat-page/integration-action-block.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { AgentPhoneConnectionCodeContent } from "./agentphone-connect-dialog.tsx";
import {
  ChatActionCard,
  ChatActionCardBody,
  ChatActionCardIcon,
  ChatActionCardDetails,
} from "./components/chat-action-card.tsx";
import { ChatCard } from "./components/chat-card.tsx";
import { DiscordMark } from "./components/discord-mark.tsx";
import { PermissionResult } from "./components/permission-card.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { settingsIcon } from "./components/settings/settings-icon-assets.ts";
import { WhatsappMark } from "./components/whatsapp-mark.tsx";
import { useCardReceipt } from "./use-card-receipt.ts";

function ChannelIcon({ channel }: { readonly channel: IntegrationChannel }) {
  if (channel === "discord") {
    return <DiscordMark size={22} />;
  }
  if (channel === "email") {
    return <Mail size={22} />;
  }
  if (channel === "whatsapp") {
    return <WhatsappMark size={22} className="text-green-600" />;
  }
  const icon =
    channel === "agentphone"
      ? "imessage"
      : channel === "feishu"
        ? "lark"
        : channel;
  return <ConnectorIcon icon={settingsIcon(icon)} size={22} />;
}

export function IntegrationActionCard({
  signals,
}: {
  readonly signals: IntegrationActionSignals;
}) {
  const content = <IntegrationContent signals={signals} />;
  return signals.descriptor.channel === "agentphone" ? (
    <ChatCard
      data-testid="integration-phone-card"
      className="flex h-[380px] w-full min-w-0 items-center overflow-y-auto @[420px]:h-[310px]"
    >
      {content}
    </ChatCard>
  ) : (
    <ChatActionCard data-testid="integration-action-card">
      {content}
    </ChatActionCard>
  );
}

function useChannelName(channel: IntegrationChannel) {
  const { t } = useTranslation();
  return t(($) => {
    if (channel === "agentphone") {
      return $.connectors.providerSettings.agentphone.phoneLabel;
    }
    if (channel === "email") {
      return $.works.email.title;
    }
    if (channel === "whatsapp") {
      return $.works.whatsapp.name;
    }
    return $.chat.origins[channel];
  });
}

function IntegrationContent({
  signals,
}: {
  readonly signals: IntegrationActionSignals;
}) {
  const { t } = useTranslation();
  const { channel, callbackPrompt, originalUrl } = signals.descriptor;
  const receipt = useCardReceipt(signals.descriptor, true);
  const loadable = useLoadable(signals.status$);
  const start = useSet(signals.open$);
  const retry = useSet(signals.retry$);
  const resume = useSet(signals.continue$);
  const signal = useGet(pageSignal$);
  const label = useChannelName(channel);
  const icon = <ChannelIcon channel={channel} />;
  const status = loadable.state === "hasData" ? loadable.data : null;
  if (receipt || status === "complete") {
    return (
      <IntegrationResult
        channel={channel}
        receipt={receipt}
        callbackPrompt={callbackPrompt}
      />
    );
  }
  if (loadable.state === "hasError" || status === "expired") {
    return (
      <ChatActionCardBody
        icon={icon}
        title={label}
        className="h-auto"
        error={t(($) => {
          return status === "expired"
            ? $.connectors.card.connectionExpired
            : $.chat.elicitation.loadFailed;
        })}
      >
        <Button
          onClick={() => {
            return retry(signal);
          }}
        >
          {t(($) => {
            return status === "expired"
              ? $.onboarding.sourcesFirst.chatChannels.imessageRefresh
              : $.chat.errors.recovery.tryAgain;
          })}
        </Button>
      </ChatActionCardBody>
    );
  }
  if (!status) {
    return (
      <div
        role="status"
        className="flex h-full w-full items-center justify-center"
      >
        <Loader2 size={20} className="animate-spin text-muted-foreground" />
      </div>
    );
  }
  if (status === "unavailable") {
    return (
      <ChatActionCardBody
        className="h-auto"
        icon={icon}
        title={label}
        description={t(($) => {
          return $.chat.actionUnavailable.title;
        })}
      />
    );
  }
  if (typeof status === "object") {
    return <PhoneSetup status={status} prompt={callbackPrompt} />;
  }
  return (
    <ChatActionCardBody
      icon={icon}
      title={label}
      description={callbackPrompt}
      details={callbackPrompt}
      className={channel === "agentphone" ? "h-auto" : undefined}
    >
      {status === "connected" ? (
        <Button
          onClick={() => {
            return resume(signal);
          }}
        >
          {t(($) => {
            return $.chat.actions.continue;
          })}
        </Button>
      ) : (
        <a
          className={buttonVariants()}
          href={originalUrl}
          target="_blank"
          rel="noopener noreferrer"
          onClick={start}
        >
          {t(($) => {
            return $.connectors.actions.connect;
          })}
        </a>
      )}
    </ChatActionCardBody>
  );
}

function PhoneSetup({
  status,
  prompt,
}: {
  readonly status: IntegrationPhoneCode;
  readonly prompt: string;
}) {
  const { t } = useTranslation();
  return (
    <div className="my-auto flex w-full min-w-0 flex-col gap-3 p-4 @[420px]:gap-4">
      <div className="flex items-center gap-3">
        <ChatActionCardIcon>
          <ChannelIcon channel="agentphone" />
        </ChatActionCardIcon>
        <div className="min-w-0">
          <div className="flex items-center gap-1 text-[0.9375rem] font-medium leading-5 text-foreground">
            {t(($) => {
              return $.connectors.providerConnect.agentphone.connectTitle;
            })}
            <ChatActionCardDetails>{prompt}</ChatActionCardDetails>
          </div>
          <p className="text-sm leading-5 text-muted-foreground">
            {t(($) => {
              return $.connectors.providerSettings.agentphone
                .connectDescription;
            })}
          </p>
        </div>
      </div>
      <AgentPhoneConnectionCodeContent
        inline
        phoneNumber={status.phoneNumber}
        connectionCode={status.code}
      />
    </div>
  );
}

function IntegrationResult({
  channel,
  receipt,
  callbackPrompt,
}: {
  readonly channel: IntegrationChannel;
  readonly receipt: string | null;
  readonly callbackPrompt: string;
}) {
  const { t } = useTranslation();
  const label = useChannelName(channel);
  const icon = <ChannelIcon channel={channel} />;
  const result = receipt ? (
    <span role="status">{receipt}</span>
  ) : (
    <PermissionResult allowed>
      {t(($) => {
        return $.connectors.card.connected;
      })}
    </PermissionResult>
  );
  if (channel === "agentphone") {
    return (
      <div className="flex w-full flex-col items-center gap-3 p-4 text-center">
        <ChatActionCardIcon>{icon}</ChatActionCardIcon>
        <div className="text-base font-medium">{label}</div>
        {result}
        <p className="max-w-sm text-sm text-muted-foreground wrap-anywhere">
          {callbackPrompt}
        </p>
      </div>
    );
  }
  return (
    <ChatActionCardBody icon={icon} title={label} description={callbackPrompt}>
      {result}
    </ChatActionCardBody>
  );
}
