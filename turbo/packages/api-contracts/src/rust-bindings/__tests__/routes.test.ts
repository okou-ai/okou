import { normalizeRouteBindings, renderRustRoutes } from "../generate";
import { type RustRouteBinding, rustRouteBindings } from "../routes";

const expectedBindings = [
  {
    method: "POST",
    path: "/api/runners/runs/:runId/remote-audit",
    rustModulePath: ["runners", "runs", "by_run_id", "remote_audit"],
    rustConstName: "RECORD",
  },
  {
    method: "PUT",
    path: "/api/runners/runs/:runId/startup",
    rustModulePath: ["runners", "runs", "by_run_id", "startup"],
    rustConstName: "SET_STARTUP",
  },
  {
    method: "POST",
    path: "/api/runners/runs/:runId/browser/use",
    rustModulePath: ["runners", "runs", "by_run_id", "browser", "use_browser"],
    rustConstName: "USE",
  },
  {
    method: "POST",
    path: "/api/runners/runs/:runId/browser/create",
    rustModulePath: ["runners", "runs", "by_run_id", "browser", "create"],
    rustConstName: "CREATE",
  },
  {
    method: "POST",
    path: "/api/runners/runs/:runId/browser/restart",
    rustModulePath: ["runners", "runs", "by_run_id", "browser", "restart"],
    rustConstName: "RESTART",
  },
  ...(["resolve", "check"] as const).map((action) => {
    return {
      method: "POST",
      path: `/api/runners/runs/:runId/vnc/${action}`,
      rustModulePath: ["runners", "runs", "by_run_id", "vnc", action],
      rustConstName: action.toUpperCase(),
    };
  }),
  {
    method: "POST",
    path: "/api/runners/runs/:runId/vnc/observations",
    rustModulePath: ["runners", "runs", "by_run_id", "vnc", "observations"],
    rustConstName: "OBSERVE",
  },
  {
    method: "GET",
    path: "/api/runners/runs/:runId/cancellation",
    rustModulePath: ["runners", "runs", "by_run_id", "cancellation"],
    rustConstName: "GET",
  },
  {
    method: "POST",
    path: "/api/runners/runs/:runId/ssh/observations",
    rustModulePath: ["runners", "runs", "by_run_id", "ssh", "observations"],
    rustConstName: "OBSERVE",
  },
  {
    method: "POST",
    path: "/api/runners/runs/:runId/ssh/resolve",
    rustModulePath: ["runners", "runs", "by_run_id", "ssh", "resolve"],
    rustConstName: "RESOLVE",
  },
  {
    method: "POST",
    path: "/api/runners/runs/:runId/ssh/pin",
    rustModulePath: ["runners", "runs", "by_run_id", "ssh", "pin"],
    rustConstName: "PIN",
  },
  {
    method: "POST",
    path: "/api/runners/runs/:runId/ssh/check",
    rustModulePath: ["runners", "runs", "by_run_id", "ssh", "check"],
    rustConstName: "CHECK",
  },
  {
    method: "GET",
    path: "/api/runners/runs/:runId/steerable-inputs/next",
    rustModulePath: [
      "runners",
      "runs",
      "by_run_id",
      "steerable_inputs",
      "next",
    ],
    rustConstName: "NEXT",
  },
  {
    method: "POST",
    path: "/api/runners/runs/:runId/steerable-inputs/:eventId/steered",
    rustModulePath: [
      "runners",
      "runs",
      "by_run_id",
      "steerable_inputs",
      "by_event_id",
      "steered",
    ],
    rustConstName: "STEERED",
  },
  {
    method: "POST",
    path: "/api/runners/runs/:runId/connector-runtime/sync",
    rustModulePath: [
      "runners",
      "runs",
      "by_run_id",
      "connector_runtime",
      "sync",
    ],
    rustConstName: "SYNC",
  },
  {
    method: "GET",
    path: "/api/runners/builtin-firewalls",
    rustModulePath: ["runners", "builtin_firewalls"],
    rustConstName: "GET",
  },
  {
    method: "POST",
    path: "/api/runners/heartbeat",
    rustModulePath: ["runners", "heartbeat"],
    rustConstName: "HEARTBEAT",
  },
  {
    method: "POST",
    path: "/api/runners/realtime/token",
    rustModulePath: ["runners", "realtime", "token"],
    rustConstName: "CREATE",
  },
  {
    method: "POST",
    path: "/api/webhooks/run/events",
    rustModulePath: ["webhooks", "run", "events"],
    rustConstName: "SEND",
  },
  {
    method: "POST",
    path: "/api/webhooks/run/session-output",
    rustModulePath: ["webhooks", "run", "session_output"],
    rustConstName: "SEND",
  },
  {
    method: "POST",
    path: "/api/webhooks/run/complete",
    rustModulePath: ["webhooks", "run", "complete"],
    rustConstName: "COMPLETE",
  },
  {
    method: "POST",
    path: "/api/webhooks/run/heartbeat",
    rustModulePath: ["webhooks", "run", "heartbeat"],
    rustConstName: "SEND",
  },
  {
    method: "POST",
    path: "/api/webhooks/run/telemetry",
    rustModulePath: ["webhooks", "run", "telemetry"],
    rustConstName: "SEND",
  },
  {
    method: "POST",
    path: "/api/webhooks/run/storages/prepare",
    rustModulePath: ["webhooks", "run", "storages", "prepare"],
    rustConstName: "PREPARE",
  },
  {
    method: "POST",
    path: "/api/webhooks/run/storages/commit",
    rustModulePath: ["webhooks", "run", "storages", "commit"],
    rustConstName: "COMMIT",
  },
  {
    method: "GET",
    path: "/api/webhooks/run/storages/memory-archive",
    rustModulePath: ["webhooks", "run", "storages", "memory_archive"],
    rustConstName: "READ",
  },
  {
    method: "POST",
    path: "/api/integrations/:type/heartbeat",
    rustModulePath: ["integrations", "by_type", "heartbeat"],
    rustConstName: "SEND",
  },
] as const;

