import { pageSignal$ } from "../../signals/page-signal.ts";
import { useGet, useSet } from "ccstate-react";
import { Folder } from "lucide-react";
import { locateProject$ } from "../../signals/projects/project-navigation.ts";
import { shouldHandleLinkClick } from "../router/link-click.ts";
import { STRUCTURED_INLINE_REFERENCE_CONTAINER_CLASS } from "../components/chat-thread-link-chip.tsx";
import { Link } from "../router/link.tsx";
export function ProjectReference({
  part,
  className,
}: {
  part: { readonly projectId: string; readonly nameSnapshot: string };
  className?: string;
}) {
  const pageSignal = useGet(pageSignal$);
  const locate = useSet(locateProject$);
  return (
    // The same chip anatomy as a chat reference: a type icon and one line
    // that truncates inside the chip's cap instead of wrapping out of it.
    <span className={STRUCTURED_INLINE_REFERENCE_CONTAINER_CLASS}>
      <Link
        pathname="/projects/:projectId"
        options={{
          pathParams: { projectId: part.projectId },
        }}
        onClick={(event) => {
          if (shouldHandleLinkClick(event)) {
            // The mention locates the Project without leaving the conversation.
            event.preventDefault();
            locate(part.projectId, pageSignal);
          }
        }}
        title={part.nameSnapshot}
        className={className}
      >
        <Folder
          size={13}
          className="shrink-0 text-selected-foreground"
          aria-hidden="true"
        />
        <span className="min-w-0 truncate">{part.nameSnapshot}</span>
      </Link>
    </span>
  );
}
