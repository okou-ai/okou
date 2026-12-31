import { TemplateCard, type TemplatePreviewEvents } from "./template-card.tsx";
import { TEMPLATE_TILE_NAME } from "./template-tile.ts";
import type { ReactNode } from "react";
import { Button, cn } from "@okouai/ui";
import { useTranslation } from "react-i18next";

/**
 * The corner control appears with the pointer over the cover, or a keyboard
 * focus inside it, on a surface tinted for the cover under it. A device with
 * no hover keeps it shown.
 */
const CORNER_CONTROL =
  "absolute top-2 right-2 z-20 [@media(hover:hover)]:opacity-0 [@media(hover:hover)]:group-hover/suggestion:opacity-100 [@media(hover:hover)]:group-has-[:focus-visible]/suggestion:opacity-100";

function cornerTone(previewTone: "light" | "dark" | undefined) {
  return cn(
    !previewTone &&
      "bg-[rgb(0_0_0/0.45)] text-[#ffffff] hover:bg-[rgb(0_0_0/0.6)]",
    // Keep backdrop-filter off while the corner control is hidden at opacity-0;
    // dozens of idle blur surfaces inside one scroll container break macOS GPU
    // compositing.
    previewTone &&
      "border [@media(hover:none)]:backdrop-blur-sm [@media(hover:hover)]:group-hover/suggestion:backdrop-blur-sm [@media(hover:hover)]:group-has-[:focus-visible]/suggestion:backdrop-blur-sm",
    previewTone === "light" &&
      "border-[rgb(40_48_82/0.25)] bg-[rgb(255_255_255/0.63)] text-[#21252f] hover:bg-[rgb(255_255_255/0.85)]",
    previewTone === "dark" &&
      "border-[rgb(255_255_255/0.36)] bg-[rgb(255_255_255/0.19)] text-[#ffffff] hover:bg-[rgb(255_255_255/0.3)]",
  );
}

/**
 * `Button`'s quiet variant darkens its label on hover; the label keeps the
 * cover's ink instead.
 */
function labelHoverInk(previewTone: "light" | "dark" | undefined) {
  return previewTone === "light"
    ? "hover:text-[#21252f]"
    : "hover:text-[#ffffff]";
}

/**
 * Keep the corner Use action and the card as sibling buttons, with separate
 * hit targets: clicking the card opens the preview, and the corner applies the
 * template directly.
 */
export function ComposerTemplateSuggestion({
  title,
  onUse,
  previewTone,
  children,
}: {
  readonly title: string;
  readonly previewTone?: "light" | "dark" | undefined;
  readonly onUse: () => void;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <div className="group/tile group/suggestion relative min-w-0">
      {children}
      <Button
        variant="quiet"
        size="sm"
        aria-label={t(
          ($) => {
            return $.chat.templates.useTemplate;
          },
          { title },
        )}
        className={cn(
          CORNER_CONTROL,
          cornerTone(previewTone),
          labelHoverInk(previewTone),
        )}
        onClick={onUse}
      >
        {t(($) => {
          return $.chat.templates.use;
        })}
      </Button>
    </div>
  );
}

/**
 * On the template page a card opens its preview, and its corner offers Use
 * instead.
 */
export function TemplateSuggestionCard({
  title,
  captionAction,
  ratio = "aspect-video",
  description,
  previewTitle,
  previewEvents,
  previewTone,
  children,
  onSelect,
  onPreview,
}: {
  readonly previewTone?: "light" | "dark";
  readonly title: string;
  readonly captionAction?: ReactNode;
  readonly previewTitle?: string;
  readonly previewEvents?: TemplatePreviewEvents | undefined;
  readonly description?: string;
  readonly ratio?: string;
  readonly children: ReactNode;
  readonly onSelect: () => void;
  readonly onPreview?: () => void;
}) {
  return (
    <ComposerTemplateSuggestion
      title={previewTitle ?? title}
      onUse={onSelect}
      previewTone={previewTone}
    >
      <TemplateCard
        title={title}
        caption={
          captionAction ? (
            <span className={cn(TEMPLATE_TILE_NAME, "mr-10")}>{title}</span>
          ) : undefined
        }
        label={title}
        description={description}
        ratio={ratio}
        opensDialog
        previewEvents={previewEvents}
        onSelect={onPreview ?? onSelect}
      >
        {children}
      </TemplateCard>
      {captionAction && (
        <div className="absolute right-1 bottom-1 w-10">{captionAction}</div>
      )}
    </ComposerTemplateSuggestion>
  );
}
