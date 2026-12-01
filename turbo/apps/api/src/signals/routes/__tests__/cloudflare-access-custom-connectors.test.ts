import { randomUUID } from "node:crypto";

import { cloudflareAccessContract } from "@okouai/api-contracts/contracts/cloudflare-access";
import {
  customConnectorByIdContract,
  customConnectorProposalContract,
  customConnectorsContract,
} from "@okouai/api-contracts/contracts/custom-connectors";
import { expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { cloudflareAccessRoutes } from "../cloudflare-access";
import { customConnectorsRoutes } from "../custom-connectors";
import { createBddApi } from "./helpers/api-bdd";
import { createRouteMocks } from "./helpers/route-test";
import { useSecretKmsProbe } from "./helpers/secret-kms-probe";

const context = testContext();
const mocks = createRouteMocks(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const query = Object.freeze({ view: "scoped" as const });
const configs = () => {
  return setupApp({ context, routes: cloudflareAccessRoutes })(
    cloudflareAccessContract,
  );
};
const connectors = () => {
  return setupApp({ context, routes: customConnectorsRoutes })(
    customConnectorsContract,
  );
};
const connectorById = () => {
  return setupApp({ context, routes: customConnectorsRoutes })(
    customConnectorByIdContract,
  );
};

async function actor() {
  const bdd = createBddApi(context);
  const identity = bdd.user({ orgRole: "org:admin" });
  await bdd.readMe(identity);
  mocks.clerk.session(identity.userId, identity.orgId, "org:admin");
  mocks.s3.listObjects([]);
}

test.each(["http", "mcp"] as const)(
  "%s binds atomically and requires explicit dependency removal",
  async (kind) => {
    useSecretKmsProbe();
    await actor();
    const config = (
      await accept(
        configs().create({
          headers,
          query,
          body: {
            id: randomUUID(),
            scope: "organization",
            name: "Shared gateway",
            credentials: {
              clientId: "synthetic-id",
              clientSecret: "synthetic-secret",
            },
          },
        }),
        [201],
      )
    ).body;
    const definition = {
      displayName: "Protected connector",
      authMode: "none" as const,
      fields: [],
      headerInjections: [],
      queryInjections: [],
      ...(kind === "http"
        ? {
            kind: "http" as const,
            prefixTemplates: ["https://api.example.com/"],
          }
        : {
            kind: "mcp" as const,
            endpoint: "https://api.example.com/mcp",
            transport: "streamable-http" as const,
          }),
    };
    const created = (
      await accept(
        connectors().create({
          headers,
          body: {
            ...definition,
            networkBinding: { type: "cloudflare_access", configId: config.id },
          },
        }),
        [201],
      )
    ).body;
    expect(created.networkBinding).toMatchObject({
      configId: config.id,
      status: "available",
    });
    const retained = (
      await accept(
        connectorById().update({
          headers,
          params: { id: created.id },
          body: {
            ...definition,
            displayName: "Renamed protected connector",
            storageVersion: created.storageVersion,
          },
        }),
        [200],
      )
    ).body;
    expect(retained.networkBinding?.configId).toBe(config.id);
    expect(retained.storageVersion).toBe(created.storageVersion);
    for (const operation of ["delete", "convert"] as const) {
      const preview = (
        await accept(
          configs().impactPreview({
            headers,
            params: { configId: config.id },
            query: { operation, includeCustomConnectors: "true" },
          }),
          [200],
        )
      ).body;
      expect(preview.customConnectors).toStrictEqual([
        expect.objectContaining({ id: created.id }),
      ]);
      const body = {
        expectedRevision: preview.expectedRevision,
        impactSnapshot: preview.impactSnapshot,
      };
      const denied =
        operation === "delete"
          ? await accept(
              configs().delete({
                headers,
                query,
                params: { configId: config.id },
                body,
              }),
              [409],
            )
          : await accept(
              configs().convertToPersonal({
                headers,
                params: { configId: config.id },
                body,
              }),
              [409],
            );
      expect(denied.body.error.message.toLowerCase()).toContain("connector");
    }
    const cleared = (
      await accept(
        connectorById().update({
          headers,
          params: { id: created.id },
          body: {
            ...definition,
            storageVersion: created.storageVersion,
            networkBinding: null,
          },
        }),
        [200],
      )
    ).body;
    expect(cleared.networkBinding).toBeUndefined();
    expect(cleared.storageVersion).toBe(created.storageVersion);
    const preview = (
      await accept(
        configs().impactPreview({
          headers,
          params: { configId: config.id },
          query: { operation: "delete", includeCustomConnectors: "true" },
        }),
        [200],
      )
    ).body;
    expect(preview.customConnectors).toStrictEqual([]);
    await accept(
      configs().delete({
        headers,
        query,
        params: { configId: config.id },
        body: {
          expectedRevision: preview.expectedRevision,
          impactSnapshot: preview.impactSnapshot,
        },
      }),
      [204],
    );
  },
);

test.each(["http", "mcp"] as const)(
  "%s unbound connectors preserve legacy Direct behavior and safe Cloudflare metadata",
  async (kind) => {
    useSecretKmsProbe();
    await actor();
    const config = (
      await accept(
        configs().create({
          headers,
          query,
          body: {
            id: randomUUID(),
            scope: "organization",
            name: "Protected gateway",
            credentials: {
              clientId: "synthetic-id",
              clientSecret: "synthetic-secret",
            },
          },
        }),
        [201],
      )
    ).body;
    const definition = {
      displayName: "Direct connector",
      authMode: "none" as const,
      fields: [],
      headerInjections: [],
      queryInjections: [],
      ...(kind === "http"
        ? {
            kind: "http" as const,
            prefixTemplates: ["https://api.example.com/"],
          }
        : {
            kind: "mcp" as const,
            endpoint: "https://api.example.com/mcp",
            transport: "streamable-http" as const,
          }),
    };
    const connector = (
      await accept(connectors().create({ headers, body: definition }), [201])
    ).body;
    expect(
      (
        await accept(
          connectorById().get({ headers, params: { id: connector.id } }),
          [200],
        )
      ).body,
    ).not.toHaveProperty("networkBinding");
    const updated = (
      await accept(
        connectorById().update({
          headers,
          params: { id: connector.id },
          body: {
            ...definition,
            displayName: "Renamed connector",
            storageVersion: connector.storageVersion,
          },
        }),
        [200],
      )
    ).body;
    expect(updated.displayName).toBe("Renamed connector");
    expect(updated).not.toHaveProperty("networkBinding");

    const legacy = (await accept(configs().list({ headers, query }), [200]))
      .body.configs;
    expect(legacy[0]).not.toHaveProperty("customConnectors");
    const optedIn = (
      await accept(
        configs().list({
          headers,
          query: { ...query, includeCustomConnectors: "true" },
        }),
        [200],
      )
    ).body.configs;
    expect(optedIn[0]?.customConnectors).toStrictEqual([]);
    expect(JSON.stringify(optedIn)).not.toContain("synthetic-secret");
    const preview = (
      await accept(
        configs().impactPreview({
          headers,
          params: { configId: config.id },
          query: { operation: "convert", includeCustomConnectors: "true" },
        }),
        [200],
      )
    ).body;
    expect(preview.customConnectors).toStrictEqual([]);
    await accept(
      configs().convertToPersonal({
        headers,
        params: { configId: config.id },
        body: {
          expectedRevision: preview.expectedRevision,
          impactSnapshot: preview.impactSnapshot,
        },
      }),
      [200],
    );
    await accept(
      connectorById().delete({ headers, params: { id: connector.id } }),
      [204],
    );
  },
);

test("rejects an unavailable organization gateway without dropping the requested binding", async () => {
  await actor();
  const networkBinding = {
    type: "cloudflare_access" as const,
    configId: randomUUID(),
  };
  const definition = {
    displayName: "Connector with a missing gateway",
    prefixTemplates: ["https://api.example.com/"],
    authMode: "none" as const,
    fields: [],
    headerInjections: [],
    queryInjections: [],
  };
  const rejected = await accept(
    connectors().create({ headers, body: { ...definition, networkBinding } }),
    [400],
  );
  expect(rejected.body.error.message).toContain(
    "available organization configuration",
  );
  await accept(
    setupApp({ context, routes: customConnectorsRoutes })(
      customConnectorProposalContract,
    ).save({
      headers,
      body: {
        proposal: { ...definition, operation: "create", networkBinding },
        values: [],
      },
    }),
    [400],
  );
  expect(
    (await accept(connectors().list({ headers }), [200])).body.connectors,
  ).toStrictEqual([]);
  const connector = (
    await accept(connectors().create({ headers, body: definition }), [201])
  ).body;
  await accept(
    connectorById().update({
      headers,
      params: { id: connector.id },
      body: { ...definition, networkBinding },
    }),
    [400],
  );
  expect(
    (
      await accept(
        connectorById().get({ headers, params: { id: connector.id } }),
        [200],
      )
    ).body,
  ).not.toHaveProperty("networkBinding");
});
