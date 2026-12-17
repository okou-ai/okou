import type { ReactNode } from "react";
import { Eye } from "lucide-react";
import { cn, IconButton } from "@okouai/ui";
import { useTranslation } from "react-i18next";

/** Keep preview and selection as sibling buttons, with separate hit targets. */
export function ComposerTemplateSuggestion({
  title,
  onPreview,
  previewTone,
  children,
}: {
  readonly title: string;
  readonly previewTone?: "light" | "dark" | undefined;
  readonly onPreview?: () => void;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <div className="group/tile group/suggestion relative min-w-0">
      {children}
      {onPreview ? (
        <IconButton
          aria-label={t(
            ($) => {
              return $.chat.templates.previewTemplate;
            },
            { title },
          )}
          aria-haspopup="dialog"
          showTooltip
          className={cn(
            "absolute top-2 right-2 z-20 [@media(hover:hover)]:opacity-0 [@media(hover:hover)]:group-hover/suggestion:opacity-100 [@media(hover:hover)]:group-has-[:focus-visible]/suggestion:opacity-100",
            !previewTone &&
              "bg-[rgb(0_0_0/0.45)] text-[#ffffff] hover:bg-[rgb(0_0_0/0.6)]",
            previewTone && "border backdrop-blur-sm",
            previewTone === "light" &&
              "border-[rgb(40_48_82/0.25)] bg-[rgb(255_255_255/0.63)] text-[#21252f] hover:bg-[rgb(255_255_255/0.85)]",
            previewTone === "dark" &&
              "border-[rgb(255_255_255/0.36)] bg-[rgb(255_255_255/0.19)] text-[#ffffff] hover:bg-[rgb(255_255_255/0.3)]",
          )}
          onClick={onPreview}
        >
          <Eye size={18} aria-hidden />
        </IconButton>
      ) : null}
    </div>
  );
}
