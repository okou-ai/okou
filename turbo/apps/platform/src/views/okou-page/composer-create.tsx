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
  earlyUsers: UserRoundSearch,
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
    earlyUsers: t(($) => {
      return $.chat.capabilityHome.earlyUsers.title;
    }),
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

/** The tag takes the space between the other actions. Its controls can
 * adapt to the actual room left by the model picker and microphone. */
export function ComposerTaskControls({
  task,
  imageOptions,
  signals,
  children,
}: {
  readonly task: ComposerTask | HomeExploreKind;
  readonly signals: ComposerSignals;
  readonly imageOptions: boolean;
  readonly children?: ReactNode;
}) {
  return (
    // Reserve space for a tag with compact controls before the footer wraps.
    <div className="@container/task flex min-w-28 flex-1 items-center gap-0.5 text-muted-foreground composer-wide:contents">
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
