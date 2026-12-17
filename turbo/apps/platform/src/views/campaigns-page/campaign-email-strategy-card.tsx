import { Skeleton } from "@okouai/ui";
import { useGet, useLastLoadable, useLastResolved } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Mail } from "lucide-react";
import { useTranslation } from "react-i18next";

import { strategyToDraft } from "../../signals/campaigns/email-strategy-editor-signals.ts";
import { peopleCampaignEnabled$ } from "../../signals/campaigns/people-campaign-enabled.ts";
import type { CampaignEmailStrategyCardSignals } from "../../signals/chat-page/campaign-card-blocks.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ChatCard } from "../okou-page/components/chat-card.tsx";
import { EmailStrategyEditor } from "./email-strategy-editor.tsx";

export function CampaignEmailStrategyCard({
  signals,
}: {
  readonly signals: CampaignEmailStrategyCardSignals;
}) {
  const { t } = useTranslation();
  const enabled = useLastResolved(peopleCampaignEnabled$);
  const strategyLoadable = useLastLoadable(signals.strategy$);
  const connectorsLoadable = useLastLoadable(signals.senderConnectors$);
  const [saveLoadable, updateStrategy] = useLoadableSet(
    signals.updateStrategy$,
  );
  const pageSignal = useGet(pageSignal$);

  if (enabled === false) {
    return (
      <a
        href={signals.href}
        className="text-link hover:text-link-hover hover:underline"
      >
        {signals.originalUrl}
      </a>
    );
  }

  if (enabled === undefined || strategyLoadable.state === "loading") {
    return (
      <ChatCard
        data-testid="campaign-email-strategy-card-loading"
        className="w-full max-w-xl p-4"
      >
        <div className="flex flex-col gap-3">
          <Skeleton className="h-5 w-1/2 rounded" />
          <Skeleton className="h-9 w-full rounded" />
          <Skeleton className="h-24 w-full rounded" />
        </div>
      </ChatCard>
    );
  }

  if (strategyLoadable.state === "hasError" || strategyLoadable.data === null) {
    return (
      <ChatCard
        data-testid="campaign-email-strategy-card-unavailable"
        className="w-full max-w-xl p-4 text-sm text-muted-foreground"
      >
        {t(($) => {
          return $.campaigns.strategy.unavailable;
        })}
      </ChatCard>
    );
  }

  const strategy = strategyLoadable.data;
  const connectorsData =
    connectorsLoadable.state === "hasData"
      ? connectorsLoadable.data
      : { connectors: [], defaultConnectorId: null };

  return (
    <ChatCard
      data-testid="campaign-email-strategy-card"
      className="flex w-full max-w-xl flex-col gap-3 p-4"
    >
      <div className="flex items-center gap-2 font-medium text-foreground">
        <Mail className="size-4 shrink-0 text-brand-text" />
        <span>
          {t(($) => {
            return $.campaigns.strategy.cardTitle;
          })}
        </span>
      </div>
      <EmailStrategyEditor
        syncKey={`${strategy.id}-${strategy.updatedAt}`}
        signals={signals.editor}
        initialStrategy={strategyToDraft(
          strategy,
          connectorsData.defaultConnectorId,
        )}
        connectors={connectorsData.connectors}
        defaultConnectorId={connectorsData.defaultConnectorId}
        saving={saveLoadable?.state === "loading"}
        onSave={async (input) => {
          await updateStrategy(input, pageSignal);
        }}
      />
    </ChatCard>
  );
}
