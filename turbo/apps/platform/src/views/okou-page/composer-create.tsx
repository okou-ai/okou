import { ComposerPresentationOptions } from "./composer-presentation-options.tsx";
import { ComposerImageModelOptions } from "./composer-image-model-options.tsx";
import { ComposerVisualizationPreferences } from "./composer-visualization-preferences.tsx";
import { useSet } from "ccstate-react";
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
  className,
  removeLabel,
  onRemove,
}: {
  /** A 16px icon. */
  readonly icon: ReactNode;
  readonly label: string;
  readonly labelClassName: string;
  readonly className?: string;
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
        className,
        CREATE_CONTROL_FOCUS,
      )}
      aria-label={removeLabel}
      onClick={onRemove}
    >
      {/*
        Both glyphs share one box and swap in place, so the chip's width does not
        change between rest and hover.
      */}
      <span className="relative inline-flex size-4 shrink-0 items-center justify-center text-muted-foreground">
        <span className="flex group-hover:opacity-0" aria-hidden>
          {icon}
        </span>
        <X
          size={16}
          className="absolute opacity-0 group-hover:opacity-100"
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
  stacked,
}: {
  readonly signals: ComposerSignals;
  readonly task: ComposerTask | HomeExploreKind;
  readonly stacked: boolean;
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
  const showStackedLabel = stacked && task !== "presentation";
  return (
    <ComposerChoiceChip
      icon={<Icon size={16} />}
      label={label}
      className={showStackedLabel ? "@min-[18rem]/task:px-2.5" : undefined}
      labelClassName={
        task === "presentation"
          ? "hidden"
          : showStackedLabel
            ? "hidden truncate @min-[18rem]/task:block composer-wide:block"
            : TASK_CONTROL_LABEL
      }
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

/** The tag takes either its own row above the actions (for multi-parameter
 * tasks in narrow composers) or the space beside Send. Its controls adapt to
 * that container width. */
export function ComposerTaskControls({
  task,
  imageOptions,
  stacked = false,
  signals,
  children,
}: {
  readonly task: ComposerTask | HomeExploreKind;
  readonly signals: ComposerSignals;
  readonly imageOptions: boolean;
  readonly stacked?: boolean;
  readonly children?: ReactNode;
}) {
  return (
    // Reserve space for a tag with compact controls before the footer wraps.
    <div
      className={cn(
        "@container/task flex items-center text-muted-foreground composer-wide:contents",
        stacked
          ? "order-first min-w-0 basis-full gap-1.5"
          : "min-w-28 flex-1 gap-0.5",
      )}
    >
      <div
        className="hidden h-5 w-px shrink-0 bg-divider/60 composer-wide:block"
        aria-hidden
      />
      <ComposerSelectedTask signals={signals} task={task} stacked={stacked} />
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
