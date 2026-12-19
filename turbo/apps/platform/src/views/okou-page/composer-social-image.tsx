import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Check, ChevronDown, X } from "lucide-react";
import {
  InlineReferenceContent,
  inlineReferenceVariants,
  Popover,
  PopoverClose,
  PopoverContent,
  PopoverItem,
  PopoverTitle,
  PopoverTrigger,
  cn,
} from "@okouai/ui";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import {
  SOCIAL_FORMATS,
  SOCIAL_IMAGE_BASE,
  socialImageSelection,
  type SocialFormat,
} from "@okouai/core/social-image-templates";
import type { SocialImageChip } from "../../signals/okou-page/composer-social-image.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";

const platforms = Object.freeze([
  ...new Set(
    SOCIAL_FORMATS.map((format) => {
      return format.platform;
    }),
  ),
]);

function dimensions(format: SocialFormat) {
  return `${format.width} × ${format.height}`;
}

function PlatformIcon({
  platform,
}: {
  readonly platform: SocialFormat["platform"];
}) {
  return (
    <img
      alt=""
      className={cn(
        "size-4 shrink-0",
        (platform === "X" || platform === "Threads" || platform === "TikTok") &&
          "dark:invert",
      )}
      src={`${SOCIAL_IMAGE_BASE}/platforms/${platform.toLowerCase()}.png`}
    />
  );
}

function FormatOptions({
  chip,
  commit,
}: {
  readonly chip: SocialImageChip;
  readonly commit: (next: SocialFormat) => void;
}) {
  const { design, format } = chip.selection;
  const { t } = useTranslation();
  const labels = t(
    ($) => {
      return $.chat.templates.socialFormats;
    },
    { returnObjects: true },
  );
  const platform = useGet(chip.platform$);
  const setPlatform = useSet(chip.platform$);
  const preview = useGet(chip.preview$);
  const setPreview = useSet(chip.preview$);
  return (
    <>
      <div className="hidden w-52 shrink-0 flex-col items-center gap-2 rounded-lg bg-muted p-2 sm:flex">
        <img
          alt={design.title}
          className="h-48 min-h-0 w-full flex-1 object-contain"
          src={r2ImageTransformUrl(socialImageSelection(design, preview).url, {
            width: 480,
          })}
        />
        <span className="text-xs text-muted-foreground">
          {dimensions(preview)}
        </span>
      </div>
      <div className="flex min-w-0 flex-1 flex-col">
        <div className="grid grid-cols-8">
          {platforms.map((name) => {
            return (
              <button
                key={name}
                type="button"
                title={name}
                aria-label={name}
                aria-pressed={name === platform}
                className="flex h-8 items-center justify-center rounded-lg hover:bg-state-hover aria-pressed:bg-state-selected"
                onClick={() => {
                  const first = SOCIAL_FORMATS.find((row) => {
                    return row.platform === name;
                  });
                  if (first) {
                    setPlatform(name);
                    // eslint-disable-next-line ccstate/no-multi-command-in-handler -- Legacy 20261218: existing multi-command handler; consolidate into a single semantic command and do not add new usages.
                    setPreview(name === format.platform ? format : first);
                  }
                }}
              >
                <PlatformIcon platform={name} />
              </button>
            );
          })}
        </div>
        <div className="flex items-center justify-between pl-2">
          <PopoverTitle className="text-sm">{platform}</PopoverTitle>
          <PopoverClose
            aria-label={t(($) => {
              return $.actions.close;
            })}
            className="rounded-md p-2 text-muted-foreground hover:bg-state-hover"
          >
            <X className="size-4" aria-hidden />
          </PopoverClose>
        </div>
        <div key={platform} className="max-h-64 overflow-y-auto">
          {SOCIAL_FORMATS.filter((row) => {
            return row.platform === platform;
          }).map((row) => {
            const active = row === format;
            return (
              <PopoverClose
                key={row.placement}
                render={
                  <PopoverItem className="text-sm aria-pressed:bg-state-selected" />
                }
                aria-label={`${labels[row.placement]} ${dimensions(row)}`}
                aria-pressed={active}
                onMouseEnter={() => {
                  setPreview(row);
                }}
                onFocus={() => {
                  setPreview(row);
                }}
                onClick={() => {
                  commit(row);
                }}
              >
                <img
                  alt=""
                  src={r2ImageTransformUrl(
                    socialImageSelection(design, row).url,
                    { width: 96 },
                  )}
                  className="size-8 shrink-0 object-contain"
                />
                <span className="min-w-0 flex-1">{labels[row.placement]}</span>
                <span className="whitespace-nowrap text-xs text-muted-foreground">
                  {dimensions(row)}
                </span>
                <Check aria-hidden className={cn(!active && "invisible")} />
              </PopoverClose>
            );
          })}
        </div>
      </div>
    </>
  );
}

