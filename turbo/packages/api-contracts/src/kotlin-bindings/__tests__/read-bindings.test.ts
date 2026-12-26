import { mkdtemp, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import {
  array,
  boolean,
  coerce,
  discriminatedUnion,
  literal,
  number,
  object,
  record,
  string,
  tuple,
  union,
  enum as zEnum,
} from "zod";
import { chatThreadsContract } from "../../contracts/chat-threads";
import {
  checkGeneratedKotlin,
  renderKotlinFiles,
  renderKotlinProductionFiles,
  renderKotlinTestFiles,
  renderKotlinTypes,
} from "../generate";

describe("selected Kotlin chat readers", () => {
  it("keeps the committed, compiled readers synchronized with generation", async () => {
    expect(
      await checkGeneratedKotlin(undefined, { testFixtures: true }),
    ).toEqual([]);
  });

  it("renders canonical chat readers in production and retains only typed raw-row and wire fixtures in tests", () => {
    const files = renderKotlinTestFiles();
    expect([...files.keys()]).toEqual([
      "android/core/api/src/test/resources/api-bindings/chat-list.json",
      "android/core/api/src/test/kotlin/ai/okou/android/api/historyfixtures/ApiModels.kt",
      "android/core/api/src/test/resources/api-bindings/chat-history.json",
      "android/feature/conversation/src/test/resources/api-bindings/chat-history-semantics.json",
      "android/core/api/src/test/resources/api-bindings/chat-commands.json",
    ]);
    const productionModels = renderKotlinProductionFiles().get(
      "android/core/api/src/main/kotlin/ai/okou/android/api/generated/ApiModels.kt",
    )!;
    expect(productionModels).toContain("sealed interface ChatSnapshot");
    expect(productionModels).toContain("sealed interface ChatEventsEventsItem");
    expect(productionModels).toContain("CanonicalEmptyArray");
    expect(productionModels).toContain('SerialName("ultrafast")');
    expect(productionModels).toContain('SerialName("ultracode")');
    const indicatorMap = renderKotlinTypes([
      {
        name: "IndicatorMap",
        schema: chatThreadsContract.indicators.responses[200].shape.threads,
        direction: "output",
      },
    ]);
    expect(indicatorMap).toContain(
      "typealias IndicatorMap = Map<String, IndicatorMapValue>",
    );
    expect(indicatorMap).not.toMatch(/\bJsonElement\b/u);
    const wire = object({
      events: chatThreadsContract.events.responses[200],
    }).parse(
      JSON.parse(
        files.get(
          "android/core/api/src/test/resources/api-bindings/chat-list.json",
        )!,
      ),
    );
    expect(
      wire.events.events.map((event) => {
        return event.seqId;
      }),
    ).toEqual([17, 23]);
  });

  it("merges only string-enum unions, preserving null and optional distinctions", () => {
    const source = renderKotlinTypes([
      {
        name: "Fixture",
        direction: "output",
        schema: object({
          required: union([
            zEnum(["low", "high"]),
            zEnum(["high", "extra"]),
          ]).nullable(),
          optional: record(string(), array(string())).optional(),
        }),
      },
    ]);
    expect(source.match(/SerialName\("high"\)/gu)).toHaveLength(1);
    expect(source).toContain("val `required`: FixtureRequired?,");
    expect(source).toContain(
      "val `optional`: Map<String, List<String>>? = null,",
    );
  });

  it("keeps boolean literals and disjoint scalar alternatives typed", () => {
    const source = renderKotlinTypes([
      {
        name: "Fixture",
        direction: "output",
        schema: object({
          readOnly: literal(true),
          binding: union([string(), number().int().safe(), boolean()]),
        }),
      },
    ]);
    expect(source).toContain("val `readOnly`: CanonicalTrue");
    expect(source).toContain("val `binding`: FixtureBinding");
  });

  it.each([
    union([object({ value: string() }), object({ value: number() })]),
    union([string(), number()]),
    union([
      object({ kind: zEnum(["a", "b"]) }),
      object({ kind: literal("b") }),
    ]),
    object({ value: record(string(), union([string(), number()])) }),
    object({ value: tuple([string(), number()]).rest(number()) }),
    object({ value: zEnum(["a-b", "a_b"]) }),
  ])(
    "rejects ambiguous or unrepresented shapes instead of weakening them",
    (schema) => {
      expect(() => {
        return renderKotlinTypes([
          { name: "Fixture", direction: "output", schema },
        ]);
      }).toThrow();
    },
  );

  it("renders disjoint discriminated objects without inventing wire wrapper fields", () => {
    const source = renderKotlinTypes([
      {
        name: "Fixture",
        direction: "output",
        schema: discriminatedUnion("kind", [
          object({ kind: literal("one"), value: string() }),
          object({ kind: literal("two"), value: number() }),
        ]),
      },
    ]);
    expect(source).toContain("matches.count { it } != 1");
    expect(source).toContain(
      "encoder.encodeSerializableValue(FixtureVariant1.serializer(), value)",
    );
    expect(source).not.toContain("PolymorphicSerializer");
  });

  it("checks shared required keys once when selecting by compound tags", () => {
    const common = { id: string(), lastRunAt: string().nullable() };
    const source = renderKotlinTypes([
      {
        name: "Rule",
        direction: "output",
        schema: union([
          object({ ...common, kind: literal("schedule") }),
          object({ ...common, kind: literal("event"), event: literal("chat") }),
          object({
            ...common,
            kind: literal("event"),
            event: literal("webhook"),
            lastReceivedAt: string().nullable(),
          }),
        ]),
      },
    ]);
    expect(source.match(/value\.containsKey\("id"\)/gu)).toHaveLength(1);
    expect(source.match(/value\.containsKey\("lastRunAt"\)/gu)).toHaveLength(1);
    expect(source).toContain('value.containsKey("lastReceivedAt")');
    expect(source).toContain("matches.count { it } != 1");
  });

  it("omits the Retrofit Query import for an empty query object", () => {
    const response = object({ value: string() });
    const files = renderKotlinFiles({
      types: [{ name: "Fixture", schema: response, direction: "output" }],
      routes: [
        {
          name: "read",
          response: "Fixture",
          route: {
            method: "GET",
            path: "/api/fixture",
            query: object({}),
            responses: { 200: response },
          },
        },
      ],
    });
    expect(files.get("CanonicalApi.kt")).not.toContain(
      "import retrofit2.http.Query",
    );
  });

  it("binds optional queries and keeps server-defaulted scalars explicit", () => {
    const response = object({ value: string() });
    const files = renderKotlinFiles({
      types: [{ name: "Fixture", schema: response, direction: "output" }],
      routes: [
        {
          name: "read",
          response: "Fixture",
          route: {
            method: "GET",
            path: "/api/fixture",
            query: object({
              sinceSeqId: coerce.number().int().positive().optional(),
              token: string().optional(),
              after: coerce.number().int().nonnegative().default(0),
            }),
            responses: { 200: response },
          },
        },
      ],
    });
    expect(files.get("CanonicalApi.kt")).toContain(
      '@Query("sinceSeqId") `querySinceSeqId`: Long? = null',
    );
    expect(files.get("CanonicalApi.kt")).toContain(
      '@Query("token") `queryToken`: String? = null',
    );
    expect(files.get("CanonicalApi.kt")).toContain(
      '@Query("after") `queryAfter`: Long',
    );
  });

  it("binds a validated querySchema projection and rejects undeclared or mismatched fields", () => {
    const response = object({ value: string() });
    const canonicalQuery = object({
      code: string().optional(),
      state: string().optional(),
      responseMode: literal("json").optional(),
      "openid.mode": string().optional(),
    }).catchall(string());
    const files = renderKotlinFiles({
      types: [{ name: "Fixture", schema: response, direction: "output" }],
      routes: [
        {
          name: "callback",
          response: "Fixture",
          querySchema: object({
            code: string(),
            state: string(),
            responseMode: literal("json"),
          }),
          route: {
            method: "GET",
            path: "/api/fixture/callback",
            query: canonicalQuery,
            responses: { 200: response },
          },
        },
      ],
    });
    expect(files.get("CanonicalApi.kt")).toContain(
      "suspend fun CanonicalApi.`callback`(token: String, query: CallbackQuery): Response<Fixture>",
    );
    expect(files.get("ApiModels.kt")).toContain("data class CallbackQuery(");
    for (const invalidQuerySchema of [
      object({ invented: string() }),
      object({ code: number() }),
      object({ responseMode: literal("html") }),
    ]) {
      expect(() => {
        return renderKotlinFiles({
          types: [{ name: "Fixture", schema: response, direction: "output" }],
          routes: [
            {
              name: "callback",
              response: "Fixture",
              querySchema: invalidQuerySchema,
              route: {
                method: "GET",
                path: "/api/fixture/callback",
                query: canonicalQuery,
                responses: { 200: response },
              },
            },
          ],
        });
      }).toThrow(/querySchema/u);
    }
    expect(() => {
      return renderKotlinFiles({
        types: [{ name: "Fixture", schema: response, direction: "output" }],
        routes: [
          {
            name: "callback",
            response: "Fixture",
            querySchema: object({ code: string() }),
            route: {
              method: "GET",
              path: "/api/fixture/callback",
              query: object({ code: string(), state: string() }),
              responses: { 200: response },
            },
          },
        ],
      });
    }).toThrow(/querySchema omits required/u);
  });

  it("rejects unsupported queries, route/DTO mismatches and unsafe packages before output", () => {
    for (const query of [
      object({ values: array(string()) }),
      union([object({ value: string() }), object({ value: number() })]),
      object({ cursor: string(), Cursor: string() }),
    ]) {
      const response = object({ value: string() });
      expect(() => {
        return renderKotlinFiles({
          types: [{ name: "Fixture", schema: response, direction: "output" }],
          routes: [
            {
              name: "read",
              response: "Fixture",
              route: {
                method: "GET",
                path: "/api/fixture",
                query,
                responses: { 200: response },
              },
            },
          ],
        });
      }).toThrow(/query/iu);
    }
    expect(() => {
      return renderKotlinFiles({
        types: [
          {
            name: "Fixture",
            schema: object({ events: array(string()) }),
            direction: "output",
          },
        ],
        routes: [
          {
            name: "read",
            response: "Fixture",
            route: chatThreadsContract.events,
          },
        ],
      });
    }).toThrow(/does not match/u);
    expect(() => {
      return renderKotlinFiles({ packageName: "unsafe; import other" });
    }).toThrow(/package/u);
  });

  it("checks test reader/resource drift without treating fixtures as installed readers", async () => {
    const root = await mkdtemp(join(tmpdir(), "kotlin-reader-drift-"));
    try {
      const files = new Map([
        ...renderKotlinProductionFiles(),
        ...renderKotlinTestFiles(),
      ]);
      for (const [file, source] of files) {
        await mkdir(dirname(join(root, file)), { recursive: true });
        await writeFile(join(root, file), source);
      }
      expect(await checkGeneratedKotlin(root, { testFixtures: true })).toEqual(
        [],
      );
      const path = join(
        root,
        "android/core/api/src/test/kotlin/ai/okou/android/api/historyfixtures/ApiModels.kt",
      );
      await writeFile(
        path,
        (await readFile(path, "utf8")).replace(
          "sealed interface RawHistoryRow",
          "sealed interface ChangedHistoryRow",
        ),
      );
      expect(await checkGeneratedKotlin(root)).toEqual([]);
      expect(await checkGeneratedKotlin(root, { testFixtures: true })).toEqual([
        expect.stringContaining("src/test/kotlin"),
      ]);
      await writeFile(
        path,
        files.get(
          "android/core/api/src/test/kotlin/ai/okou/android/api/historyfixtures/ApiModels.kt",
        )!,
      );
      await writeFile(
        join(
          root,
          "android/core/api/src/test/resources/api-bindings/chat-list.json",
        ),
        "{}",
      );
      expect(await checkGeneratedKotlin(root, { testFixtures: true })).toEqual([
        expect.stringContaining("chat-list.json"),
      ]);
    } finally {
      await rm(root, { recursive: true, force: true });
    }
  });
});
