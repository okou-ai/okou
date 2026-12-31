ALTER TABLE "org_custom_connector_oauth_configs" DROP CONSTRAINT "chk_org_custom_connector_oauth_configs_provider_adapter";--> statement-breakpoint
ALTER TABLE "org_custom_connector_oauth_configs" DROP CONSTRAINT "chk_org_custom_connector_oauth_configs_token_auth_method";--> statement-breakpoint
ALTER TABLE "org_custom_connector_oauth_configs" ADD CONSTRAINT "chk_org_custom_connector_oauth_configs_provider_adapter" CHECK ("org_custom_connector_oauth_configs"."provider_adapter" IN ('standard', 'feishu', 'teams'));--> statement-breakpoint
ALTER TABLE "org_custom_connector_oauth_configs" ADD CONSTRAINT "chk_org_custom_connector_oauth_configs_token_auth_method" CHECK ((
          CASE WHEN "org_custom_connector_oauth_configs"."provider_adapter" = 'teams' THEN
            "org_custom_connector_oauth_configs"."token_endpoint_auth_method" = 'client_secret_post'
            AND "org_custom_connector_oauth_configs"."encrypted_client_secret" IS NULL
          ELSE (
            "org_custom_connector_oauth_configs"."token_endpoint_auth_method" = 'none'
            AND "org_custom_connector_oauth_configs"."encrypted_client_secret" IS NULL
            AND "org_custom_connector_oauth_configs"."pkce_method" = 'S256'
          ) OR (
            "org_custom_connector_oauth_configs"."token_endpoint_auth_method" IN (
              'client_secret_basic',
              'client_secret_post'
            )
            AND "org_custom_connector_oauth_configs"."encrypted_client_secret" IS NOT NULL
          ) END
        ));