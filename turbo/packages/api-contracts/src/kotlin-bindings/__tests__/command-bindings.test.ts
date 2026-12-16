import { object, string, union, never as zNever } from "zod";
import { renderKotlinFiles, renderKotlinTypes } from "../generate";
import { initContract } from "../../contracts/base";

describe("canonical Kotlin command protocol proof", () => {
  it("binds a multipart recording with typed speech and explicit silence", () => {
    const c = initContract();
    const receipt = object({ transcript: string() });
    const route = {
      method: "POST",
      path: "/api/fixture",
      contentType: "multipart/form-data",
      body: c.type<FormData>(),
      responses: { 200: receipt, 204: c.noBody() },
    };
    const render = (input: typeof route) => {
      return renderKotlinFiles({
        types: [{ name: "Receipt", schema: receipt, direction: "output" }],
        routes: [
          {
            name: "transcribe",
            request: "MultipartBody",
            response: "Receipt",
            route: input,
          },
        ],
      }).get("CanonicalApi.kt");
    };
    expect(render(route)).toContain("@Body body: MultipartBody");
    expect(render(route)).toContain("Response<Receipt>");
    expect(() => {
      return render({ ...route, contentType: "application/json" });
    }).toThrow(/does not match/u);
  });

  it("represents an explicit no-body success as Unit and rejects body/Unit mismatches", () => {
    const c = initContract();
    const receipt = object({ id: string() });
    const render = (
      response: string,
      schema: typeof receipt | ReturnType<typeof c.noBody>,
    ) => {
      return renderKotlinFiles({
        types: [{ name: "Receipt", schema: receipt, direction: "output" }],
        routes: [
          {
            name: "save",
            response,
            route: {
              method: "PATCH",
              path: "/api/fixture",
              responses: { 204: schema },
            },
          },
        ],
      });
    };
    expect(render("Unit", c.noBody()).get("CanonicalApi.kt")).toContain(
      "Response<Unit>",
    );
    expect(() => {
      return render("Receipt", c.noBody());
    }).toThrow(/does not match/u);
    expect(() => {
      return render("Unit", receipt);
    }).toThrow(/does not match/u);
  });
  it("requires one exact canonical success schema rather than guessing a response", () => {
    const receipt = object({ id: string() });
    const other = object({ id: string() });
    const render = (responses: Record<number, typeof receipt>) => {
      return renderKotlinFiles({
        types: [{ name: "Receipt", schema: receipt, direction: "output" }],
        routes: [
          {
            name: "create",
            response: "Receipt",
            route: { method: "POST", path: "/api/fixture", responses },
          },
        ],
      });
    };
    const unsupported: Record<number, typeof receipt>[] = [
      { 400: receipt },
      { 200: receipt, 201: receipt },
    ];
    for (const responses of unsupported)
      expect(() => {
        return render(responses);
      }).toThrow(/one canonical success/u);
    expect(() => {
      return render({ 201: other });
    }).toThrow(/does not match/u);
  });

  it("rejects a command union when only some variant pairs are disjoint", () => {
    const branch = object({ prompt: string(), stop: zNever().optional() });
    const schema = union([
      branch,
      branch,
      object({ stop: string(), prompt: zNever().optional() }),
    ]);
    expect(() => {
      return renderKotlinTypes([
        { name: "Command", direction: "input", schema },
      ]);
    }).toThrow(/ambiguous/u);
  });

  it("uses closed object exclusions and reuses the same request payload type", () => {
    const payload = object({ optional: string().nullable().optional() });
    const schema = union([
      object({ prompt: string(), payload, stop: zNever().optional() }).strict(),
      object({ stop: string(), prompt: zNever().optional() }).strict(),
      object({ prompt: string(), payload, destination: string() }).strict(),
    ]);
    const source = renderKotlinTypes([
      {
        name: "Payload",
        schema: payload,
        direction: "input",
        reusableInput: true,
      },
      { name: "Command", schema, direction: "input" },
    ]);
    expect(source).toContain('!value.containsKey("destination")');
    expect(source).toContain(
      'value.containsKey("destination") && !value.containsKey("stop")',
    );
    expect(source.match(/val `payload`: Payload/gu)).toHaveLength(2);
    expect(source).toContain(
      "CanonicalOptional<String?> = CanonicalOptional.Absent",
    );
  });

  it("rejects overlapping strict variants when a peer's required field is optional", () => {
    const schema = union([
      object({ prompt: string(), destination: string().optional() }).strict(),
      object({ prompt: string(), destination: string() }).strict(),
    ]);
    expect(() => {
      return renderKotlinTypes([
        { name: "Command", schema, direction: "input" },
      ]);
    }).toThrow(/ambiguous/u);
  });
});
