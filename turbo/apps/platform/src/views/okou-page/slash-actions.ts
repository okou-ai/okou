// The chat actions the slash menu offers when the slash-actions switch is on.
// Each one consumes the slash token, closes the menu, and then hands over to
// the control that already owns the action elsewhere in the product.
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  Archive,
  Box,
  BriefcaseBusiness,
  CalendarClock,
  CalendarDays,
  CalendarRange,
  Gauge,
  PencilLine,
  Pin,
  PinOff,
  Share2,
  SquarePen,
  Sun,
  type LucideIcon,
} from "lucide-react";
import type { V2ModelItem } from "@okouai/api-contracts/contracts/models";
import { isV2ModelConfigurable } from "@okouai/api-contracts/contracts/v2-model-helpers";
import {
  isAutoSelectedModel,
  sameSelectedModel,
} from "@okouai/core/auto-run-model";
import { useTranslation } from "react-i18next";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import {
  createAutomationChatPrompt,
  scheduledAutomationChatPrompt,
} from "../../signals/chat-page/workflow-prompt-action.ts";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { chatThreadMetaMap$ } from "../../signals/chat-page/chat-thread-event-sourcing.ts";
import {
  runThreadActionFromSlash$,
  type SlashThreadAction,
  openModelPickerFromSlash$,
  selectFromSlashModelMenu$,
} from "../../signals/okou-page/slash-actions.ts";
import {
  featureSwitches$,
  workflowAsSkills$,
} from "../../signals/external/feature-switch.ts";
import {
  findUserModel,
  userModels$,
} from "../../signals/external/user-models.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import {
  formatChatEffort,
  useChatEffort,
} from "./components/chat-effort-controls.tsx";
import {
  resolveModelFirstModelPickerState,
  selectedModelControlValue,
  selectedModelDisplayName,
  type ModelProviderSelection,
} from "./components/model-provider-picker.tsx";

export interface SlashAction {
  readonly id: string;
  readonly Icon: LucideIcon;
  readonly label: string;
  /** What the action does, read after its name in a quieter ink. */
  readonly hint?: string;
  /**
   * The command words a typed slash also finds it by. They stay English,
   * like the commands of other chat apps, while the label is translated.
   */
  readonly keywords: readonly string[];
  /** Choices the overview lists as this action's second level. */
  readonly submenu?: SlashSubmenu;
  /** What choosing it does where there is no second level, as in a search. */
  readonly run: () => void;
}

/** One row of an action's second level. */
export interface SlashSubmenuItem {
  readonly id: string;
  /** The row's name, and its accessible name. */
  readonly label: string;
  readonly Icon?: LucideIcon;
  /** A model row draws the model picker's own row content. */
  readonly runModel?: V2ModelItem;
  readonly checked?: boolean;
  readonly disabled?: boolean;
  readonly run: () => void;
}

export interface SlashSubmenu {
  readonly items: readonly SlashSubmenuItem[];
  /** A quieter last row under a divider, such as Custom schedule. */
  readonly footer?: SlashSubmenuItem;
}

/**
 * Whether a typed slash query names the action: the label or one of its
 * keywords starts with it, or one of their words does, so `/re` finds Rename
 * chat but not Share chat. Keywords are the action's own command words, not
 * loose synonyms, so a short query does not surface unrelated actions.
 */
export function slashActionMatches(action: SlashAction, query: string) {
  const normalized = query.toLowerCase().trim();
  if (normalized === "") {
    return false;
  }
  return [action.label, ...action.keywords].some((name) => {
    const lower = name.toLowerCase();
    return (
      lower.startsWith(normalized) ||
      lower.split(/\s+/u).some((word) => {
        return word.startsWith(normalized);
      })
    );
  });
}

/** Whether the overview leads with actions instead of the workflow rows. */
export function useSlashActionsEnabled(): boolean {
  return (
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.SlashActions] === true
  );
}

/**
 * Whether the composer shows its model picker: the same rule its toolbar
 * slot follows, so Model and Effort never point at a control that is absent.
 */
function useModelPickerShown(composer: ComposerSignals): boolean {
  const models = useLastResolved(userModels$);
  const selection = useLastLoadable(composer.model.modelSelection$);
  return (
    models !== undefined &&
    models.models.some((runModel) => {
      return !isAutoSelectedModel(runModel.id);
    }) &&
    selection.state === "hasData" &&
    selection.data !== null
  );
}

