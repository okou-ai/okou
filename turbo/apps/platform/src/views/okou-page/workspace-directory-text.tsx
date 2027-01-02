import type { ReactNode } from "react";
import { HoverScrollTitle } from "./hover-scroll-title.tsx";

// The part of a file name that tells two versions apart: "-v3.xlsx".
const FILE_NAME_END = /(?:[-_ ][^-_ .]{1,6})?\.[a-z0-9]{2,5}$/iu;
const MIN_FILE_NAME_START = 6;

function splitFileName(title: string): readonly [string, string] {
  const end = FILE_NAME_END.exec(title);
  return end && end.index >= MIN_FILE_NAME_START
    ? [title.slice(0, end.index), end[0]]
    : [title, ""];
}

// The scrolling title is its own size container and so has no width to offer.
// A hidden copy gives the column the text's width, which makes the start hug
// its end until space runs out.
function ShrinkingStart({ text }: { readonly text: string }) {
  return (
    <span className="grid min-w-0">
      <span
        aria-hidden
        data-text={text}
        className="col-start-1 row-start-1 h-0 overflow-hidden whitespace-nowrap before:content-[attr(data-text)]"
      />
      <HoverScrollTitle title={text} className="col-start-1 row-start-1" />
    </span>
  );
}

export function DirectoryTitle({
  title,
  file = false,
}: {
  readonly title: string;
  readonly file?: boolean;
}) {
  const [start, end] = file ? splitFileName(title) : [title, ""];
  if (!end) {
    return <HoverScrollTitle title={title} />;
  }
  return (
    <span className="grid min-w-0 flex-1 grid-cols-[minmax(0,max-content)_auto]">
      <ShrinkingStart text={start} />
      <span className="whitespace-nowrap">{end}</span>
    </span>
  );
}

/** An email keeps its domain, which is what tells two accounts apart. */
export function accountText(label: string): ReactNode {
  const at = label.lastIndexOf("@");
  if (at <= 0) {
    return label;
  }
  return (
    <span className="grid grid-cols-[minmax(0,max-content)_min-content] whitespace-nowrap [&_[data-title-reveal]]:[--okou-nav-title-fade:14px]">
      <ShrinkingStart text={label.slice(0, at)} />
      <span className="max-w-[72cqi] truncate">{label.slice(at)}</span>
    </span>
  );
}
