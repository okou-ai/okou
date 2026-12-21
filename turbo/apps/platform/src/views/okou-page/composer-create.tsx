import { ComposerPresentationOptions } from "./composer-presentation-options.tsx";
import { ComposerImageModelOptions } from "./composer-image-model-options.tsx";
import { ComposerVisualizationPreferences } from "./composer-visualization-preferences.tsx";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import type { ReactNode } from "react";
import { Route, Telescope, UserRoundSearch, X } from "lucide-react";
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
 * height the row it sits in happens to carry. Below the width rule its sides
 * close to the 8px of the icon buttons beside it, where the task chip is an
 * icon of its own.
 */
const TASK_CONTROL_SHAPE =
  "h-8 min-w-0 shrink-0 gap-2 px-2 text-[13px] font-normal leading-5 composer-wide:px-2.5";
/**
 * The label appears at the composer's width rule, the same width at which the
 * model picker shows its own, so in a narrow composer the task's row leaves
 * its width to the parameters. The icon and the accessible name still carry
 * the type.
 */
const TASK_CONTROL_LABEL = "hidden truncate composer-wide:block";

const TASK_ICONS = {
  ...COMPOSER_CREATE_ICONS,
  workflow: Route,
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
  removeLabel,
  onRemove,
}: {
  /** A 16px icon. */
  readonly icon: ReactNode;
  readonly label: string;
  readonly labelClassName: string;
  readonly removeLabel: string;
  readonly onRemove: () => void;
}) {
  return (
    <Button
      type="button"
      variant="neutral"
      className={cn(
        "group max-w-full",
        TASK_CONTROL_SHAPE,
        CREATE_CONTROL_FOCUS,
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
      <span className={labelClassName}>{label}</span>
    </Button>
  );
}

function ComposerSelectedTask({
  signals,
  task,
}: {
  readonly signals: ComposerSignals;
  readonly task: ComposerTask | HomeExploreKind;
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
      icon={<Icon size={16} />}
      label={label}
      labelClassName={task === "presentation" ? "hidden" : TASK_CONTROL_LABEL}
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
 * Where a narrow composer puts the task's line. Every arrangement keeps the
 * row of actions the same as with no task, so send never moves.
 *
 * - `inline`: a chip with nothing beside it is one more icon on that row.
 * - `above`: a row of its own, ordered above the actions.
 * - `fitted`: above, until the composer is wide enough for the chip and one
 *   parameter beside the actions; there the line takes the room the actions
 *   leave and the parameter truncates.
 *
 * At the composer's width rule each dissolves into the icon group.
 */
const TASK_LINE = {
  inline: "flex min-w-0 items-center gap-1 composer-wide:contents",
  above:
    "order-first flex min-w-0 basis-full items-center gap-1 composer-wide:contents",
  fitted:
    "order-first flex min-w-0 basis-full items-center gap-1 composer-task-inline:order-none composer-task-inline:basis-0 composer-task-inline:grow composer-wide:contents",
} as const;

/**
 * What the run will make, at the end of the footer's icon row.
 *
 * The selected task applies to the next send. Its parameters and `children`
 * follow it on the same line, so a value sits beside the task it belongs to.
 *
 * In a narrow composer the footer's icon group dissolves into the footer, so
 * the task's line can join the actions or order itself above them
 * (`TASK_LINE`). The composer-task-inline width is measured against one
 * parameter beside the actions alone; a Project or local folder chip in the
 * same row takes that room, so the line goes above. At the composer's
 * width rule the line dissolves back into the icon group, after a divider.
 * DOM order, and so focus order, is the same at every width.
 */
export function ComposerTaskControls({
  projectPicker,
  imageOptions,
  signals,
  children,
}: {
  readonly signals: ComposerSignals;
  readonly projectPicker: boolean;
  readonly imageOptions: boolean;
  readonly children?: ReactNode;
}) {
  const selectedTask = useGet(signals.taskChips.task$);
  const homeTask = useGet(signals.taskChips.home.task$);
  const localProject = useGet(signals.localProject$);
  const activeProject = useGet(signals.activeProject$);
  const task = homeTask ?? selectedTask;
  if (task === null) {
    return null;
  }
  const rowHasChip = projectPicker
    ? Boolean(signals.project || activeProject)
    : Boolean(signals.project?.projectId) || Boolean(localProject?.path);
  const parameters =
    task === "presentation"
      ? 2
      : task === "image" ||
          task === "visualization" ||
          task === "search" ||
          task === "research"
        ? 1
        : 0;
  const line = rowHasChip
    ? "above"
    : parameters === 0
      ? "inline"
      : parameters === 1
        ? "fitted"
        : "above";
  return (
    <div
      className={
        imageOptions
          ? "flex min-w-0 flex-1 items-center gap-0.5 composer-wide:order-last composer-wide:flex-initial composer-wide:gap-1.5"
          : TASK_LINE[line]
      }
    >
      <div
        className="hidden h-5 w-px shrink-0 bg-divider/60 composer-wide:block"
        aria-hidden
      />
      <ComposerSelectedTask signals={signals} task={task} />
      {task === "presentation" && (
        <ComposerPresentationOptions signals={signals} />
      )}
      {task === "image" && (
        <ComposerImageModelOptions signals={signals} showSize={imageOptions} />
      )}
      {task === "visualization" && (
        <ComposerVisualizationPreferences signals={signals} />
      )}
      {children}
    </div>
  );
}
