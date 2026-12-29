import { ComposerTaskOptions } from "./composer-task-options.tsx";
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
  image: "",
  presentation: "",
  visualization:
    "hidden @min-[7rem]/task:group-only:block @min-[14rem]/task:block",
  audience: "hidden @min-[13rem]/task:block",
  search: "hidden @min-[13rem]/task:block",
  research: "hidden @min-[13rem]/task:block",
  document: "hidden @min-[7rem]/task:block",
  website: "hidden @min-[7rem]/task:block",
  workflow: "hidden @min-[7rem]/task:block",
} as const;

const TASK_ICONS = {
  ...COMPOSER_CREATE_ICONS,
  workflow: Route,
  audience: UserRoundSearch,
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
        "h-8 min-w-0 shrink-0 gap-1.5 px-2 text-[13px] font-normal leading-5 @max-[8rem]/task:px-1 task-wide:gap-2 task-wide:px-2.5",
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
    audience: t(($) => {
      return $.chat.capabilityHome.audience.title;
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
      labelClassName={cn("truncate", TASK_LABELS[task])}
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
  const chip = <ComposerSelectedTask signals={signals} task={task} />;
  return (
    <div className="@container/task flex min-w-0 flex-1 items-center gap-1 text-muted-foreground composer-wide:min-w-32 composer-wide:gap-1.5">
      <div
        className="hidden h-5 w-px shrink-0 bg-divider/60 task-wide:block"
        aria-hidden
      />
      {task === "image" || task === "presentation" ? (
        <ComposerTaskOptions
          key={task}
          task={task}
          signals={signals}
          imageOptions={imageOptions}
          inlineChip={chip}
        />
      ) : (
        <div className="contents">
          {chip}
          {task === "visualization" && (
            <ComposerVisualizationPreferences signals={signals} />
          )}
        </div>
      )}
      {children}
    </div>
  );
}
