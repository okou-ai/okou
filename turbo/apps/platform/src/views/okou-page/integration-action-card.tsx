import {
  Badge,
  Button,
  buttonVariants,
  cn,
  ScrollArea,
  ScrollBar,
} from "@okouai/ui";
import { useGet, useLoadable, useSet, type Loadable } from "ccstate-react";
import { Check, CircleCheck, Loader2, Mail } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { IntegrationChannel } from "@okouai/core/integration-routes";
import { platformOkouSymbolLightColorfulImg } from "../../lib/static-assets.ts";
import type {
  IntegrationActionSignals,
  IntegrationActionStatus,
  IntegrationPhoneCode,
} from "../../signals/chat-page/integration-action-block.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { AgentPhoneConnectionCodeContent } from "./agentphone-connect-dialog.tsx";
import {
  ChatActionCard,
  ChatActionCardBody,
  ChatActionCardDetails,
  ChatActionCardIcon,
} from "./components/chat-action-card.tsx";
import { ChatCard } from "./components/chat-card.tsx";
import { DiscordMark } from "./components/discord-mark.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { settingsIcon } from "./components/settings/settings-icon-assets.ts";
import { WhatsappMark } from "./components/whatsapp-mark.tsx";
import { QuestFigure } from "./get-started-quest-shell.tsx";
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
  const { channel } = signals.descriptor;
  const receipt = useCardReceipt(signals.descriptor, true);
  const loadable = useLoadable(signals.status$);
  const complete = loadable.state === "hasData" && loadable.data === "complete";
  const content =
    receipt || complete ? (
      <IntegrationResult channel={channel} receipt={receipt} />
    ) : (
      <IntegrationContent signals={signals} loadable={loadable} />
    );
  return channel === "agentphone" ? (
    <ChatCard
      data-testid="integration-phone-card"
      className="flex h-[396px] w-full max-w-[680px] min-w-0 flex-col overflow-hidden @[320px]:h-[380px] @[422px]:h-[324px] @[672px]:flex-row"
    >
      {/* Keep the Works illustration beside at least 420px of usable space.
          A sidebar can make the transcript narrow even on a wide screen. */}
      <div
        className={cn(
          "justify-center bg-illustration-canvas @[672px]:contents",
          complete && !receipt ? "flex h-1/2" : "hidden",
        )}
      >
        <QuestFigure art="slack" />
      </div>
      <ScrollArea.Root className="@container min-h-0 min-w-0 flex-1">
        <ScrollArea.Viewport focusable="native" className="size-full">
          <ScrollArea.Content className="flex min-h-full flex-col">
            {content}
          </ScrollArea.Content>
        </ScrollArea.Viewport>
        <ScrollBar />
      </ScrollArea.Root>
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
  loadable,
}: {
  readonly signals: IntegrationActionSignals;
  readonly loadable: Loadable<IntegrationActionStatus | null>;
}) {
  const { t } = useTranslation();
  const { channel, callbackPrompt, originalUrl } = signals.descriptor;
  const start = useSet(signals.open$);
  const retry = useSet(signals.retry$);
  const resume = useSet(signals.continue$);
  const signal = useGet(pageSignal$);
  const label = useChannelName(channel);
  const icon = <ChannelIcon channel={channel} />;
  const status = loadable.state === "hasData" ? loadable.data : null;
  if (loadable.state === "hasError" || status === "expired") {
    return (
      <ChatActionCardBody
        icon={icon}
        title={label}
        className="my-auto h-auto"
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
        className="my-auto flex h-full w-full items-center justify-center"
      >
        <Loader2 size={20} className="animate-spin text-muted-foreground" />
      </div>
    );
  }
  if (status === "unavailable") {
    return (
      <ChatActionCardBody
        className="my-auto h-auto"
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
      className={channel === "agentphone" ? "my-auto h-auto" : undefined}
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
          className={buttonVariants({ variant: "neutral" })}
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
    <div className="my-auto flex w-full min-w-0 flex-col gap-3 p-4 @[420px]:p-6">
      <div className="flex flex-col gap-2 text-center @[420px]:text-left">
        <div className="flex items-center justify-center gap-1 text-lg font-semibold leading-tight tracking-tight @[420px]:justify-start">
          {t(($) => {
            return $.connectors.providerSettings.agentphone.connectTitle;
          })}
          <ChatActionCardDetails>{prompt}</ChatActionCardDetails>
        </div>
        <p className="text-sm leading-5 text-muted-foreground">
          {t(($) => {
            return $.connectors.providerSettings.agentphone.connectDescription;
          })}
        </p>
      </div>
      <AgentPhoneConnectionCodeContent
        inline
        phoneNumber={status.phoneNumber}
        connectionCode={status.code}
      />
    </div>
  );
}

function PhoneConnected() {
  const { t } = useTranslation();
  return (
    <div
      role="status"
      className="my-auto flex flex-col items-center gap-4 px-4 py-3 text-center"
    >
      <div aria-hidden className="flex items-center">
        <ConnectorIcon
          icon={{
            url: platformOkouSymbolLightColorfulImg,
            invertInDarkMode: false,
          }}
          size={48}
          className="overflow-hidden rounded-xl"
        />
        <span className="mx-1.5 w-6 border-t border-dashed border-border" />
        <CircleCheck className="size-6 fill-emerald-600 text-on-filled dark:fill-emerald-500" />
        <span className="mx-1.5 w-6 border-t border-dashed border-border" />
        <ConnectorIcon icon={settingsIcon("imessage")} size={48} />
      </div>
      <div className="space-y-1">
        <div className="text-lg font-semibold leading-6 tracking-tight">
          {t(($) => {
            return $.connectors.providerSettings.toasts.agentphoneConnected;
          })}
        </div>
        <p className="text-sm leading-5 text-muted-foreground">
          {t(($) => {
            return $.chat.integrationConnected.phone;
          })}
        </p>
      </div>
    </div>
  );
}

function useConnectedHint(channel: Exclude<IntegrationChannel, "agentphone">) {
  const { t } = useTranslation();
  switch (channel) {
    case "discord":
    case "slack":
    case "teams": {
      return t(($) => {
        return $.chat.integrationConnected.team;
      });
    }
    case "feishu":
    case "lark":
    case "telegram": {
      return t(($) => {
        return $.chat.integrationConnected.bot;
      });
    }
    case "wechat":
    case "whatsapp": {
      return t(($) => {
        return $.chat.integrationConnected.direct;
      });
    }
    case "email": {
      return t(($) => {
        return $.chat.integrationConnected.email;
      });
    }
    case "github": {
      return t(($) => {
        return $.chat.integrationConnected.github;
      });
    }
  }
}

function ChannelConnected({
  channel,
  label,
}: {
  readonly channel: Exclude<IntegrationChannel, "agentphone">;
  readonly label: string;
}) {
  const { t } = useTranslation();
  const hint = useConnectedHint(channel);

  // On a narrow card the hint gets both lines below the channel and its status.
  return (
    <div
      role="status"
      className="grid h-full grid-cols-[auto_minmax(0,1fr)_auto] grid-rows-[2.5rem_1fr] items-center gap-x-3 gap-y-2 p-4 @[640px]:grid-rows-2 @[640px]:gap-y-0"
    >
      <div className="@[640px]:row-span-2">
        <ChatActionCardIcon>
          <ChannelIcon channel={channel} />
        </ChatActionCardIcon>
      </div>
      <span className="text-[0.9375rem] font-medium leading-5 text-foreground">
        {label}
      </span>
      <Badge className="border-transparent bg-emerald-500/10 text-xs font-medium text-emerald-700 dark:text-emerald-300 @[640px]:row-span-2">
        <Check aria-hidden strokeWidth={2.5} />
        {t(($) => {
          return $.works.connected;
        })}
      </Badge>
      <p className="col-span-full text-sm leading-5 text-muted-foreground @[640px]:col-span-1">
        {hint}
      </p>
    </div>
  );
}

function IntegrationResult({
  channel,
  receipt,
}: {
  readonly channel: IntegrationChannel;
  readonly receipt: string | null;
}) {
  const label = useChannelName(channel);
  // The sent prompt already appears in the following user message.
  if (channel === "agentphone") {
    return receipt ? (
      <div
        role="status"
        className="my-auto flex flex-col items-center gap-3 p-4 text-center"
      >
        <ChannelIcon channel={channel} />
        {receipt}
      </div>
    ) : (
      <PhoneConnected />
    );
  }
  return receipt ? (
    <ChatActionCardBody
      icon={<ChannelIcon channel={channel} />}
      title={label}
      className="justify-center"
      description={<span role="status">{receipt}</span>}
    />
  ) : (
    <ChannelConnected channel={channel} label={label} />
  );
}
