ALTER TABLE "org_custom_connector_oauth_configs" DROP CONSTRAINT "chk_org_custom_connector_oauth_configs_token_auth_method";--> statement-breakpoint
ALTER TABLE "org_custom_connector_oauth_configs" ALTER COLUMN "encrypted_client_secret" DROP NOT NULL;--> statement-breakpoint
ALTER TABLE "org_custom_connector_oauth_configs" ADD CONSTRAINT "chk_org_custom_connector_oauth_configs_token_auth_method" CHECK ((
          (
            "org_custom_connector_oauth_configs"."token_endpoint_auth_method" = 'none'
            AND "org_custom_connector_oauth_configs"."encrypted_client_secret" IS NULL
            AND "org_custom_connector_oauth_configs"."pkce_method" = 'S256'
          ) OR (
            "org_custom_connector_oauth_configs"."token_endpoint_auth_method" IN (
              'client_secret_basic',
              'client_secret_post'
            )
            AND "org_custom_connector_oauth_configs"."encrypted_client_secret" IS NOT NULL
          )
        ));