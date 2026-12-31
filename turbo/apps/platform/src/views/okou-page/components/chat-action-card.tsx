import {
  Button,
  cn,
  Popover,
  PopoverContent,
  PopoverTrigger,
} from "@okouai/ui";
import { AlertCircle, Info } from "lucide-react";
import type { ComponentProps, ReactNode } from "react";
import { useTranslation } from "react-i18next";

import { ChatCard } from "./chat-card.tsx";

/**
 * A 40px header row, plus a 36px action row and its gap when they stack, with
 * 16px on every side and the card's own 2px of border.
 */
export const CHAT_ACTION_CARD_HEIGHT_CLASS = "h-[122px] @[640px]:h-[74px]";

/**
 * The frame every transcript card that asks for an answer shares. Its size
 * never depends on the state inside it, so a request that loads, fails or gets
 * answered leaves the transcript where it was.
 */
export function ChatActionCard({
  className,
  ...props
}: ComponentProps<typeof ChatCard>) {
  return (
    <ChatCard
      {...props}
      className={cn("w-full min-w-0", CHAT_ACTION_CARD_HEIGHT_CLASS, className)}
    />
  );
}

export function ChatActionCardIcon({
  children,
}: {
  readonly children: ReactNode;
}) {
  return (
    <span className="flex size-10 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-muted/40">
      {children}
    </span>
  );
}

// With no answer below it, a stacked line can use that room before it is cut.
const ALONE_CLASS = "line-clamp-3 @[640px]:line-clamp-1";

/**
 * The info mark that ends a line, and what it opens. Only the mark reacts, so a
 * pointer crossing the text on its way to the answer opens nothing. The button
 * is 24px in a 20px line, and touch gets 44px without moving anything.
 */
export function ChatActionCardDetails({
  children,
}: {
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <Popover>
      <PopoverTrigger
        openOnHover
        delay={240}
        closeDelay={180}
        render={
          <Button
            variant="quiet"
            size="icon-2xs"
            highlightWhenOpen
            aria-label={t(($) => {
              return $.authorization.permissionBatch.details;
            })}
            className="-my-0.5 shrink-0 [&_svg]:size-3.5 pointer-coarse:before:-inset-x-2.5"
          />
        }
      >
        <Info aria-hidden />
      </PopoverTrigger>
      <PopoverContent
        align="start"
        className="max-h-(--available-height) w-80 max-w-(--available-width) space-y-2 overflow-y-auto p-3 text-sm wrap-anywhere mac-window:select-text"
      >
        {children}
      </PopoverContent>
    </Popover>
  );
}

function ChatActionCardLine({
  alone,
  details,
  error,
  children,
}: {
  readonly alone: boolean;
  readonly details?: ReactNode;
  readonly error: boolean;
  readonly children: ReactNode;
}) {
  return (
    <div
      className={cn(
        "flex min-w-0 items-start text-sm leading-5",
        details ? "gap-0.5" : "gap-1.5",
        error ? "text-destructive" : "text-muted-foreground",
      )}
    >
      {error && (
        <AlertCircle
          className={cn("mt-[3px] size-3.5 shrink-0", details && "mr-1")}
          aria-hidden
        />
      )}
      <span
        data-chat-summary=""
        role={error ? "alert" : undefined}
        className={cn("min-w-0", alone && !details ? ALONE_CLASS : "truncate")}
        title={typeof children === "string" ? children : undefined}
      >
        {children}
      </span>
      {details && <ChatActionCardDetails>{details}</ChatActionCardDetails>}
    </div>
  );
}

/** Joins the facts of a second line, leaving out the ones a request lacks. */
export function ChatActionCardFacts({
  facts,
}: {
  readonly facts: readonly ReactNode[];
}) {
  return facts.filter(Boolean).reduce((line, fact) => {
    return (
      <>
        {line}
        {line && " · "}
        <bdi>{fact}</bdi>
      </>
    );
  }, null);
}

/**
 * One line that says what is being asked, one that says for what, and the
 * answer. Anything longer belongs in `details`, behind the second line's mark.
 * A failure takes that line's place, so an error on a card that can still be
 * answered must leave the request readable, there or in `details`.
 */
export function ChatActionCardBody({
  icon,
  title,
  description,
  details,
  error,
  className,
  children,
  ...props
}: Omit<ComponentProps<"div">, "title"> & {
  /** Drawn at 22px inside the shared tile. */
  readonly icon: ReactNode;
  readonly title: ReactNode;
  readonly description?: ReactNode;
  readonly details?: ReactNode;
  readonly error?: ReactNode;
  /** The answer, or what became of it. */
  readonly children?: ReactNode;
}) {
  return (
    <div
      {...props}
      className={cn(
        "flex h-full w-full min-w-0 flex-col justify-between gap-3 p-4 text-left @[640px]:flex-row @[640px]:items-center",
        className,
      )}
    >
      <div className="flex min-w-0 items-start gap-3 @[640px]:flex-1">
        <ChatActionCardIcon>{icon}</ChatActionCardIcon>
        <div className="min-w-0 flex-1 mac-window:select-text">
          <div
            data-chat-summary=""
            className="truncate text-[0.9375rem] font-medium leading-5 text-foreground"
            title={typeof title === "string" ? title : undefined}
          >
            {title}
          </div>
          <ChatActionCardLine
            alone={!children}
            details={details}
            error={Boolean(error)}
          >
            {error || description}
          </ChatActionCardLine>
        </div>
      </div>
      {children && (
        <div className="flex min-h-9 min-w-0 shrink-0 items-center justify-end gap-2 @[640px]:max-w-3/5">
          {children}
        </div>
      )}
    </div>
  );
}
