import { activateComposerCapability$ } from "../../signals/okou-page/slash-actions.ts";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Route, Shapes, Telescope, UserRoundSearch } from "lucide-react";
import type {
  HomeCapability,
  HomeExploreKind,
} from "../../signals/okou-page/composer-home.ts";
import { unifiedBuildHome$ } from "../../signals/external/feature-switch.ts";
import { developerGuideVisible$ } from "../../signals/onboarding/onboarding-computer.ts";
import type { ComposerTask } from "../../signals/okou-page/composer-task-chips.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";

/** Create's choices and Workflow's kinds, in the order the home and its tray offer them. */
export const CREATE_TASKS = [
  { task: "presentation" },
  { task: "image" },
  { task: "document" },
  { task: "website" },
  { task: "visualization" },
] as const;
export const WORKFLOW_KINDS = [
  { kind: "scheduled" },
  { kind: "triggers" },
  { kind: "advanced" },
] as const;

export function useBuilderHome(signals: ComposerSignals) {
  const unifiedHome = useGet(unifiedBuildHome$);
  const developerGuide = useGet(developerGuideVisible$);
  return (
    signals.taskChips.home.surface === "home" && (unifiedHome || developerGuide)
  );
}

export function isExploreTask(
  task: ComposerTask | HomeExploreKind | null,
): task is HomeExploreKind {
  return task === "search" || task === "research" || task === "audience";
}

/** The same capabilities, labels and activation used by the home tray. */
export function useComposerCapabilities(
  signals: ComposerSignals,
  origin: "tray" | "slash" = "tray",
) {
  const { t } = useTranslation();
  const activateCapability = useSet(activateComposerCapability$);
  const viewSignal = useViewSignal();
  const labels = {
    search: t(($) => {
      return $.chat.capabilityHome.search.title;
    }),
    research: t(($) => {
      return $.chat.capabilityHome.research.title;
    }),
    create: t(($) => {
      return $.chat.capabilityHome.create.title;
    }),
  };
  const workflow = t(($) => {
    return $.chat.taskChips.tasks.workflow;
  });
  const run = (capability: HomeCapability) => {
    return () => {
      detach(
        activateCapability(signals, origin, capability, viewSignal),
        Reason.DomCallback,
      );
    };
  };
  return [
    {
      id: "search",
      Icon: UserRoundSearch,
      label: labels.search,
      keywords: ["find", "people", "search"],
      run: run("search"),
    },
    {
      id: "research",
      Icon: Telescope,
      label: labels.research,
      keywords: ["research"],
      run: run("research"),
    },
    {
      id: "create",
      Icon: Shapes,
      label: labels.create,
      keywords: ["create"],
      run: run("create"),
    },
    {
      id: "workflow",
      Icon: Route,
      label: workflow,
      keywords: ["workflow"],
      run: run("workflow"),
    },
  ] as const;
}
