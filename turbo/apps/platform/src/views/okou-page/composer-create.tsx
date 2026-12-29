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

// Leave room for the controls that change the result before naming the task.
const TASK_LABELS = {
  image: "@min-[18rem]/task:block",
  presentation: "@min-[20rem]/task:block",
  visualization: "@min-[7rem]/task:group-only:block @min-[14rem]/task:block",
  search: "@min-[13rem]/task:block",
  research: "@min-[13rem]/task:block",
  document: "@min-[7rem]/task:block",
  website: "@min-[7rem]/task:block",
  workflow: "@min-[7rem]/task:block",
} as const;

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
  grouped,
  removeLabel,
  onRemove,
}: {
  /** A 16px icon. */
  readonly icon: ReactNode;
  readonly label: string;
  readonly labelClassName: string;
  readonly grouped: boolean;
  readonly removeLabel: string;
  readonly onRemove: () => void;
}) {
  return (
    <Button
      type="button"
      variant="neutral"
      className={cn(
        "group max-w-full",
        "h-8 min-w-0 shrink-0 gap-1.5 px-2 text-[13px] font-normal leading-5 @max-[8rem]/task:px-1 task-wide:gap-2 task-wide:px-2.5",
        grouped &&
          "@max-[22rem]/task:rounded-r-none @max-[22rem]/task:border-0 @max-[22rem]/task:bg-transparent",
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
  grouped,
  signals,
  task,
}: {
  readonly grouped: boolean;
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
      grouped={grouped}
      icon={<Icon size={16} />}
      label={label}
      labelClassName={cn("hidden truncate", TASK_LABELS[task])}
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
  const grouped = task === "image" || task === "presentation";
  return (
    <div className="@container/task flex min-w-0 flex-1 items-center gap-1 text-muted-foreground composer-wide:min-w-32 composer-wide:gap-1.5">
      <div
        className="hidden h-5 w-px shrink-0 bg-divider/60 task-wide:block"
        aria-hidden
      />
      <div
        className={
          grouped
            ? "inline-flex min-w-0 max-w-full items-center rounded-lg bg-control-surface ring-1 ring-inset ring-control-border task-wide:contents"
            : "contents"
        }
      >
        <ComposerSelectedTask signals={signals} task={task} grouped={grouped} />
        {task === "presentation" && (
          <ComposerPresentationOptions signals={signals} />
        )}
        {task === "image" && (
          <ComposerImageModelOptions
            signals={signals}
            showSize={imageOptions}
          />
        )}
        {task === "visualization" && (
          <ComposerVisualizationPreferences signals={signals} />
        )}
      </div>
      {children}
    </div>
  );
}
