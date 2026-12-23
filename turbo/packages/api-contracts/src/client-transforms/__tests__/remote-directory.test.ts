import { join } from "node:path";
import { expect, it } from "vitest";
import { fromJSONSchema, type core } from "zod";
import { readRuntimeApiSchemaDocument } from "../../runtime-api-schema/schema";
import { desktopResponseTransforms } from "../desktop";
import { iosResponseTransforms } from "../ios";
import { selectClientResponseTransforms } from "../select";

// Exact directory 200 responses from runtime-api-schema-prod/current.json
// generated 2026-12-23T12:08:34Z, before #58861.
const production = await readRuntimeApiSchemaDocument(
  join(import.meta.dirname, "fixtures/remote-directory-production.json.gz"),
);

it.each([
  {
    client: "iOS",
    version: "0.105.0",
    owner: "ios",
    transforms: iosResponseTransforms,
  },
  {
    client: "Desktop",
    version: "1.49.0",
    owner: "desktop",
    transforms: desktopResponseTransforms,
  },
])(
  "preserves mixed hosts for installed $client readers",
  ({ client, version, owner, transforms }) => {
    const route = production.routes.find((entry) => {
      return entry.owner === owner;
    });
    const response = route?.responses["200"];
    if (!route || response?.kind !== "json-schema") {
      throw new Error("Missing production directory schema");
    }
    const previous = fromJSONSchema(
      response.schema as core.JSONSchema.JSONSchema,
    );
    const devices = ["desktop", "standalone", "android"].map((kind, index) => {
      const id = `11111111-1111-4111-8111-11111111111${index}`;
      return {
        id,
        displayName: `Device ${index}`,
        accessAllowed: false,
        accessExpiresAt: null,
        services: [{ service: "fs", action: "deny", expiresAt: null }],
        connections: [
          { id, displayName: `Host ${index}`, lastSeenAt: null, kind },
        ],
      };
    });
    expect(previous.safeParse({ devices }).success).toBe(false);
    const selected = selectClientResponseTransforms({
      transforms,
      client,
      version,
      method: route.method,
      path: route.path,
      status: 200,
    });
    const result = selected.reduce<unknown>(
      (body, entry) => {
        return entry.transform(body);
      },
      { devices },
    );
    expect(previous.parse(result)).toStrictEqual({
      devices: devices.map((device) => {
        return {
          ...device,
          connections: [
            {
              ...device.connections[0],
              kind: "desktop",
              hostKind: device.connections[0]?.kind,
              sshDependencyIds: [],
            },
          ],
        };
      }),
    });
  },
);
