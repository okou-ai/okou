import type { Hono } from "hono";

import {
  createAppWithRoutes,
  type CreateAppWithRoutesOptions,
} from "./app-factory-core";

export function createApp(options: CreateAppWithRoutesOptions): Hono {
  return createAppWithRoutes(options);
}
