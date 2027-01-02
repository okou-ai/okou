import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { X } from "lucide-react";
import {
  InlineReferenceContent,
  inlineReferenceVariants,
  cn,
} from "@okouai/ui";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import type { SocialImageChip } from "../../signals/okou-page/composer-social-image.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";

function SocialImageReference({
  chip,
  composer,
}: {
  readonly chip: SocialImageChip;
  readonly composer: ComposerSignals;
}) {
  const { t } = useTranslation();
  const { design, url } = chip.selection;
  const remove = useSet(composer.taskChips.removeSocialImage$);
  const viewSignal = useViewSignal();
  return (
    <InlineReferenceContent host={chip.host}>
      <span
        className={cn(
          inlineReferenceVariants({ padding: "none" }),
          "max-w-full gap-1 pl-1 select-none",
        )}
      >
        <img
          alt=""
          src={r2ImageTransformUrl(url, { width: 96 })}
          className="size-4 shrink-0 rounded-[3px] object-cover"
        />
        <span className="min-w-0 truncate">{design.title}</span>
        <button
          type="button"
          aria-label={t(
            ($) => {
              return $.chat.templates.removeTemplate;
            },
            { title: design.title },
          )}
          className="flex h-full w-[22px] shrink-0 items-center justify-center rounded-r-md text-muted-foreground transition-colors hover:bg-state-hover hover:text-foreground focus-visible:bg-state-hover"
          onClick={() => {
            detach(remove(chip, viewSignal), Reason.DomCallback);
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
    return (
      <SocialImageReference key={chip.key} composer={composer} chip={chip} />
    );
  });
}
