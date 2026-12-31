import {
  preprocess,
  strictObject,
  uuid,
  type ZodObject,
  type ZodRawShape,
  type infer as zInfer,
  type core,
} from "zod";

// Translate only at a device input boundary. Connector account IDs have
// their own meaning. Leave a conflicting pair for strict validation to reject.
export function readDeviceTarget(input: unknown): unknown {
  if (
    typeof input !== "object" ||
    input === null ||
    !("connectionId" in input) ||
    "deviceId" in input
  ) {
    return input;
  }
  const { connectionId, ...rest } = input;
  return { ...rest, deviceId: connectionId };
}

// Generated clients should only use the current form, even when an older
// installed client may still send a different shape to the same endpoint.
export const currentDeviceSchemas = new WeakMap<core.$ZodType, core.$ZodType>();

// Installed clients may still send the old spelling. Only the canonical
// schema determines the fields required by the handler.
export function deviceRequest<S extends ZodRawShape>(
  schema: ZodObject<S, core.$strict>,
) {
  const { deviceId: _deviceId, ...fields } = schema.shape;
  const wire = strictObject({
    ...fields,
    deviceId: uuid().optional(),
    connectionId: uuid().optional(),
  });
  const request = wire.pipe(
    preprocess((value: zInfer<typeof wire>) => {
      return readDeviceTarget(value);
    }, schema),
  );
  currentDeviceSchemas.set(request, schema);
  return request;
}