function validBinding(
  overrides: Partial<RustRouteBinding> = {},
): RustRouteBinding {
  return {
    route: {
      method: "POST",
      path: "/api/webhooks/run/events",
      summary: "Send an example route",
    },
    rustModulePath: ["webhooks", "run", "events"],
    rustConstName: "SEND",
    ...overrides,
  };
}

describe("Rust route bindings", () => {
  it("contains exactly the supported Rust route set", () => {
    const actualBindings = rustRouteBindings.map((binding) => {
      return {
        method: binding.route.method,
        path: binding.route.path,
        rustModulePath: [...binding.rustModulePath],
        rustConstName: binding.rustConstName,
      };
    });

    expect(actualBindings).toEqual(expectedBindings);
  });

  it("normalizes the supported registry into unique Rust routes", () => {
    const normalized = normalizeRouteBindings(rustRouteBindings);
    const rustNames = normalized.map((binding) => {
      return [...binding.rustModulePath, binding.rustConstName].join("::");
    });

    expect(normalized).toHaveLength(expectedBindings.length);
    expect(new Set(rustNames).size).toBe(rustNames.length);
  });

  it("renders deterministic Rust route constants", () => {
    const firstRender = renderRustRoutes(rustRouteBindings);
    const secondRender = renderRustRoutes(rustRouteBindings);

    expect(secondRender).toBe(firstRender);
    for (const binding of expectedBindings) {
      expect(firstRender).toContain(
        binding.method === "GET" ? "crate::Method::Get" : "crate::Method::Post",
      );
      expect(firstRender).toContain(`"${binding.path}"`);
    }
  });

  it("renders typed params for routes with path params", () => {
    const rendered = renderRustRoutes(rustRouteBindings);

    expect(rendered).toContain(
      "pub const GET: crate::RouteTemplate = crate::RouteTemplate {",
    );
    expect(rendered).toContain("pub struct Params<'a> {");
    expect(rendered).toContain("pub run_id: &'a str,");
    expect(rendered).toContain("pub fn route(params: Params<'_>)");
    expect(rendered).toContain("crate::ResolvedRoute::new(GET.method");
    expect(rendered).toContain(
      "crate::route::encode_path_segment(params.run_id)",
    );
  });

  it("renders Rust docs for route modules, constants, params, and helpers", () => {
    const rendered = renderRustRoutes(rustRouteBindings);

    expect(rendered).toContain(
      "//! Generated Rust route bindings for selected `@okouai/api-contracts` routes.",
    );
    expect(rendered).toContain(
      "/// Generated route bindings under `runners::runs::by_run_id::cancellation`.",
    );
    expect(rendered).toContain(
      "/// Read the stop intent or confirmed absence of an executing Run.",
    );
    expect(rendered).toContain(
      "/// Route contract: `GET /api/runners/runs/:runId/cancellation`.",
    );
    expect(rendered).toContain(
      "/// Path parameters for `GET /api/runners/runs/:runId/cancellation`.",
    );
    expect(rendered).toContain("/// Value for the `:runId` path parameter.");
    expect(rendered).toContain(
      "/// Build the concrete path for `GET /api/runners/runs/:runId/cancellation`.",
    );
    expect(rendered).toContain(
      "/// Percent-encodes each path parameter as a URL path segment.",
    );
    expect(rendered).toContain(
      "/// Build a resolved route for `GET /api/runners/runs/:runId/cancellation`.",
    );
  });

  it("renders Rust-safe field names for keyword path params", () => {
    const rendered = renderRustRoutes([
      validBinding({
        route: {
          method: "POST",
          path: "/api/items/:async/:await/:dyn/:gen/:try/:union/:type",
          summary: "Fetch an item by keyword parameters",
        },
        rustModulePath: ["items", "by_keyword"],
        rustConstName: "FETCH",
      }),
    ]);

    expect(rendered).toContain("pub async_: &'a str,");
    expect(rendered).toContain("pub await_: &'a str,");
    expect(rendered).toContain("pub dyn_: &'a str,");
    expect(rendered).toContain("pub gen_: &'a str,");
    expect(rendered).toContain("pub try_: &'a str,");
    expect(rendered).toContain("pub union_: &'a str,");
    expect(rendered).toContain("pub type_: &'a str,");
    expect(rendered).toContain("params.async_");
    expect(rendered).toContain("params.gen_");
    expect(rendered).toContain("params.type_");
  });

  it("renders typed params for routes with multiple path params", () => {
    const rendered = renderRustRoutes([
      validBinding({
        route: {
          method: "POST",
          path: "/api/orgs/:orgId/items/:itemId",
          summary: "Fetch an organization item",
        },
        rustModulePath: ["orgs", "items"],
        rustConstName: "FETCH",
      }),
    ]);

    expect(rendered).toContain('"/api/orgs/{}/items/{}",');
    expect(rendered).toContain("pub org_id: &'a str,");
    expect(rendered).toContain("pub item_id: &'a str,");
    expect(rendered).toContain("encode_path_segment(params.org_id)");
    expect(rendered).toContain("encode_path_segment(params.item_id)");
  });

  it("renders both steered-input path parameters", () => {
    const rendered = renderRustRoutes(rustRouteBindings);

    expect(rendered).toContain("pub run_id: &'a str,");
    expect(rendered).toContain("pub event_id: &'a str,");
    expect(rendered).toContain(
      "crate::route::encode_path_segment(params.event_id)",
    );
  });

  it("escapes Rust format braces in static route segments with path params", () => {
    const rendered = renderRustRoutes([
      validBinding({
        route: {
          method: "POST",
          path: "/api/{version}/items/:id",
          summary: "Fetch an item for a literal version route",
        },
        rustModulePath: ["items", "by_id"],
        rustConstName: "FETCH",
      }),
    ]);

    expect(rendered).toContain('"/api/{{version}}/items/{}",');
  });

  it("fails clearly when a registry entry is malformed", () => {
    const malformedBindings = [
      validBinding({
        route: {
          method: "TRACE",
          path: "/api/webhooks/run/events",
          summary: "Send an example route",
        },
      }),
    ];

    expect(() => {
      normalizeRouteBindings(malformedBindings);
    }).toThrow("unsupported HTTP method");
  });

  it("fails clearly when a route path is invalid", () => {
    const malformedBindings = [
      validBinding({
        route: {
          method: "POST",
          path: "api/webhooks/run/events",
          summary: "Send an example route",
        },
      }),
    ];

    expect(() => {
      normalizeRouteBindings(malformedBindings);
    }).toThrow("route path must start with '/'");
  });

  it("fails clearly when route path param syntax is unsupported", () => {
    const malformedBindings = [
      validBinding({
        route: {
          method: "POST",
          path: "/api/runners/jobs/prefix-:id",
          summary: "Send an example route",
        },
      }),
    ];

    expect(() => {
      normalizeRouteBindings(malformedBindings);
    }).toThrow("unsupported route param segment");
  });

  it("fails clearly when a route path param name is invalid", () => {
    const malformedBindings = [
      validBinding({
        route: {
          method: "POST",
          path: "/api/runners/jobs/:1id",
          summary: "Send an example route",
        },
      }),
    ];

    expect(() => {
      normalizeRouteBindings(malformedBindings);
    }).toThrow("invalid route param name");
  });

  it("fails clearly when route path params are duplicated", () => {
    const malformedBindings = [
      validBinding({
        route: {
          method: "POST",
          path: "/api/runners/jobs/:id/:id",
          summary: "Send an example route",
        },
      }),
    ];

    expect(() => {
      normalizeRouteBindings(malformedBindings);
    }).toThrow("duplicate route param");
  });

  it("fails clearly when path params collide as Rust field names", () => {
    const malformedBindings = [
      validBinding({
        route: {
          method: "POST",
          path: "/api/:fooBar/:foo_bar",
          summary: "Send an example route",
        },
      }),
    ];

    expect(() => {
      normalizeRouteBindings(malformedBindings);
    }).toThrow("duplicate Rust route param");
  });

  it("fails clearly when a Rust module segment is invalid", () => {
    const malformedBindings = [
      validBinding({
        rustModulePath: ["webhooks", "agent-events"],
      }),
    ];

    expect(() => {
      normalizeRouteBindings(malformedBindings);
    }).toThrow("invalid Rust module segment");
  });

  it("fails clearly when a Rust const name is invalid", () => {
    const malformedBindings = [
      validBinding({
        rustConstName: "send",
      }),
    ];

    expect(() => {
      normalizeRouteBindings(malformedBindings);
    }).toThrow("invalid Rust const name");
  });

  it("fails clearly when Rust route names are duplicated", () => {
    const malformedBindings = [
      validBinding(),
      validBinding({
        route: {
          method: "POST",
          path: "/api/webhooks/run/heartbeat",
          summary: "Send an example route",
        },
      }),
    ];

    expect(() => {
      normalizeRouteBindings(malformedBindings);
    }).toThrow("duplicate Rust route binding");
  });

  it("fails clearly when method and path route pairs are duplicated", () => {
    const malformedBindings = [
      validBinding(),
      validBinding({
        rustModulePath: ["webhooks", "run", "heartbeat"],
      }),
    ];

    expect(() => {
      normalizeRouteBindings(malformedBindings);
    }).toThrow("duplicate route binding");
  });

  it("fails clearly when a route summary is invalid", () => {
    for (const route of [
      {
        method: "POST",
        path: "/api/webhooks/run/events",
      },
      {
        method: "POST",
        path: "/api/webhooks/run/events",
        summary: "",
      },
    ]) {
      expect(() => {
        normalizeRouteBindings([validBinding({ route })]);
      }).toThrow("missing route summary");
    }
  });

  it("fails clearly when a route summary spans multiple lines", () => {
    expect(() => {
      normalizeRouteBindings([
        validBinding({
          route: {
            method: "POST",
            path: "/api/webhooks/run/events",
            summary: "Send an example route\nwith extra detail",
          },
        }),
      ]);
    }).toThrow("multiline route summary");
  });
});
