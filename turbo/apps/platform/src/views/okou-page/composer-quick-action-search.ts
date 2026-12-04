import { useGet, useSet } from "ccstate-react";
import { LayoutGrid } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { useQuickActions } from "./composer-quick-actions.tsx";
import {
  quickActionToolCopy,
  searchQuickActions,
} from "./quick-actions-catalog.ts";
import type { SlashAction } from "./slash-actions.ts";

export function useQuickActionMatches(
  composer: ComposerSignals,
  query: string | undefined,
  leave: () => void,
): readonly SlashAction[] {
  const model = useQuickActions(composer, Boolean(query));
  const open = useSet(composer.taskChips.home.openCapability$);
  const focus = useSet(composer.editor.focus$);
  const pageSignal = useGet(pageSignal$);
  const { t } = useTranslation();
  if (!query) {
    return [];
  }
  const matches = searchQuickActions(query.toLowerCase(), model.tools);
  const toolHint = t(($) => {
    return $.chat.capabilityHome.quickActions.viewActions;
  });
  return [
    ...matches.tools.map((tool) => {
      return {
        id: `quick-tool-${tool}`,
        Icon: LayoutGrid,
        brand: model.icon(tool),
        label: quickActionToolCopy[tool].name,
        hint: toolHint,
        keywords: [],
        run: () => {
          leave();
          focus();
          model.selectTool(tool);
          detach(open("quickActions", pageSignal), Reason.DomCallback);
        },
      };
    }),
    ...matches.actions.filter(model.canPrepare).map((action) => {
      return {
        id: `quick-action-${action.id}`,
        Icon: action.Icon,
        brand: model.icon(action.tools[0]),
        label: action.title,
        hint: action.tools
          .map((tool) => {
            return quickActionToolCopy[tool].name;
          })
          .join(", "),
        keywords: [],
        run: () => {
          leave();
          model.prepare(action);
        },
      };
    }),
  ];
}
