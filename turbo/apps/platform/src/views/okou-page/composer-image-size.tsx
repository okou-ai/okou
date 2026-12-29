import { Drawer as DrawerPrimitive } from "@base-ui/react/drawer";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Check, ChevronDown, Scaling } from "lucide-react";
import {
  cn,
  Popover,
  PopoverClose,
  PopoverContent,
  PopoverItem,
  PopoverTitle,
  PopoverTrigger,
} from "@okouai/ui";
import {
  SOCIAL_FORMATS,
  SOCIAL_IMAGE_BASE,
  type SocialFormat,
} from "@okouai/core/social-image-templates";
import type { ComposerCreateSignals } from "../../signals/okou-page/composer-create.ts";
import { ComposerImageDrawer } from "./composer-image-drawer.tsx";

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

// Use small whole numbers where possible. Some platform covers are specified
// in rounded pixels, for which a decimal ratio is more legible on a phone.
function compactRatio({ width, height }: SocialFormat) {
  let a: number = width;
  let b: number = height;
  while (b) {
    [a, b] = [b, a % b];
  }
  return Math.max(width, height) / a <= 16
    ? `${width / a}:${height / a}`
    : `${Number((width / height).toFixed(2))}:1`;
}

function FormatGlyph({ format }: { readonly format: SocialFormat }) {
  const scale = 18 / Math.max(format.width, format.height);
  const width = format.width * scale;
  const height = format.height * scale;
  return (
    <svg aria-hidden viewBox="0 0 22 22" className="text-muted-foreground">
      <rect
        x={(22 - width) / 2}
        y={(22 - height) / 2}
        width={width}
        height={height}
        rx="1.5"
        stroke="currentColor"
        strokeWidth="1.5"
        fill="none"
      />
    </svg>
  );
}

function FormatOptions({
  create,
  mobile,
  auto,
}: {
  readonly create: ComposerCreateSignals;
  readonly mobile: boolean;
  readonly auto: string;
}) {
  const { t } = useTranslation();
  const labels = t(
    ($) => {
      return $.chat.templates.socialFormats;
    },
    { returnObjects: true },
  );
  const platform = useGet(create.imagePlatform$);
  const selectPlatform = useSet(create.selectImagePlatform$);
  const selected = useGet(create.imageSize$);
  const select = useSet(create.selectImageSize$);
  const Close = mobile ? DrawerPrimitive.Close : PopoverClose;
  const item = (
    <PopoverItem className="min-h-11 text-sm aria-pressed:bg-state-selected" />
  );
  return (
    <div className="min-h-0 overflow-y-auto">
      <Close
        render={item}
        aria-pressed={!selected}
        onClick={() => {
          select(null);
        }}
      >
        <Scaling aria-hidden className="text-muted-foreground" />
        {auto}
        {!selected && <Check aria-hidden className="ml-auto" />}
      </Close>
      <div className="mt-1 grid grid-cols-8 border-t border-divider pt-1">
        {platforms.map((name) => {
          return (
            <button
              key={name}
              type="button"
              aria-label={name}
              aria-pressed={name === platform}
              className="flex h-11 items-center justify-center rounded-lg hover:bg-state-hover aria-pressed:bg-state-selected sm:h-8"
              onClick={() => {
                selectPlatform(name);
              }}
            >
              <PlatformIcon platform={name} />
            </button>
          );
        })}
      </div>
      <div className="px-2 py-1.5 text-sm font-medium">{platform}</div>
      {SOCIAL_FORMATS.filter((row) => {
        return row.platform === platform;
      }).map((row) => {
        const active = row === selected;
        return (
          <Close
            key={row.placement}
            render={item}
            aria-label={`${labels[row.placement]} ${dimensions(row)}`}
            aria-pressed={active}
            onClick={() => {
              select(row);
            }}
          >
            <FormatGlyph format={row} />
            <span className="min-w-0 flex-1">{labels[row.placement]}</span>
            <span className="whitespace-nowrap text-xs text-muted-foreground">
              {dimensions(row)}
            </span>
            <Check aria-hidden className={cn(!active && "invisible")} />
          </Close>
        );
      })}
    </div>
  );
}

export function ComposerImageSize({
  create,
  mobile,
}: {
  readonly create: ComposerCreateSignals;
  readonly mobile: boolean;
}) {
  const { t } = useTranslation();
  const selected = useGet(create.imageSize$);
  const selectPlatform = useSet(create.selectImagePlatform$);
  const label = t(($) => {
    return $.chat.composer.create.imageSize;
  });
  const auto = t(($) => {
    return $.chat.composer.create.imageSizeAuto;
  });
  const value = selected
    ? `${selected.platform} · ${dimensions(selected)}`
    : auto;
  const trigger = (
    <button
      type="button"
      aria-label={`${label} · ${value}`}
      className="flex h-8 min-w-6 shrink-0 items-center justify-center gap-1 whitespace-nowrap rounded-r-lg border-l border-control-border px-1 text-xs text-muted-foreground hover:bg-state-hover data-popup-open:bg-state-hover @min-[11rem]/task:px-2 task-wide:gap-1.5 task-wide:rounded-lg task-wide:border-transparent"
    >
      <span className="hidden @max-[6.5rem]/task:block @min-[12.5rem]/task:block">
        {selected ? (
          <PlatformIcon platform={selected.platform} />
        ) : (
          <Scaling aria-hidden className="size-4" />
        )}
      </span>
      <span className="hidden @min-[15rem]/task:inline">
        {selected ? dimensions(selected) : auto}
      </span>
      <span className="hidden @min-[6.5rem]/task:@max-[15rem]/task:inline">
        {selected
          ? compactRatio(selected)
          : t(($) => {
              return $.chat.composer.create.slideCountAuto;
            })}
      </span>
      <ChevronDown
        className="hidden size-3 shrink-0 opacity-70 task-wide:block"
        aria-hidden
      />
    </button>
  );
  const options = <FormatOptions create={create} mobile={mobile} auto={auto} />;
  function onOpenChange(open: boolean) {
    if (open) {
      selectPlatform(selected?.platform ?? SOCIAL_FORMATS[0].platform);
    }
  }
  return mobile ? (
    <ComposerImageDrawer
      label={label}
      trigger={trigger}
      onOpenChange={onOpenChange}
    >
      {options}
    </ComposerImageDrawer>
  ) : (
    <Popover onOpenChange={onOpenChange}>
      <PopoverTrigger render={trigger} />
      <PopoverContent
        side="top"
        align="start"
        className="flex max-h-[var(--available-height)] w-88 max-w-[var(--available-width)] flex-col p-2"
      >
        <PopoverTitle className="sr-only">{label}</PopoverTitle>
        {options}
      </PopoverContent>
    </Popover>
  );
}
