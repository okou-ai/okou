//! Derived webhook URLs built from the active API base URL.

use api_contracts::generated::routes;

pub(crate) fn events_url(base_url: &str) -> String {
    routes::webhooks::run::events::SEND.url(base_url)
}

pub(crate) fn session_output_url(base_url: &str) -> String {
    routes::webhooks::run::session_output::SEND.url(base_url)
}

pub(crate) fn complete_url(base_url: &str) -> String {
    routes::webhooks::run::complete::COMPLETE.url(base_url)
}

pub(crate) fn activity_url(base_url: &str) -> String {
    routes::webhooks::run::activity::SEND.url(base_url)
}

pub(crate) fn heartbeat_url(base_url: &str) -> String {
    routes::webhooks::run::heartbeat::SEND.url(base_url)
}

pub(crate) fn integration_heartbeat_url(base_url: &str, channel_type: &str) -> String {
    routes::integrations::by_type::heartbeat::route(
        routes::integrations::by_type::heartbeat::Params {
            type_: channel_type,
        },
    )
    .url(base_url)
}

pub(crate) fn telemetry_url(base_url: &str) -> String {
    routes::webhooks::run::telemetry::SEND.url(base_url)
}

pub(crate) fn storage_prepare_url(base_url: &str) -> String {
    routes::webhooks::run::storages::prepare::PREPARE.url(base_url)
}

pub(crate) fn storage_commit_url(base_url: &str) -> String {
    routes::webhooks::run::storages::commit::COMMIT.url(base_url)
}

pub(crate) fn secondary_context_url(base_url: &str) -> String {
    routes::runs::current::secondary_context::GENERATE.url(base_url)
}

pub(crate) fn steered_input_url(base_url: &str, run_id: &str, event_id: &str) -> String {
    routes::runners::runs::by_run_id::steerable_inputs::by_event_id::steered::route(
        routes::runners::runs::by_run_id::steerable_inputs::by_event_id::steered::Params {
            run_id,
            event_id,
        },
    )
    .url(base_url)
}
