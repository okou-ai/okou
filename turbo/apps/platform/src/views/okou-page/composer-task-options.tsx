import { useTranslation } from "react-i18next";
import { useSet } from "ccstate-react";
import { Shapes, X } from "lucide-react";
import {
  Button,
  Popover,
  PopoverContent,
  PopoverItem,
  PopoverSeparator,
  PopoverTitle,
  PopoverTrigger,
  ScrollArea,
  ScrollBar,
  useMediaQuery,
} from "@okouai/ui";
import {
  DropdownChevron,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
} from "@okouai/ui/components/ui/select";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { CREATE_TASKS } from "./composer-capabilities.ts";
import { ComposerImageModelOptions } from "./composer-image-model-options.tsx";
import {
  ComposerOptionsDrawer,
  type ComposerOptionLayout,
} from "./composer-options-drawer.tsx";
import { ComposerPresentationOptions } from "./composer-presentation-options.tsx";
import { COMPOSER_CREATE_ICONS } from "./slash-workflow.tsx";
import type { ReactNode } from "react";

interface TaskOptionsProps {
  readonly task: "image" | "presentation";
  readonly signals: ComposerSignals;
  readonly imageOptions: boolean;
}

function TaskSwitch({
  signals,
  task,
}: Pick<TaskOptionsProps, "signals" | "task">) {
  const { t } = useTranslation();
  const selectTask = useSet(signals.taskChips.selectTask$);
  const labels = t(
    ($) => {
      return $.chat.taskChips.tasks;
    },
    { returnObjects: true },
  );
  const switchLabel = t(($) => {
    return $.chat.taskChips.switchTask;
  });
  const items = CREATE_TASKS.map(({ task: value }) => {
    return { value, label: labels[value] };
  });
  return (
    <Select
      items={items}
      value={task}
      onValueChange={(next) => {
        if (next && next !== task) {
          selectTask(next);
        }
      }}
    >
      <SelectTrigger
        aria-label={switchLabel}
        className="h-auto min-h-11 gap-3 border-0 bg-transparent px-2 hover:bg-state-hover"
      >
        <Shapes aria-hidden className="size-4 text-muted-foreground" />
        <span className="flex-1 text-left">{switchLabel}</span>
      </SelectTrigger>
      <SelectContent
        side="top"
        align="start"
        className="w-[var(--anchor-width)]"
      >
        {items.map(({ value, label }) => {
          const Icon = COMPOSER_CREATE_ICONS[value];
          return (
            <SelectItem
              key={value}
              value={value}
              label={label}
              className="min-h-11"
            >
              <span className="flex items-center gap-3">
                <Icon
                  aria-hidden
                  className="size-4 shrink-0 text-muted-foreground"
                />
                {label}
              </span>
            </SelectItem>
          );
        })}
      </SelectContent>
    </Select>
  );
}

function Options({
  task,
  signals,
  imageOptions,
  layout,
}: TaskOptionsProps & { readonly layout: ComposerOptionLayout }) {
  return task === "image" ? (
    <ComposerImageModelOptions
      signals={signals}
      showSize={imageOptions}
      layout={layout}
    />
  ) : (
    <ComposerPresentationOptions
      signals={signals}
      inMenu={layout !== "inline"}
    />
  );
}

/** The toolbar follows its container. Only the portalled surface depends on the viewport. */
export function ComposerTaskOptions({
  inlineChip,
  ...props
}: TaskOptionsProps & { readonly inlineChip: ReactNode }) {
  const { task, signals } = props;
  const { t } = useTranslation();
  const mobile = useMediaQuery("(width < 640px)");
  const selectTask = useSet(signals.taskChips.selectTask$);
  const label = t(($) => {
    return $.artifacts.kinds[task];
  });
  const title = t(
    ($) => {
      return $.chat.taskChips.taskSettings;
    },
    { task: label },
  );
  const Icon = COMPOSER_CREATE_ICONS[task];
  const trigger = (
    <Button
      type="button"
      variant="quiet"
      size="sm"
      aria-label={title}
      onMouseDown={(event) => {
        // Blurring the editor restores the bottom navigation and can move
        // this button before mouseup. Let the drawer take focus on click.
        if (
          event.button === 0 &&
          event.currentTarget.closest('[data-keyboard-open="true"]')
        ) {
          event.preventDefault();
        }
      }}
      className="max-w-full min-w-0 gap-1.5 rounded-full bg-blue-50 px-3 text-[13px] font-medium text-blue-700 hover:bg-blue-100 hover:text-blue-800 data-popup-open:bg-blue-100 dark:bg-blue-400/15 dark:text-blue-300 dark:hover:bg-blue-400/25 dark:hover:text-blue-200 dark:data-popup-open:bg-blue-400/25 @max-[9rem]/task:gap-1 @max-[9rem]/task:px-2 @max-[9rem]/task:text-xs"
    >
      <Icon aria-hidden />
      {task === "presentation" ? (
        <>
          <span className="truncate @max-[9rem]/task:hidden">{label}</span>
          <span className="hidden truncate @min-[6.5rem]/task:@max-[9rem]/task:block">
            {t(($) => {
              return $.chat.taskChips.shortPresentation;
            })}
          </span>
        </>
      ) : (
        <span className="truncate @max-[5.5rem]/task:hidden">{label}</span>
      )}
      <DropdownChevron />
    </Button>
  );
  const content = (
    <ScrollArea.Root className="flex min-h-0 flex-col">
      <ScrollArea.Viewport className="min-h-0" focusable={false}>
        <ScrollArea.Content>
          <Options {...props} layout={mobile ? "drawer" : "popover"} />
          <PopoverSeparator className="mx-0 my-1" />
          <TaskSwitch signals={signals} task={task} />
          <PopoverItem
            className="min-h-11 gap-3 text-muted-foreground"
            onClick={() => {
              selectTask(null);
            }}
          >
            <X aria-hidden />
            {t(
              ($) => {
                return $.chat.taskChips.removeTask;
              },
              { task: label },
            )}
          </PopoverItem>
        </ScrollArea.Content>
      </ScrollArea.Viewport>
      <ScrollBar />
    </ScrollArea.Root>
  );
  if (mobile) {
    return (
      <ComposerOptionsDrawer trigger={trigger} label={title}>
        {content}
      </ComposerOptionsDrawer>
    );
  }
  return (
    <>
      <div className="hidden composer-wide:task-wide:contents">
        {inlineChip}
        <Options {...props} layout="inline" />
      </div>
      <div className="min-w-0 max-w-full composer-wide:task-wide:hidden">
        <Popover>
          <PopoverTrigger render={trigger} />
          <PopoverContent
            side="top"
            align="start"
            className="flex max-h-[var(--available-height)] w-80 max-w-[var(--available-width)] flex-col p-1"
          >
            <PopoverTitle className="sr-only">{title}</PopoverTitle>
            {content}
          </PopoverContent>
        </Popover>
      </div>
    </>
  );
}