/**
 * The model picker's choices as second levels: its models, then the checked
 * model's effort levels. Choosing one applies it the way the picker does.
 */
function useModelSubmenus(
  composer: ComposerSignals,
  selection: ModelProviderSelection | null,
): { readonly model: SlashSubmenu; readonly effort: SlashSubmenu } {
  const models = useLastResolved(userModels$);
  const viewSignal = useViewSignal();
  const [result, select] = useLoadableSet(selectFromSlashModelMenu$);
  const selecting = result.state === "loading";
  const { efforts, effort: currentEffort } = useChatEffort(selection);
  if (selection === null) {
    return { model: { items: [] }, effort: { items: [] } };
  }
  const state = resolveModelFirstModelPickerState({
    value: selection,
    modelsResponse: models,
  });
  const selectedRunModel = findUserModel(models, selection.selectedModel);
  const configurable =
    selectedRunModel !== undefined && isV2ModelConfigurable(selectedRunModel);
  return {
    model: {
      items: state.models.map((runModel) => {
        const targetModel = isAutoSelectedModel(runModel.id)
          ? null
          : runModel.id;
        return {
          id: selectedModelControlValue(runModel.id),
          label: selectedModelDisplayName(models, runModel.id),
          runModel,
          checked: sameSelectedModel(
            state.selection?.selectedModel ?? null,
            runModel.id,
          ),
          disabled: selecting || !isV2ModelConfigurable(runModel),
          run: () => {
            detach(
              select(composer, { model: targetModel }, viewSignal),
              Reason.DomCallback,
            );
          },
        };
      }),
    },
    effort: {
      items: efforts.map((level) => {
        return {
          id: level,
          label: formatChatEffort(level),
          checked: level === currentEffort,
          disabled: selecting || !configurable,
          run: () => {
            detach(
              select(composer, { effort: level }, viewSignal),
              Reason.DomCallback,
            );
          },
        };
      }),
    },
  };
}

/**
 * Model, and Effort when the model has levels; both need the picker. Their
 * second levels list the choices; a typed search runs them straight into the
 * picker instead.
 */
function useModelActions(composer: ComposerSignals): SlashAction[] {
  const { t } = useTranslation();
  const openModelPicker = useSet(openModelPickerFromSlash$);
  const pickerShown = useModelPickerShown(composer);
  const selection = useLastResolved(composer.model.modelSelection$) ?? null;
  const submenus = useModelSubmenus(composer, selection);
  if (!pickerShown) {
    return [];
  }
  const openPicker = () => {
    openModelPicker(composer);
  };
  const model: SlashAction = {
    id: "model",
    Icon: Box,
    label: t(($) => {
      return $.chat.composer.slashActions.model;
    }),
    hint: t(($) => {
      return $.chat.composer.slashActions.modelHint;
    }),
    keywords: ["model"],
    submenu: submenus.model,
    run: openPicker,
  };
  const effort: SlashAction = {
    id: "effort",
    Icon: Gauge,
    label: t(($) => {
      return $.chat.composer.slashActions.effort;
    }),
    hint: t(($) => {
      return $.chat.composer.slashActions.effortHint;
    }),
    keywords: ["effort", "reasoning", "think"],
    submenu: submenus.effort,
    run: openPicker,
  };
  return submenus.effort.items.length > 0 ? [model, effort] : [model];
}

/**
 * How often a new automation runs. Choosing one writes the automation request
 * with that cadence; Custom schedule writes it without one.
 */
