# Pi model limits

The [OpenRouter catalog metadata](../../api-contracts/src/contracts/okou-model-metadata.ts)
and [Auto runtime capabilities](../../core/src/pi-runtime-capability.ts)
define the limits for Okou aliases and Auto. For the retired bindings, see the
[original catalog audit](https://github.com/okou-ai/okou/blob/4645930a427bf1b8dc8ab138f783a18f36d9c039/turbo/packages/pi-agent-runtime/src/model-limits-audit.md)
and [DeepSeek memory configuration](https://github.com/okou-ai/okou/blob/4645930a427bf1b8dc8ab138f783a18f36d9c039/turbo/packages/pi-agent-runtime/src/deepseek-v41-catalog.md).

## Meaning of the numbers

Pi's `contextWindow` drives conversation compaction and remaining-context output
clamping; `maxTokens` is the model's ordinary output ceiling. Neither field is a
pricing threshold, a summary budget, a promise that the model generates that
many tokens, or a guarantee for every OpenRouter fallback endpoint.

For OpenRouter, check the [Models API](https://openrouter.ai/api/v1/models)
and [primary-provider field semantics](https://openrouter.ai/docs/guides/overview/models).
Use the primary provider’s context and output limits when they differ from
the aggregate. OpenRouter still controls provider selection.

## Implementation and refresh contract

`model-limits.ts` is a small correction table, not an admission registry or live
metadata fetch. `resolvePiAgentModel` first requires a valid source model, then
looks up the exact provider and `catalogModel ?? model`. Only context/output
numbers are changed; costs, pricing tiers, credentials, dialect compatibility,
reasoning defaults and the opaque request model remain with their existing
owners.

Re-audit the exact provider bindings before changing a correction. When the
upstream SDK actually carries matching metadata, remove the redundant override
while verifying the request identity and effective context/output limits. Do not
substitute a similar model or create a new provider reader.

## Bundled CLI deployment

Pi uses the CLI bundled into its owning Runner. Model-limit corrections reach
sandbox sessions through a Runner release; an API-only deployment does not
update that runtime. No historical session, selection, usage or event is
rewritten.
