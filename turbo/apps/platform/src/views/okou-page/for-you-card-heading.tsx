import type { ReactNode } from "react";
import { useSet } from "ccstate-react";
import { focusSuggestionTitleOnRef$ } from "../../signals/okou-page/agent-suggestion-session.ts";

/** The card's heading takes the full width, so the title starts at the top. */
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
  return (
    <header className="min-w-0">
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
    </header>
  );
}
