import { InlineReferenceContent, inlineReferenceVariants } from "@okouai/ui";
import { useGet } from "ccstate-react";
import { Bot } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { agentReferences$ } from "../../signals/okou-page/composer-chat-thread-suggestions.ts";

export function LocalAgentReference({
  part,
}: {
  readonly part: { readonly connectionId: string; readonly instanceId: string };
}) {
  const { t } = useTranslation();
  const agent = useGet(agentReferences$).get(
    part.connectionId + "/" + part.instanceId,
  );
  return (
    <span
      className={inlineReferenceVariants({
        className: "ph-no-capture max-w-full select-none",
      })}
    >
      <Bot size={14} aria-hidden />
      <span className="max-w-40 truncate">
        @
        {agent?.title ??
          t(($) => {
            return $.localAgent.title;
          })}
      </span>
      {agent && (
        <span className="max-w-28 truncate text-muted-foreground">
          {agent.computer}
        </span>
      )}
    </span>
  );
}

export function EditorLocalAgentReferences({
  composer,
}: {
  readonly composer: ComposerSignals;
}) {
  const chips = useGet(composer.editor.agentChips$);
  return chips.map((chip) => {
    return (
      <InlineReferenceContent key={chip.key} host={chip.host}>
        <LocalAgentReference part={chip} />
      </InlineReferenceContent>
    );
  });
}
