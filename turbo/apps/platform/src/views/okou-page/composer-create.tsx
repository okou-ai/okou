import { ComposerPresentationOptions } from "./composer-presentation-options.tsx";
import { ComposerVisualizationPreferences } from "./composer-visualization-preferences.tsx";
import { composerPresentationFormatEnabled$ } from "../../signals/okou-page/composer-create.ts";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import type { ReactNode } from "react";
import {
  ChartNoAxesCombined,
  Globe,
  Route,
  Telescope,
  UserRoundSearch,
  X,
} from "lucide-react";
import { Button } from "@okouai/ui";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import type { HomeExploreKind } from "../../signals/okou-page/composer-home.ts";
import type { ComposerTask } from "../../signals/okou-page/composer-task-chips.ts";
import { cn } from "@okouai/ui/lib/utils";
import { COMPOSER_CREATE_ICONS } from "./slash-workflow.tsx";

const CREATE_CONTROL_FOCUS =
  "focus-visible:bg-state-hover focus-visible:text-foreground focus-visible:ring-0 focus-visible:ring-offset-0";

/**
 * The footer states one type at a time, as the chip the chosen task leaves
 * behind.
 *
 * `leading-5` pairs a line height with the arbitrary font size: `text-[13px]`
 * emits `font-size` alone, so without it the control inherits whatever line
 * height the row it sits in happens to carry.
 */
const TASK_CONTROL_SHAPE =
  "h-8 min-w-0 shrink-0 gap-2 px-2.5 text-[13px] font-normal leading-5";
/**
 * The label appears at the composer's width rule, the same width at which the
 * model picker shows its own, so a narrow composer keeps the icons, the type
 * and send on one line. The icon and the accessible name still carry the type.
 */
const TASK_CONTROL_LABEL = "hidden truncate composer-wide:block";

const TASK_ICONS = {
  ...COMPOSER_CREATE_ICONS,
  workflow: Route,
  website: Globe,
  visualization: ChartNoAxesCombined,
  search: UserRoundSearch,
  research: Telescope,
} as const;

/**
 * A choice the footer carries, as one control rather than a label plus a
 * button. The chip is the exit: its leading icon becomes the cross on hover,
 * so nothing operable is visible while the choice is just a state, and the hit
 * area is the whole chip rather than a 28px square.
 */
export function ComposerChoiceChip({
  icon,
  label,
  labelClassName,
  iconOnly = false,
  removeLabel,
  onRemove,
}: {
  /** A 16px icon. */
  readonly icon: ReactNode;
  readonly label: string;
  readonly labelClassName: string;
  readonly iconOnly?: boolean;
  readonly removeLabel: string;
  readonly onRemove: () => void;
}) {
  return (
    <Button
      type="button"
      variant={iconOnly ? "quiet" : "neutral"}
      className={cn(
        "group max-w-full",
        TASK_CONTROL_SHAPE,
        CREATE_CONTROL_FOCUS,
        iconOnly && "size-8 p-0",
      )}
      aria-label={removeLabel}
      onClick={onRemove}
    >
      {/*
        Both glyphs share one box and cross-fade, so the chip's width does not
        change between rest and hover.
      */}
      <span className="relative inline-flex size-4 shrink-0 items-center justify-center text-muted-foreground">
        <span
          className="flex transition-opacity group-hover:opacity-0"
          aria-hidden
        >
          {icon}
        </span>
        <X
          size={16}
          className="absolute opacity-0 transition-opacity group-hover:opacity-100"
          aria-hidden
        />
      </span>
      {!iconOnly && <span className={labelClassName}>{label}</span>}
    </Button>
  );
}

function ComposerSelectedTask({
  signals,
  task,
  iconOnly,
}: {
  readonly signals: ComposerSignals;
  readonly task: ComposerTask | HomeExploreKind;
  readonly iconOnly: boolean;
}) {
  const { t } = useTranslation();
  const selectTask = useSet(signals.taskChips.selectTask$);
  const labels = {
    ...t(
      ($) => {
        return $.chat.taskChips.tasks;
      },
      { returnObjects: true },
    ),
    search: t(($) => {
      return $.chat.capabilityHome.search.title;
    }),
    research: t(($) => {
      return $.chat.capabilityHome.research.title;
    }),
  };
  const label = labels[task];
  const Icon = TASK_ICONS[task];
  return (
    <ComposerChoiceChip
      iconOnly={iconOnly}
      icon={<Icon size={16} />}
      label={label}
      labelClassName={TASK_CONTROL_LABEL}
      removeLabel={t(
        ($) => {
          return $.chat.taskChips.removeTask;
        },
        { task: label },
      )}
      onRemove={() => {
        selectTask(null);
      }}
    />
  );
}

/**
 * What the run will make, at the end of the footer's icon row.
 *
 * The selected task stays after a send. Its parameters follow it on the same
 * line, so a value sits beside the task it belongs to.
 */
export function ComposerTaskControls({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const selectedTask = useGet(signals.taskChips.task$);
  const homeTask = useGet(signals.taskChips.home.task$);
  const formatEnabled =
    useLastResolved(composerPresentationFormatEnabled$) ?? false;
  const task = homeTask ?? selectedTask;
  // Quick actions only opens its tray; it sets nothing the run makes.
  if (task === null || task === "quickActions") {
    return null;
  }
  return (
    <>
      <div className="h-5 w-px shrink-0 bg-divider/60" aria-hidden />
      <ComposerSelectedTask
        signals={signals}
        task={task}
        iconOnly={task === "presentation" && formatEnabled}
      />
      {task === "presentation" && (
        <ComposerPresentationOptions
          signals={signals}
          formatEnabled={formatEnabled}
        />
      )}
      {task === "visualization" && (
        <ComposerVisualizationPreferences signals={signals} />
      )}
    </>
  );
}
