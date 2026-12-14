export const apiTestRewardCatalog = Object.freeze({
  id: "prod_api_test_reward_catalog",
  name: "Test reward catalog",
  metadata: Object.freeze({
    okou_reward_catalog: "1",
    catalog_version: "v1",
    validity_days: "7",
    task_limits: JSON.stringify({
      connector: 10,
      invite: 15,
      slack: 1,
      workflow: 1,
      imessage: 1,
    }),
    connector_credits: "100",
    slack_credits: "2000",
    imessage_credits: "1000",
    workflow_credits: "1000",
    invite_credits: "100",
    checkin_credits: "100",
  }),
});

export function apiTestStripeProduct(id: unknown) {
  return id === apiTestRewardCatalog.id
    ? apiTestRewardCatalog
    : { id, name: "Live billing product", metadata: {} };
}
