import type { AmbientAction } from "../../signals/okou-page/ambient-preview.ts";
import { Button, IconButton } from "@okouai/ui";
import { DialogHeader, DialogTitle } from "@okouai/ui/components/ui/dialog";
import { cn } from "@okouai/ui/lib/utils";
import type { BuiltinPresentationTemplateItem } from "@okouai/api-contracts/contracts/builtin-templates";
import { useGet, useSet } from "ccstate-react";
import {
  ChevronLeft,
  ChevronRight,
  Eye,
  EyeOff,
  Pause,
  Play,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import {
  TEMPLATE_DETAIL_FOOTER,
  TEMPLATE_DETAIL_STAGE_ARROW,
} from "./template-detail-layout.tsx";
import { TEMPLATE_TILE_MEDIA } from "./template-tile.ts";

const playerKeys: ReadonlyMap<string, AmbientAction> = new Map([
  ["ArrowLeft", "previous"],
  ["ArrowUp", "previous"],
  ["PageUp", "previous"],
  ["ArrowRight", "next"],
  ["ArrowDown", "next"],
  ["PageDown", "next"],
  ["Home", "first"],
  ["End", "last"],
  ["b", "background"],
  ["B", "background"],
  ["p", "pause"],
  ["P", "pause"],
  [" ", "pause"],
] as const);

export function AmbientPreview({
  item,
  showcase,
  signals,
  onSelect,
}: {
  readonly item: BuiltinPresentationTemplateItem;
  readonly showcase: { readonly title: string; readonly url: string };
  readonly signals: ComposerSignals;
  readonly onSelect: () => void;
}) {
  const { t } = useTranslation();
  const player = signals.template.ambient;
  const bind = useSet(player.bind$);
  const status = useGet(player.status$);
  const control = useSet(player.control$);
  const focus = useSet(signals.template.focusTemplatePreviewRef$);
  const title = t(
    ($) => {
      return $.artifacts.templates.slidePreview;
    },
    { title: item.title },
  );
  return (
    <>
      <DialogHeader className="shrink-0 justify-center px-6 py-5 pr-14 text-left">
        <DialogTitle className="flex min-w-0 items-baseline gap-3 text-base">
          <span className="shrink-0">{item.title}</span>
          <span className="truncate text-sm font-normal text-muted-foreground">
            {showcase.title}
          </span>
        </DialogTitle>
      </DialogHeader>
      <div className="mx-4 mb-4 flex aspect-video min-h-0 flex-auto items-center justify-center [container-type:size] sm:mx-6">
        <div
          ref={focus}
          tabIndex={0}
          role="group"
          aria-label={title}
          className={cn(
            TEMPLATE_TILE_MEDIA,
            "group/stage isolate aspect-video w-[min(100cqw,calc(100cqh*16/9))] focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none",
          )}
          onKeyDown={(event) => {
            if (
              event.altKey ||
              event.ctrlKey ||
              event.metaKey ||
              event.defaultPrevented ||
              event.target !== event.currentTarget
            ) {
              return;
            }
            const action = playerKeys.get(event.key);
            if (action) {
              event.preventDefault();
              control(action);
            }
          }}
        >
          {!status && (
            <img
              alt=""
              src={item.cardPreviewImage}
              className="absolute inset-0 size-full object-contain"
            />
          )}
          <iframe
            ref={bind}
            src={showcase.url + "#preview"}
            sandbox="allow-scripts"
            referrerPolicy="no-referrer"
            title={showcase.title}
            className={cn(
              "absolute inset-0 size-full border-0",
              !status && "invisible",
            )}
          />
          <button
            type="button"
            aria-label={t(($) => {
              return $.artifacts.templates.previousSlide;
            })}
            disabled={!status || (status.page === 0 && !status.background)}
            className={cn(
              TEMPLATE_DETAIL_STAGE_ARROW,
              "left-3 [@media(hover:none)]:hidden",
            )}
            onClick={() => {
              control("previous");
            }}
          >
            <ChevronLeft size={16} />
          </button>
          <button
            type="button"
            aria-label={t(($) => {
              return $.artifacts.templates.nextSlide;
            })}
            disabled={
              !status ||
              (status.page >= item.slideCount - 1 && !status.background)
            }
            className={cn(
              TEMPLATE_DETAIL_STAGE_ARROW,
              "right-3 [@media(hover:none)]:hidden",
            )}
            onClick={() => {
              control("next");
            }}
          >
            <ChevronRight size={16} />
          </button>
        </div>
      </div>
      <AmbientControls signals={signals} onSelect={onSelect} />
    </>
  );
}

function AmbientControls({
  signals,
  onSelect,
}: {
  readonly signals: ComposerSignals;
  readonly onSelect: () => void;
}) {
  const { t } = useTranslation();
  const status = useGet(signals.template.ambient.status$);
  const control = useSet(signals.template.ambient.control$);
  const pauseLabel = status?.paused
    ? t(($) => {
        return $.artifacts.templates.playBackground;
      })
    : t(($) => {
        return $.artifacts.templates.pauseBackground;
      });
  const backgroundLabel = status?.background
    ? t(($) => {
        return $.artifacts.templates.showContent;
      })
    : t(($) => {
        return $.artifacts.templates.backgroundOnly;
      });
  return (
    <div className={cn(TEMPLATE_DETAIL_FOOTER, "gap-1 px-3 sm:gap-3 sm:px-6")}>
      <IconButton
        aria-label={pauseLabel}
        showTooltip
        disabled={!status}
        onClick={() => {
          control("pause");
        }}
      >
        {status?.paused ? <Play size={16} /> : <Pause size={16} />}
      </IconButton>
      <Button
        type="button"
        variant="quiet"
        disabled={!status}
        aria-label={backgroundLabel}
        onClick={() => {
          control("background");
        }}
      >
        {status?.background ? <Eye size={16} /> : <EyeOff size={16} />}
        <span className="hidden sm:inline">{backgroundLabel}</span>
      </Button>
      <span className="hidden text-sm text-muted-foreground lg:inline">
        {t(($) => {
          return $.artifacts.templates.slideGesture;
        })}
      </span>
      <Button type="button" size="lg" onClick={onSelect}>
        {t(($) => {
          return $.artifacts.templates.useThisTemplate;
        })}
      </Button>
    </div>
  );
}
