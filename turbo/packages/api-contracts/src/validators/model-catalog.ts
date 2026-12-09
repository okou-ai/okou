/** The Pi route classes `/api/model-catalog` reports; only Auto has one. */
export const PI_ROUTE_CLASSES = ["gpt-codex"] as const;

export type PiRouteClass = (typeof PI_ROUTE_CLASSES)[number];

export function isPiRouteClass(value: unknown): value is PiRouteClass {
  return PI_ROUTE_CLASSES.some((routeClass) => {
    return routeClass === value;
  });
}
