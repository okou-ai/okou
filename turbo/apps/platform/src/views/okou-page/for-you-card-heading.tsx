import { cn } from "@okouai/ui";
import type { ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import { focusSuggestionTitleOnRef$ } from "../../signals/okou-page/agent-suggestion-session.ts";
import { forYouIllustrations$ } from "../../signals/okou-page/for-you-artwork.ts";

export function ForYouCardHeading({
  id,
  title,
  description,
  source,
  active,
}: {
  readonly id: string;
  readonly title: string;
  readonly description?: string;
  readonly source: ReactNode;
  readonly active: boolean;
}) {
  const focusTitle = useSet(focusSuggestionTitleOnRef$);
  const illustration = useGet(forYouIllustrations$)[id];
  return (
    <header className="grid grid-cols-[minmax(0,1fr)_min(6rem,32cqi)] items-start gap-3 @min-[30rem]/suggestion:grid-cols-[minmax(0,1fr)_7.5rem] @min-[30rem]/suggestion:gap-6">
      <div className="min-w-0 self-center">
        {source && <div className="mb-2.5 flex min-w-0">{source}</div>}
        <h3
          id={`suggestion-title-${id}`}
          ref={active ? focusTitle : undefined}
          tabIndex={-1}
          className="text-lg font-semibold leading-7 text-foreground wrap-break-word focus:outline-none @min-[32rem]/for-you:text-xl @min-[32rem]/for-you:leading-8"
        >
          {title}
        </h3>
        {description && (
          <p className="mt-3 text-sm leading-6 text-pretty text-muted-foreground wrap-break-word">
            {description}
          </p>
        )}
      </div>
      {/* Reserve the same illustration space even while an image is loading. */}
      <div className="aspect-square w-full">
        {illustration && (
          <img
            data-slot="for-you-illustration"
            src={illustration.src}
            alt=""
            draggable={false}
            width={120}
            height={120}
            onLoad={(event) => {
              event.currentTarget.dataset.loaded = "";
            }}
            className={cn(
              "size-full select-none object-contain opacity-0 transition-opacity duration-200 ease-out data-loaded:opacity-100 motion-reduce:transition-none",
              illustration.insetClassName,
            )}
          />
        )}
      </div>
    </header>
  );
}
