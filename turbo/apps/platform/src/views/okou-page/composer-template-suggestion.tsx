import { TemplateCard, type TemplatePreviewEvents } from "./template-card.tsx";
import { TEMPLATE_TILE_NAME } from "./template-tile.ts";
import type { ReactNode } from "react";
import { Eye } from "lucide-react";
import { Button, cn, DeferredIconButton } from "@okouai/ui";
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
 * Keep the corner control and the card as sibling buttons, with separate hit
 * targets. On a shelf the card selects and the corner previews; where the card
 * itself opens the preview, the corner is the Use action instead.
 */
export function ComposerTemplateSuggestion({
  title,
  onPreview,
  onUse,
  previewTone,
  children,
}: {
  readonly title: string;
  readonly previewTone?: "light" | "dark" | undefined;
  readonly onPreview?: () => void;
  readonly onUse?: () => void;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <div className="group/tile group/suggestion relative min-w-0">
      {children}
      {onUse ? (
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
      ) : onPreview ? (
        <DeferredIconButton
          aria-label={t(
            ($) => {
              return $.chat.templates.previewTemplate;
            },
            { title },
          )}
          aria-haspopup="dialog"
          className={cn(CORNER_CONTROL, cornerTone(previewTone))}
          onClick={onPreview}
        >
          <Eye size={18} aria-hidden />
        </DeferredIconButton>
      ) : null}
    </div>
  );
}

/**
 * On the shelf a card selects its template and its corner previews it. On the
 * template page a card opens its preview, and its corner offers Use instead.
 */
export function TemplateSuggestionCard({
  title,
  captionAction,
  ratio = "aspect-video",
  label,
  description,
  previewTitle,
  previewEvents,
  previewTone,
  children,
  onSelect,
  onPreview,
  page,
}: {
  readonly previewTone?: "light" | "dark";
  readonly title: string;
  readonly captionAction?: ReactNode;
  readonly label?: string;
  readonly previewTitle?: string;
  readonly previewEvents?: TemplatePreviewEvents | undefined;
  readonly description?: string;
  readonly ratio?: string;
  readonly children: ReactNode;
  readonly onSelect: () => void;
  readonly onPreview?: () => void;
  readonly page: boolean;
}) {
  return (
    <ComposerTemplateSuggestion
      title={previewTitle ?? title}
      onPreview={page ? undefined : onPreview}
      onUse={page ? onSelect : undefined}
      previewTone={previewTone}
    >
      <TemplateCard
        title={title}
        caption={
          captionAction ? (
            <span className={cn(TEMPLATE_TILE_NAME, "mr-10")}>{title}</span>
          ) : undefined
        }
        label={page ? title : (label ?? title)}
        description={description}
        ratio={ratio}
        opensDialog={page}
        previewEvents={previewEvents}
        onSelect={page && onPreview ? onPreview : onSelect}
      >
        {children}
      </TemplateCard>
      {captionAction && (
        <div className="absolute right-1 bottom-1 w-10">{captionAction}</div>
      )}
    </ComposerTemplateSuggestion>
  );
}
