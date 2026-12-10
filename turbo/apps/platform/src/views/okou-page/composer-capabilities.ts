import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  LayoutGrid,
  Route,
  Shapes,
  Telescope,
  UserRoundSearch,
} from "lucide-react";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type {
  HomeCapability,
  HomeTrayKind,
} from "../../signals/okou-page/composer-home.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import type { ComposerTask } from "../../signals/okou-page/composer-task-chips.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";

/** Create's choices on the home card. */
export const CREATE_TASKS = [
  { task: "presentation" },
  { task: "image" },
  { task: "document" },
  { task: "website" },
  { task: "visualization" },
] as const;
const CREATE_TABS_WITH_REPORT = [...CREATE_TASKS, { task: "report" }] as const;

export function useCreateTabs() {
  const switches = useLastResolved(featureSwitches$);
  return switches?.[FeatureSwitchKey.ComposerReport] === true
    ? CREATE_TABS_WITH_REPORT
    : CREATE_TASKS;
}

/**
 * Whether a Create type's tray gives its top edge to the type's own template
 * categories instead of the capability and type tabs.
 */
export function hasTemplateCategories(
  task: HomeTrayKind | ComposerTask,
  switches: Readonly<Record<FeatureSwitchKey, boolean>> | undefined,
): boolean {
  return (
    (task === "document" &&
      switches?.[FeatureSwitchKey.ComposerDocumentTemplateCategories] ===
        true) ||
    (task === "website" &&
      switches?.[FeatureSwitchKey.ComposerWebsiteExamples] === true)
  );
}

/**
 * Where Create's own entry opens. It opens on Create's type tabs, which a type
 * with template categories gives up, so it returns to such a type only while
 * that type is the composer's task, whose chip clears it. Otherwise it starts
 * from the first type, and every type stays one click away.
 */
export function useCreateEntry(signals: ComposerSignals) {
  const switches = useLastResolved(featureSwitches$);
  const remembered = useGet(signals.taskChips.home.creationTask$);
  const selected = useGet(signals.taskChips.task$);
  return hasTemplateCategories(remembered, switches) && selected !== remembered
    ? CREATE_TASKS[0].task
    : "create";
}

export const WORKFLOW_KINDS = [
  { kind: "scheduled" },
  { kind: "triggers" },
  { kind: "advanced" },
] as const;

/** The same capabilities, labels and activation used by the home tray. */
export function useComposerCapabilities(signals: ComposerSignals) {
  const { t } = useTranslation();
  const open = useSet(signals.taskChips.home.openCapability$);
  const focusEditor = useSet(signals.editor.focus$);
  const selectQuickActionTool = useSet(
    signals.connectorCompletion.quickActions.selectTool$,
  );
  const pageSignal = useGet(pageSignal$);
  const createEntry = useCreateEntry(signals);
  const quickActionsEnabled =
    useLastResolved(featureSwitches$)?.[
      FeatureSwitchKey.ComposerQuickActions
    ] === true;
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
    quickActions: t(($) => {
      return $.chat.capabilityHome.quickActions.title;
    }),
  };
  const workflow = t(($) => {
    return $.chat.taskChips.tasks.workflow;
  });
  const activate = async (capability: HomeCapability) => {
    if (capability === "quickActions") {
      selectQuickActionTool(null);
    }
    await open(capability === "create" ? createEntry : capability, pageSignal);
    focusEditor();
  };
  const run = (capability: HomeCapability) => {
    return () => {
      detach(activate(capability), Reason.DomCallback);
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
    ...(quickActionsEnabled
      ? [
          {
            id: "quickActions",
            Icon: LayoutGrid,
            label: labels.quickActions,
            keywords: ["quick", "actions", "tools"],
            run: run("quickActions"),
          } as const,
        ]
      : []),
  ] as const;
}
