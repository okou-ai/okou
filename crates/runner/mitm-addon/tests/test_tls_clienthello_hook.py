"""Tests for TLS clienthello connection hooks."""

import json
from typing import cast

import pytest

import mitm_addon
import registry
import upstream_destination_binding
from tests.request_handler_helpers import _write_github_firewall_registry


class TestTlsClienthello:
    def test_unregistered_sandbox_ignored(self, registry_file, make_tls_data, mitm_ctx):
        data = make_tls_data(client_ip="192.168.99.99")

        with (
            mitm_ctx(registry_path=str(registry_file), api_url="https://api.okou.ai"),
        ):
            mitm_addon.tls_clienthello(data)

        assert data.ignore_connection is True

    @pytest.mark.parametrize("destination", [("203.0.113.10", 443), ("2001:db8::1", 8443)])
    def test_no_server_name_passes_encrypted_stream_to_original_destination(
        self, tmp_path, make_tls_data, mitm_ctx, destination
    ):
        registry_file = _write_github_firewall_registry(tmp_path)
        data = make_tls_data(client_ip="10.200.0.5", sni=None, server_address=destination)

        with mitm_ctx(registry_path=str(registry_file), api_url="https://api.okou.ai"):
            mitm_addon.tls_clienthello(data)
            mitm_addon.server_connect(data.context)

        assert data.ignore_connection is True
        assert data.context.server.address == destination
        assert upstream_destination_binding.binding_snapshot_for_tests() == {}

    def test_unusable_server_name_extension_stays_intercepted(
        self, registry_file, make_tls_data, mitm_ctx
    ):
        data = make_tls_data(sni=None)
        data.client_hello.extensions = [(0, b"\x00\x00")]

        with mitm_ctx(registry_path=str(registry_file), api_url="https://api.okou.ai"):
            mitm_addon.tls_clienthello(data)

        assert data.ignore_connection is False

    def test_mitm_enabled_returns_early(self, registry_file, make_tls_data, mitm_ctx):
        """When MITM is enabled, tls_clienthello should return without setting ignore_connection."""
        data = make_tls_data(client_ip="10.200.0.1", sni="blocked.com")

        with (
            mitm_ctx(registry_path=str(registry_file), api_url="https://api.okou.ai"),
        ):
            mitm_addon.tls_clienthello(data)

        # MITM sandbox (10.200.0.1) should NOT set ignore_connection
        assert data.ignore_connection is False

    def test_registered_sandbox_allows_mitm(self, registry_file, make_tls_data, mitm_ctx):
        """A named TLS connection from a registered sandbox stays intercepted."""
        data = make_tls_data(client_ip="10.200.0.2", sni="anything.com")

        with (
            mitm_ctx(registry_path=str(registry_file), api_url="https://api.okou.ai"),
        ):
            mitm_addon.tls_clienthello(data)

        assert data.ignore_connection is False

    def test_non_tuple_client_peer_does_not_supply_registry_identity(
        self, registry_file, make_tls_data, mitm_ctx
    ):
        data = make_tls_data(
            client_ip="10.200.0.1",
            sni="pr-test-api.vm6.ai",
            client_sni="",
        )
        data.context.client.peername = cast(tuple[str, int], ["10.200.0.1", 12345])

        with mitm_ctx(
            registry_path=str(registry_file),
            api_url="https://pr-test-api.vm6.ai",
        ):
            mitm_addon.tls_clienthello(data)

        assert data.ignore_connection is False
        assert data.context.server.address == ("203.0.113.10", 443)
        assert upstream_destination_binding.binding_snapshot_for_tests() == {}

    def test_registered_sandbox_retargets_api_host_from_clienthello_sni(
        self, registry_file, make_tls_data, mitm_ctx
    ):
        data = make_tls_data(
            client_ip="10.200.0.1",
            sni="pr-test-api.vm6.ai",
            client_sni="",
        )

        with (
            mitm_ctx(
                registry_path=str(registry_file),
                api_url="https://pr-test-api.vm6.ai",
            ),
        ):
            mitm_addon.tls_clienthello(data)

        assert data.ignore_connection is False
        assert data.context.server.address == ("pr-test-api.vm6.ai", 443)
        assert data.context.server.sni == "pr-test-api.vm6.ai"
        binding = upstream_destination_binding.binding_snapshot_for_tests()[data.context.server.id]
        assert binding.host == "pr-test-api.vm6.ai"
        assert binding.port == 443
        assert binding.kinds == frozenset(("api_allow",))
        assert binding.original_address == ("203.0.113.10", 443)

    def test_registered_sandbox_does_not_bind_malformed_platform_api_url(
        self,
        registry_file,
        make_tls_data,
        mitm_ctx,
        malformed_platform_api_url,
    ):
        data = make_tls_data(
            client_ip="10.200.0.1",
            sni="api.okou.ai",
            client_sni="",
        )

        with mitm_ctx(
            registry_path=str(registry_file),
            api_url=malformed_platform_api_url,
        ):
            mitm_addon.tls_clienthello(data)

        assert data.ignore_connection is False
        assert data.context.server.address == ("203.0.113.10", 443)
        assert upstream_destination_binding.binding_snapshot_for_tests() == {}

    def test_registered_sandbox_does_not_bind_tls_api_host_for_configured_http_origin(
        self, registry_file, make_tls_data, mitm_ctx
    ):
        data = make_tls_data(
            client_ip="10.200.0.1",
            sni="pr-test-api.vm6.ai",
            client_sni="",
        )

        with mitm_ctx(
            registry_path=str(registry_file),
            api_url="http://pr-test-api.vm6.ai:443",
        ):
            mitm_addon.tls_clienthello(data)

        assert data.ignore_connection is False
        assert data.context.server.address == ("203.0.113.10", 443)
        assert upstream_destination_binding.binding_snapshot_for_tests() == {}

    def test_registered_sandbox_does_not_bind_connected_api_edge_from_sni_only(
        self, registry_file, make_tls_data, mitm_ctx
    ):
        data = make_tls_data(
            client_ip="10.200.0.1",
            sni="pr-test-api.vm6.ai",
            client_sni="",
            server_address=("76.76.21.164", 443),
            server_peername=("76.76.21.164", 443),
            server_connected=True,
        )

        with mitm_ctx(
            registry_path=str(registry_file),
            api_url="https://pr-test-api.vm6.ai",
        ):
            mitm_addon.tls_clienthello(data)

        assert data.ignore_connection is False
        assert data.context.server.address == ("76.76.21.164", 443)
        assert upstream_destination_binding.binding_snapshot_for_tests() == {}

    def test_registered_sandbox_retargets_connector_host_from_clienthello_sni(
        self, tmp_path, make_tls_data, mitm_ctx
    ):
        registry_file = _write_github_firewall_registry(tmp_path)
        data = make_tls_data(
            client_ip="10.200.0.5",
            sni="api.github.com",
            client_sni="",
        )

        with (
            mitm_ctx(registry_path=str(registry_file), api_url="https://api.okou.ai"),
        ):
            mitm_addon.tls_clienthello(data)

        assert data.ignore_connection is False
        assert data.context.server.address == ("api.github.com", 443)
        binding = upstream_destination_binding.binding_snapshot_for_tests()[data.context.server.id]
        assert binding.host == "api.github.com"
        assert binding.port == 443
        assert binding.kinds == frozenset(("connector_auth",))
        assert binding.original_address == ("203.0.113.10", 443)

    def test_registered_sandbox_does_not_bind_connected_connector_from_sni_only(
        self, tmp_path, make_tls_data, mitm_ctx
    ):
        registry_file = _write_github_firewall_registry(tmp_path)
        data = make_tls_data(
            client_ip="10.200.0.5",
            sni="api.github.com",
            server_address=("140.82.112.5", 443),
            server_peername=("140.82.112.5", 443),
            server_connected=True,
        )

        with mitm_ctx(registry_path=str(registry_file), api_url="https://api.okou.ai"):
            mitm_addon.tls_clienthello(data)

        assert data.context.server.address == ("140.82.112.5", 443)
        assert upstream_destination_binding.binding_snapshot_for_tests() == {}

    def test_client_disconnect_clears_clienthello_binding(
        self, registry_file, make_tls_data, mitm_ctx
    ):
        data = make_tls_data(
            client_ip="10.200.0.1",
            sni="pr-test-api.vm6.ai",
            client_sni="",
        )

        with (
            mitm_ctx(
                registry_path=str(registry_file),
                api_url="https://pr-test-api.vm6.ai",
            ),
        ):
            mitm_addon.tls_clienthello(data)

        assert data.context.server.id in upstream_destination_binding.binding_snapshot_for_tests()

        mitm_addon.client_disconnected(data.context.client)

        assert (
            data.context.server.id not in upstream_destination_binding.binding_snapshot_for_tests()
        )

    @pytest.mark.parametrize("sni", ["anything.com", None])
    def test_invalid_registered_sandbox_allows_mitm(self, tmp_path, make_tls_data, mitm_ctx, sni):
        registry_file = tmp_path / "registry.json"
        registry_file.write_text(
            json.dumps({"sandboxes": {"10.200.0.9": "broken"}, "updatedAt": 0})
        )
        data = make_tls_data(client_ip="10.200.0.9", sni=sni)

        with mitm_ctx(registry_path=str(registry_file), api_url="https://api.okou.ai"):
            mitm_addon.tls_clienthello(data)

        assert data.ignore_connection is False

    @pytest.mark.parametrize("sni", ["anything.com", None])
    def test_registry_unavailable_does_not_ignore_connection(
        self, registry_file, make_tls_data, mitm_ctx, sni
    ):
        registry.load_registry(str(registry_file))
        registry_file.unlink()
        data = make_tls_data(client_ip="10.200.0.1", sni=sni)

        with mitm_ctx(registry_path=str(registry_file), api_url="https://api.okou.ai"):
            mitm_addon.tls_clienthello(data)

        assert data.ignore_connection is False
