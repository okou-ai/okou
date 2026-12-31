import { expect, it } from "vitest";
import { projectsContract } from "../../contracts/projects";
import { iosResponseTransforms } from "../ios";
import { selectClientResponseTransforms } from "../select";

it("keeps project file search bound to the same device on installed iOS readers", () => {
  const deviceId = crypto.randomUUID();
  const base = {
    name: "Launch",
    id: crypto.randomUUID(),
    createdAt: "2026-12-30",
    updatedAt: "2026-12-30",
    path: "~/code",
  };
  const event = {
    id: crypto.randomUUID(),
    seqId: 1,
    projectId: base.id,
    createdAt: base.createdAt,
    kind: "created",
    name: base.name,
    path: base.path,
  };
  const { list, create, update, events } = projectsContract;
  const record = { ...base, deviceId };
  const previous = { ...base, connectionId: deviceId };
  const cases = [
    [create, 201, record, previous],
    [update, 200, record, previous],
    [list, 200, { projects: [record] }, { projects: [previous] }],
    [
      events,
      200,
      { events: [{ ...event, deviceId }], hasMore: false },
      { events: [{ ...event, connectionId: deviceId }], hasMore: false },
    ],
  ] as const;
  for (const [{ method, path }, status, current, legacy] of cases) {
    const select = (version: string) => {
      return selectClientResponseTransforms({
        transforms: iosResponseTransforms,
        client: "iOS",
        version,
        method,
        path,
        status,
      });
    };
    const output = select("0.155.3").reduce<unknown>((body, entry) => {
      return entry.transform(body);
    }, current);
    expect(output).toStrictEqual(legacy);
    expect(select("0.156.0")).toHaveLength(0);
  }
});
