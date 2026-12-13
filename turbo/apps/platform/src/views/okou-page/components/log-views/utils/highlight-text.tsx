import type { ReactNode } from "react";

/** Highlight matches inside a visible tool parameter or result. */
export function highlightText(text: string, searchTerm: string): ReactNode {
  if (!searchTerm.trim() || !text) {
    return text;
  }

  const lowered = text.toLowerCase();
  const target = searchTerm.toLowerCase();
  const elements: ReactNode[] = [];
  let cursor = 0;
  let idx = lowered.indexOf(target, cursor);

  while (idx !== -1) {
    if (idx > cursor) {
      elements.push(text.slice(cursor, idx));
    }

    const part = text.slice(idx, idx + target.length);
    elements.push(
      <mark key={idx} className="bg-orange-100 text-orange-800 rounded px-0.5">
        {part}
      </mark>,
    );

    cursor = idx + target.length;
    idx = lowered.indexOf(target, cursor);
  }

  if (cursor < text.length) {
    elements.push(text.slice(cursor));
  }

  return <>{elements}</>;
}