function useScheduleSubmenu(composer: ComposerSignals): SlashSubmenu {
  const { t } = useTranslation();
  const insertText = useSet(composer.suggestion.insertSlashText$);
  const asSkills = useGet(workflowAsSkills$);
  const write = (prompt: string) => {
    return () => {
      insertText(prompt);
    };
  };
  const presets = [
    {
      id: "every-morning",
      Icon: Sun,
      label: t(($) => {
        return $.chat.composer.slashActions.scheduleEveryMorning;
      }),
      cadence: "every morning at 9:00",
    },
    {
      id: "every-weekday",
      Icon: BriefcaseBusiness,
      label: t(($) => {
        return $.chat.composer.slashActions.scheduleEveryWeekday;
      }),
      cadence: "every weekday at 9:00",
    },
    {
      id: "every-monday",
      Icon: CalendarDays,
      label: t(($) => {
        return $.chat.composer.slashActions.scheduleEveryMonday;
      }),
      cadence: "every Monday at 9:00",
    },
    {
      id: "every-month",
      Icon: CalendarRange,
      label: t(($) => {
        return $.chat.composer.slashActions.scheduleEveryMonth;
      }),
      cadence: "on the first day of every month at 9:00",
    },
  ];
  return {
    items: presets.map((preset) => {
      return {
        id: preset.id,
        Icon: preset.Icon,
        label: preset.label,
        run: write(scheduledAutomationChatPrompt(preset.cadence, asSkills)),
      };
    }),
    footer: {
      id: "custom",
      Icon: CalendarClock,
      label: t(($) => {
        return $.chat.composer.slashActions.scheduleCustom;
      }),
      run: write(createAutomationChatPrompt(asSkills)),
    },
  };
}

/** The actions that change how this chat runs. */
function useComposerActions(composer: ComposerSignals): SlashAction[] {
  const { t } = useTranslation();

  const insertText = useSet(composer.suggestion.insertSlashText$);
  const actions = useModelActions(composer);
  const schedule = useScheduleSubmenu(composer);
  const asSkills = useGet(workflowAsSkills$);

  return [
    ...actions,
    {
      // The same request the Workflows page's automation flow starts a chat
      // with, written where the token was so it can be edited before sending.
      id: "schedule",
      Icon: CalendarClock,
      label: t(($) => {
        return $.chat.composer.slashActions.schedule;
      }),
      hint: t(($) => {
        return $.chat.composer.slashActions.scheduleHint;
      }),
      keywords: ["schedule", "automation"],
      submenu: schedule,
      run: () => {
        insertText(createAutomationChatPrompt(asSkills));
      },
    },
  ];
}

/** The actions on the chat itself; a new chat has none of them yet. */
function useThreadActions(composer: ComposerSignals): SlashAction[] {
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  const execute = useSet(runThreadActionFromSlash$);
  const rootSignal = useGet(rootSignal$);
  const run = (action: SlashThreadAction) => {
    return () => {
      detach(
        execute(
          composer,
          action,
          action === "archive" ? rootSignal : viewSignal,
        ),
        Reason.DomCallback,
      );
    };
  };
  const meta = useGet(chatThreadMetaMap$);
  const threadId = composer.threadId;
  if (threadId === undefined) {
    return [];
  }
  const pinned = Boolean(meta.get(threadId)?.pinnedAt);
  const actions: SlashAction[] = [
    {
      id: "new-chat",
      Icon: SquarePen,
      label: t(($) => {
        return $.chat.composer.slashActions.newChat;
      }),
      hint: t(($) => {
        return $.chat.composer.slashActions.newChatHint;
      }),
      keywords: ["new", "chat"],
      run: run("new-chat"),
    },
    {
      id: "rename",
      Icon: PencilLine,
      label: t(($) => {
        return $.chat.composer.slashActions.rename;
      }),
      keywords: ["rename", "title"],
      run: run("rename"),
    },
    {
      id: "pin",
      Icon: pinned ? PinOff : Pin,
      label: pinned
        ? t(($) => {
            return $.chat.composer.slashActions.unpin;
          })
        : t(($) => {
            return $.chat.composer.slashActions.pin;
          }),
      keywords: pinned ? ["unpin"] : ["pin"],
      run: run("pin"),
    },
  ];
  actions.push({
    id: "archive",
    Icon: Archive,
    label: t(($) => {
      return $.chat.composer.slashActions.archive;
    }),
    keywords: ["archive"],
    run: run("archive"),
  });
  actions.push({
    id: "share",
    Icon: Share2,
    label: t(($) => {
      return $.chat.composer.slashActions.share;
    }),
    hint: t(($) => {
      return $.chat.composer.slashActions.shareHint;
    }),
    keywords: ["share", "link"],
    run: run("share"),
  });
  return actions;
}

/** Everything the overview lists before Workflows and Templates. */
export function useSlashActions(
  composer: ComposerSignals,
): readonly SlashAction[] {
  return [...useComposerActions(composer), ...useThreadActions(composer)];
}
