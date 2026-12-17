"""Validation contracts for credentialed builtin bases and host policies."""

import pytest

import builtin_host_policy

_AUTH_CONFIG: dict[str, object] = {
    "headers": {"Authorization": "Bearer x"},
}


def test_invalid_utf8_credentialed_base_host_is_rejected() -> None:
    with pytest.raises(
        builtin_host_policy.BuiltinHostPolicyError,
        match="resolved base URL is invalid",
    ):
        builtin_host_policy.validate_credentialed_builtin_base(
            firewall_name="contract-test",
            base="https://api%FF.example.com/v1",
            auth_config=_AUTH_CONFIG,
            host_policy={"kind": "providerOwned", "suffixes": ["example.com"]},
        )


@pytest.mark.parametrize(
    ("host_policy", "base", "trusted_host"),
    [
        pytest.param(
            {"kind": "providerOwned", "suffixes": ["com"]},
            "https://api.com",
            "api.com",
            id="one-label-suffix",
        ),
        pytest.param(
            {"kind": "providerOwned", "exactHosts": ["0177.0.0.1"]},
            "https://0177.0.0.1",
            "0177.0.0.1",
            id="ipv4-like-exact-host",
        ),
        pytest.param(
            {"kind": "providerOwned"},
            "https://api.example.com",
            "api.example.com",
            id="empty-provider-ownership",
        ),
        pytest.param(
            {
                "kind": "providerOwned",
                "suffixes": ["example.com"],
                "extra": True,
            },
            "https://api.example.com",
            "api.example.com",
            id="unsupported-key",
        ),
        pytest.param(
            {"kind": "providerOwned", "exactHosts": "api.example.com"},
            "https://api.example.com",
            "api.example.com",
            id="invalid-list-type",
        ),
        pytest.param(
            {
                "kind": "providerOwned",
                "exactHosts": None,
                "suffixes": ["example.com"],
            },
            "https://api.example.com",
            "api.example.com",
            id="null-exact-hosts",
        ),
        pytest.param(
            {
                "kind": "providerOwned",
                "exactHosts": ["api.example.com"],
                "suffixes": None,
            },
            "https://api.example.com",
            "api.example.com",
            id="null-suffixes",
        ),
        pytest.param(
            {
                "kind": "providerOwned",
                "suffixes": ["example.com"],
                "allowNonDefaultPort": "false",
            },
            "https://api.example.com",
            "api.example.com",
            id="invalid-boolean-type",
        ),
        pytest.param(
            {
                "kind": "providerOwned",
                "suffixes": ["example.com"],
                "allowNonDefaultPort": None,
            },
            "https://api.example.com",
            "api.example.com",
            id="null-allow-non-default-port",
        ),
        pytest.param(
            {"kind": "unsupported"},
            "https://api.example.com",
            "api.example.com",
            id="invalid-kind",
        ),
        pytest.param(
            ["providerOwned"],
            "https://api.example.com",
            "api.example.com",
            id="non-object-policy",
        ),
        *[
            pytest.param(
                {"kind": "providerOwned", field: [f"evil{character}host.example.com"]},
                "https://api.example.com",
                "api.example.com",
                id=f"forbidden-{field}-{ord(character):x}",
            )
            for field in ("exactHosts", "suffixes")
            for character in "<>^|"
        ],
    ],
)
def test_malformed_policy_is_rejected_by_every_validation_stage(
    host_policy: object,
    base: str,
    trusted_host: str,
) -> None:
    with pytest.raises(builtin_host_policy.BuiltinHostPolicyError):
        builtin_host_policy.validate_host_policy_shape_for_cache(
            firewall_name="contract-test",
            host_policy=host_policy,
        )

    with pytest.raises(builtin_host_policy.BuiltinHostPolicyError):
        builtin_host_policy.validate_credentialed_builtin_base(
            firewall_name="contract-test",
            base=base,
            auth_config=_AUTH_CONFIG,
            host_policy=host_policy,
        )

    with pytest.raises(builtin_host_policy.BuiltinRuntimeHostPolicyError) as error:
        builtin_host_policy.validate_credentialed_builtin_request_destination(
            firewall_name="contract-test",
            trusted_host=trusted_host,
            trusted_port=443,
            auth_config=_AUTH_CONFIG,
            host_policy=host_policy,
            upstream_endpoint=None,
        )

    assert error.value.reason == "invalid_host_policy"


@pytest.mark.parametrize("raw", [None, {"kind": "publicDestination"}])
def test_runtime_rejects_uncompiled_state_even_inside_a_token(raw):
    for state in (raw, builtin_host_policy.CompiledBuiltinHostPolicy(raw)):
        with pytest.raises(builtin_host_policy.BuiltinRuntimeHostPolicyError) as error:
            builtin_host_policy.validate_credentialed_builtin_request_destination(
                firewall_name="contract-test",
                trusted_host="api.example.com",
                trusted_port=443,
                auth_config=_AUTH_CONFIG,
                host_policy=state,
                upstream_endpoint=("8.8.8.8", 443),
            )
        assert error.value.reason == "invalid_host_policy"


@pytest.mark.parametrize(
    ("host", "expected_reason"),
    [
        ("", "trusted_authority_unavailable"),
        ("10.0.0.1", "public_host_non_public_ip"),
        ("api.example.com", "public_endpoint_non_public_ip"),
    ],
)
def test_compiled_public_policy_checks_current_authority_and_endpoint(
    host: str, expected_reason: str
) -> None:
    compiled = builtin_host_policy.validate_credentialed_builtin_base(
        firewall_name="contract-test",
        base="https://api.example.com",
        auth_config=_AUTH_CONFIG,
        host_policy={"kind": "publicDestination"},
    )
    with pytest.raises(builtin_host_policy.BuiltinRuntimeHostPolicyError) as error:
        builtin_host_policy.validate_credentialed_builtin_request_destination(
            firewall_name="contract-test",
            trusted_host=host,
            trusted_port=443,
            auth_config=_AUTH_CONFIG,
            host_policy=compiled,
            upstream_endpoint=("10.0.0.1", 443),
        )
    assert error.value.reason == expected_reason
