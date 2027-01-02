import type { ReactNode } from "react";
import { Check } from "lucide-react";
import { Radio, surfaceVariants, cn } from "@okouai/ui";
import { ConnectorIcon } from "../okou-page/components/settings/connector-icons.tsx";
import {
  settingsIcon,
  type SettingsIconKey,
} from "../okou-page/components/settings/settings-icon-assets.ts";
import { useMobileOnboarding } from "../onboarding/use-mobile-onboarding.ts";

/** Okou's own onboarding illustrations. */
export const ILLUSTRATION_BASE =
  "https://static.okou.io/web/assets/onboarding/";

export function OnboardingIllustration() {
  return (
    <img
      src={`${ILLUSTRATION_BASE}v4-choice-new-fit_480.png`}
      alt=""
      className="h-[96px] max-w-full object-contain max-sm:h-7 max-sm:max-w-7"
    />
  );
}

/**
 * A guide card. Its edge matches the sheet around it, and hover stays on the
 * warm ramp so it agrees with the fills drawn inside the card.
 */
export function stepSurface({
  radius,
  interactive,
  selected,
  className,
}: {
  readonly radius?: "standard" | "compact";
  readonly interactive?: boolean;
  readonly selected?: boolean;
  readonly className?: string;
} = {}) {
  return cn(
    surfaceVariants({ radius }),
    "border-border",
    selected
      ? "border-primary bg-primary-0 dark:bg-brand-subtle"
      : interactive && "hover:bg-gray-50 dark:hover:bg-card-hover",
    className,
  );
}

/**
 * A product mark from the settings icon set. `mark` is the size a mark takes
 * inside a line of text, next to the words it belongs to.
 */
const PRODUCT_MARK_SIZES = {
  choice: "h-14 w-14 max-sm:h-6 max-sm:w-6",
  header: "h-7 w-7",
  mark: "h-4 w-4",
} as const;

export function ProductMark({
  name,
  size = "header",
}: {
  readonly name: SettingsIconKey;
  readonly size?: keyof typeof PRODUCT_MARK_SIZES;
}) {
  return (
    <ConnectorIcon
      icon={settingsIcon(name)}
      className={PRODUCT_MARK_SIZES[size]}
    />
  );
}

/**
 * A step whose answer is one of a few options: the card itself is the control,
 * so it leads with the mark and the chosen one is bordered and ticked rather
 * than ticked in a circle. The surface stays the card's own: a tinted fill
 * would show through the illustrations, which carry an opaque white plate.
 * The radio stays behind it for the keyboard and screen readers.
 */
export function OnboardingPosterCard({
  value,
  selected,
  mark,
  preview,
  title,
  description,
  mobileTitle,
  mobileDescription,
  className,
}: {
  readonly value: string;
  readonly selected: boolean;
  readonly mark: ReactNode;
  /** Takes the place of the mark where the card has room for a picture. */
  readonly preview?: ReactNode;
  readonly title: string;
  readonly description: string;
  readonly mobileTitle?: string;
  readonly mobileDescription?: string;
  readonly className?: string;
}) {
  const mobile = useMobileOnboarding();
  return (
    <label
      className={cn(
        surfaceVariants({ interactive: true }),
        // Share the mark and copy rows so wrapped descriptions cannot move the titles.
        "relative cursor-default overflow-hidden text-center sm:row-span-2 sm:grid sm:grid-cols-1 sm:grid-rows-subgrid",
        "max-sm:flex max-sm:items-center max-sm:gap-3.5 max-sm:p-4 max-sm:text-left",
        className,
        selected && "border-primary",
      )}
    >
      {/* Hidden by a wrapper: the radio's own position and size utilities
          outrank `sr-only` on the control itself, which left a 16px box in
          the row. */}
      <span className="sr-only">
        <Radio value={value} />
      </span>
      {selected ? (
        <span
          className="absolute right-4 top-4 flex size-6 items-center justify-center rounded-full bg-primary text-primary-foreground max-sm:static max-sm:order-last max-sm:shrink-0"
          aria-hidden="true"
        >
          <Check size={14} />
        </span>
      ) : (
        <span
          className="hidden size-6 shrink-0 rounded-full border border-control-border max-sm:order-last max-sm:block"
          aria-hidden="true"
        />
      )}
      {preview && <span className="hidden p-2 pb-5 sm:block">{preview}</span>}
      <span
        className={cn(
          "flex items-center justify-center px-4 pb-7 pt-12 max-sm:size-11 max-sm:flex-none max-sm:rounded-xl max-sm:bg-gray-50 max-sm:p-0",
          preview && "sm:hidden",
        )}
      >
        {mark}
      </span>
      <span className="block px-8 pb-9 max-sm:min-w-0 max-sm:flex-1 max-sm:p-0 lg:max-xl:px-4">
        <span className="block text-sm font-medium text-foreground max-sm:text-base">
          {mobile ? (mobileTitle ?? title) : title}
        </span>
        <span className="mt-1 block text-sm leading-5 text-muted-foreground">
          {mobile ? (mobileDescription ?? description) : description}
        </span>
      </span>
    </label>
  );
}

/** A selectable tile, for the steps whose options are a list. */
export function OnboardingChoiceCard({
  value,
  selected,
  title,
  description,
  mobileTitle,
}: {
  readonly value: string;
  readonly selected: boolean;
  readonly title: string;
  readonly description: string;
  readonly mobileTitle: string;
}) {
  const mobile = useMobileOnboarding();
  return (
    <label
      className={cn(
        surfaceVariants({ interactive: true }),
        "block cursor-default px-4 py-3.5 max-sm:flex max-sm:min-h-16 max-sm:items-center max-sm:px-3 max-sm:py-2.5 max-sm:last:col-span-2",
        selected && "border-primary",
      )}
    >
      {/* The control sits on the title's line, with the summary under it. */}
      <span className="flex min-w-0 items-center gap-3 max-sm:w-full max-sm:gap-2">
        <Radio value={value} />
        <span className="min-w-0 text-sm font-medium text-foreground max-sm:[overflow-wrap:anywhere] sm:truncate">
          {mobile ? mobileTitle : title}
        </span>
      </span>
      <span className="mt-0.5 block pl-7 text-xs leading-5 text-muted-foreground max-sm:hidden">
        {description}
      </span>
    </label>
  );
}