function SocialImagePicker({
  chip,
  composer,
}: {
  readonly chip: SocialImageChip;
  readonly composer: ComposerSignals;
}) {
  const { t } = useTranslation();
  const labels = t(
    ($) => {
      return $.chat.templates.socialFormats;
    },
    { returnObjects: true },
  );
  const { design, format, url } = chip.selection;
  const reset = useSet(chip.reset$);
  const choose = useSet(chip.choose$);
  const remember = useSet(composer.taskChips.socialChoices$);
  const saveDraft = useSet(composer.draft.save$);
  const pageSignal = useGet(pageSignal$);
  function commit(next: SocialFormat | null) {
    choose(next);
    if (next) {
      // eslint-disable-next-line ccstate/no-multi-command-in-handler -- Legacy 20261218: existing multi-command handler; consolidate into a single semantic command and do not add new usages.
      remember((previous) => {
        return new Map(previous).set(
          design.slug,
          socialImageSelection(design, next),
        );
      });
    }
    detach(saveDraft(pageSignal), Reason.DomCallback);
  }
  const label = `${design.title} · ${format.platform} · ${labels[format.placement]} ${dimensions(format)}`;
  return (
    <InlineReferenceContent host={chip.host}>
      <span
        className={cn(
          inlineReferenceVariants({ padding: "none" }),
          "max-w-full gap-0 select-none",
        )}
      >
        <Popover
          onOpenChange={(open) => {
            if (open) {
              reset();
            }
          }}
        >
          <PopoverTrigger
            aria-label={label}
            className="group flex h-full min-w-0 items-center gap-1 rounded-l-md px-1.5 transition-colors hover:bg-state-hover focus-visible:bg-state-hover data-popup-open:bg-state-hover"
          >
            <img
              alt=""
              src={r2ImageTransformUrl(url, { width: 96 })}
              className="size-5 shrink-0 rounded-sm object-contain"
            />
            <span className="mr-1 min-w-0 truncate">{design.title}</span>
            <PlatformIcon platform={format.platform} />
            <span className="hidden truncate sm:block">
              {format.platform} · {labels[format.placement]}
            </span>
            <span className="whitespace-nowrap text-xs text-muted-foreground">
              {dimensions(format)}
            </span>
            <ChevronDown
              className="size-3 shrink-0 text-muted-foreground group-data-[popup-open]:rotate-180"
              aria-hidden
            />
          </PopoverTrigger>
          <PopoverContent
            side="top"
            align="start"
            className="flex max-h-[var(--available-height)] w-80 max-w-[var(--available-width)] gap-2 overflow-y-auto p-2 sm:w-[34rem]"
          >
            <FormatOptions chip={chip} commit={commit} />
          </PopoverContent>
        </Popover>
        <button
          type="button"
          aria-label={t(
            ($) => {
              return $.chat.templates.removeTemplate;
            },
            { title: design.title },
          )}
          className="flex h-full w-7 shrink-0 items-center justify-center rounded-r-md border-l border-state-pressed text-muted-foreground transition-colors hover:bg-state-hover hover:text-foreground focus-visible:bg-state-hover"
          onClick={() => {
            commit(null);
          }}
        >
          <X className="size-3" aria-hidden />
        </button>
      </span>
    </InlineReferenceContent>
  );
}

export function EditorSocialImages({
  composer,
}: {
  readonly composer: ComposerSignals;
}) {
  const chips = useGet(composer.editor.socialChips$);
  return chips.map((chip) => {
    return <SocialImagePicker key={chip.key} composer={composer} chip={chip} />;
  });
}
