import * as React from "react";

import { cn } from "../../lib/utils";
import { surfaceVariants } from "./card";

/**
 * The rule between two rows of one group, inset to the text column. `ListRow`
 * draws it; a row with its own markup inside a `ListGroup` takes the class. It
 * is two steps lighter than the outline of the surface around it.
 */
const listRowDividerClassName = "border-t border-t-divider first:border-t-0";

interface ListGroupHeadingProps {
  readonly title?: React.ReactNode;
  readonly description?: React.ReactNode;
  /** One control that acts on the whole group. */
  readonly action?: React.ReactNode;
  /** `2` on a page of its own, `3` under a heading such as a dialog's. */
  readonly level?: 2 | 3;
  /** See `ListRow`. */
  readonly marker?: React.ReactNode;
}

/** The heading of a group whose surface is a table or another component. */
function ListGroupHeading({
  title,
  description,
  action,
  level = 3,
  marker,
}: ListGroupHeadingProps) {
  const Heading = level === 2 ? "h2" : "h3";
  return (
    <div
      data-slot="list-group-heading"
      tabIndex={marker ? -1 : undefined}
      className={cn(
        "flex min-h-8 items-end justify-between gap-3",
        marker && "relative outline-none",
      )}
    >
      <div className="flex min-w-0 flex-col gap-0.5">
        <Heading className="text-base font-semibold text-foreground">
          {title}
        </Heading>
        {description !== undefined && (
          <p className="text-[13px] text-muted-foreground">{description}</p>
        )}
      </div>
      {action !== undefined && (
        <div className="flex shrink-0 items-center gap-2">{action}</div>
      )}
      {marker}
    </div>
  );
}

interface ListGroupProps
  extends
    Omit<React.ComponentPropsWithRef<"section">, "title">,
    Omit<ListGroupHeadingProps, "marker"> {
  /** A note about the group, under its surface. */
  readonly footer?: React.ReactNode;
  /** Names a group that shows no heading, or whose heading is not text. */
  readonly label?: string;
  /** See `ListRow`. This one covers the whole surface. */
  readonly marker?: React.ReactNode;
  readonly surfaceClassName?: string;
}

/**
 * A titled group of rows: a heading on the page, and one surface that holds
 * every `ListRow` under it. All groups share the surface and its 20px inset, so
 * the text column stays put from one group, and one page, to the next. The
 * surface is a size container named `list-group`.
 */
function ListGroup({
  title,
  description,
  action,
  level,
  footer,
  label,
  marker,
  surfaceClassName,
  className,
  children,
  ...props
}: ListGroupProps) {
  return (
    <section
      data-slot="list-group"
      {...props}
      aria-label={label ?? (typeof title === "string" ? title : undefined)}
      className={cn("flex min-w-0 flex-col gap-3", className)}
    >
      {(title !== undefined || action !== undefined) && (
        <ListGroupHeading
          title={title}
          description={description}
          action={action}
          level={level}
        />
      )}
      <div
        tabIndex={marker ? -1 : undefined}
        className={surfaceVariants({
          className: cn(
            "@container/list-group px-5",
            marker && "relative outline-none",
            surfaceClassName,
          ),
        })}
      >
        {children}
        {marker}
      </div>
      {footer !== undefined && (
        <div className="text-[13px] text-muted-foreground">{footer}</div>
      )}
    </section>
  );
}

interface ListRowProps extends Omit<
  React.ComponentPropsWithRef<"div">,
  "title"
> {
  readonly icon?: React.ComponentType<{ size?: number; className?: string }>;
  /** A logo or avatar where the icon would be. */
  readonly media?: React.ReactNode;
  readonly title: React.ReactNode;
  readonly titleId?: string;
  readonly description?: React.ReactNode;
  readonly descriptionId?: string;
  readonly status?: React.ReactNode;
  /** Moves a wide control under the text on a narrow frame. */
  readonly below?: boolean;
  /** Spans the row under both, for a picture or a list that belongs to it. */
  readonly extra?: React.ReactNode;
  /**
   * A layer that marks this row, such as the tint that shows where a search
   * landed. The row holds its position and can take focus from a command.
   */
  readonly marker?: React.ReactNode;
}

/**
 * One row of a `ListGroup`: what it is on the left, its control on the right.
 * Controls are 32px tall (`size="sm"`), and a switch is `compact`. Only a row
 * that stands for a thing, such as a device or an account, carries an icon.
 */
function ListRow({
  icon: Icon,
  media,
  title,
  titleId,
  description,
  descriptionId,
  status,
  below = false,
  extra,
  marker,
  className,
  children,
  ...props
}: ListRowProps) {
  const leading =
    media ??
    (Icon && (
      <span className="flex size-5 shrink-0 items-center justify-center text-muted-foreground">
        <Icon size={18} />
      </span>
    ));
  return (
    <div
      data-slot="list-row"
      tabIndex={marker ? -1 : undefined}
      {...props}
      className={cn(
        listRowDividerClassName,
        "py-3.5",
        marker && "relative outline-none",
        className,
      )}
    >
      {marker}
      <div
        className={cn(
          "flex min-h-8 min-w-0 gap-x-6 gap-y-2.5",
          below
            ? "flex-col @md/list-group:flex-row @md/list-group:items-center"
            : "items-center",
        )}
      >
        <div className="flex min-w-0 flex-1 items-center gap-3">
          {leading}
          <div className="flex min-w-0 flex-1 flex-col gap-0.5">
            <div id={titleId} className="text-sm font-medium text-foreground">
              {title}
            </div>
            {description !== undefined && (
              <div
                id={descriptionId}
                className="max-w-2xl text-pretty text-[13px] text-muted-foreground"
              >
                {description}
              </div>
            )}
            {status}
          </div>
        </div>
        {children !== undefined && (
          <div
            className={cn(
              "flex shrink-0 items-center gap-2",
              below &&
                "max-w-full @max-md/list-group:flex-wrap @max-md/list-group:shrink",
              below && leading !== undefined && "@max-md/list-group:pl-8",
            )}
          >
            {children}
          </div>
        )}
      </div>
      {extra}
    </div>
  );
}

export { ListGroup, ListGroupHeading, ListRow, listRowDividerClassName };
export type { ListGroupHeadingProps, ListGroupProps, ListRowProps };
