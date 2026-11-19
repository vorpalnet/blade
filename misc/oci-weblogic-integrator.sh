#!/usr/bin/env bash
# oci-weblogic-integrator.sh - let WebLogic look up an OCI IAM identity domain's
# users and groups.
#
#   misc/oci-weblogic-integrator.sh <env> <domain-url>
#
#   misc/oci-weblogic-integrator.sh staging \
#       https://idcs-0123456789abcdef0123456789abcdef.identity.oraclecloud.com
#
# Runs with the OCI CLI's own identity (~/.oci/config), which must be an
# administrator of the identity domain. Nothing here touches the servers.
#
# WebLogic's Oracle Identity Cloud Integrator provider puts identity-domain
# users in the realm: their password works on the WebLogic login, and their
# identity-domain groups become realm groups, which is what WebLogic's roles
# and the applications' externally defined roles are held by. A SAML sign-in
# names only the user; the groups come from this provider. To read them it
# needs a client of its own:
#
# 1. A confidential application with the client_credentials grant only. It
#    signs nobody in; it is a service account for the lookups.
# 2. The identity domain's "Authenticator Client" administrator role on that
#    application, the least role that may read users and groups and check a
#    password.
#
# Writes host, tenant, clientId and clientSecret to
# ~/.blade/<env>/weblogic-integrator.properties (mode 600), which
# `./install.sh <env> sso` reads on the admin host; copy it there if this ran
# elsewhere. Prints neither the client id nor the secret. BLADE_APP_NAME
# overrides the application's name (default blade-<env>-weblogic-integrator).
#
# Re-runnable: each step looks before it creates.
set -euo pipefail

ENV_NAME="${1:?usage: $0 <env> <domain-url>}"
DOMAIN="${2:?usage: $0 <env> <domain-url>}"
DOMAIN="${DOMAIN%/}"
APP="${BLADE_APP_NAME:-blade-${ENV_NAME}-weblogic-integrator}"
OUT="${BLADE_HOME:-$HOME/.blade}/${ENV_NAME}/weblogic-integrator.properties"
OCI=(oci identity-domains)

command -v oci >/dev/null || { echo "the OCI CLI is not installed" >&2; exit 1; }

# The role's id differs between domains; its name and owning app do not.
ROLE_ID=$("${OCI[@]}" app-roles list --endpoint "$DOMAIN" --all \
    --filter 'displayName eq "Authenticator Client" and app.value eq "IDCSAppId"' \
    --query 'data.resources[0].id' --raw-output)
case "$ROLE_ID" in ""|null|None) echo "no Authenticator Client role in ${DOMAIN}" >&2; exit 1 ;; esac

APP_ID=$("${OCI[@]}" apps list --endpoint "$DOMAIN" --all --filter "displayName eq \"${APP}\"" \
    --query 'data.resources[0].id' --raw-output 2>/dev/null || true)
case "$APP_ID" in
    ""|null|None)
        echo "# creating ${APP}"
        APP_ID=$("${OCI[@]}" app create --endpoint "$DOMAIN" \
            --schemas '["urn:ietf:params:scim:schemas:oracle:idcs:App"]' \
            --display-name "$APP" \
            --description "BLADE ${ENV_NAME}: WebLogic realm provider, looks up users and groups" \
            --based-on-template '{"value":"CustomWebAppTemplateId"}' \
            --is-o-auth-client true --client-type confidential \
            --allowed-grants '["client_credentials"]' --active true \
            --query 'data.id' --raw-output) ;;
    *) echo "# ${APP} exists" ;;
esac
"${OCI[@]}" app-status-changer put --endpoint "$DOMAIN" --app-status-changer-id "$APP_ID" \
    --schemas '["urn:ietf:params:scim:schemas:oracle:idcs:AppStatusChanger"]' --active true --force >/dev/null

if "${OCI[@]}" grants list --endpoint "$DOMAIN" --all \
    --filter "grantee.value eq \"${APP_ID}\" and entitlement.attributeValue eq \"${ROLE_ID}\"" \
    --query 'data.resources[0].id' --raw-output 2>/dev/null | grep -qv -e '^$' -e null -e None; then
    echo "# Authenticator Client already granted"
else
    echo "# granting Authenticator Client"
    "${OCI[@]}" grant create --endpoint "$DOMAIN" \
        --schemas '["urn:ietf:params:scim:schemas:oracle:idcs:Grant"]' \
        --grant-mechanism ADMINISTRATOR_TO_APP \
        --grantee "{\"type\":\"App\",\"value\":\"${APP_ID}\"}" \
        --app '{"value":"IDCSAppId"}' \
        --entitlement "{\"attributeName\":\"appRoles\",\"attributeValue\":\"${ROLE_ID}\"}" >/dev/null
fi

CLIENT_ID=$("${OCI[@]}" app get --endpoint "$DOMAIN" --app-id "$APP_ID" --query 'data.name' --raw-output)
CLIENT_SECRET=$("${OCI[@]}" app get --endpoint "$DOMAIN" --app-id "$APP_ID" --attributes clientSecret \
    --query 'data."client-secret"' --raw-output)
# https://idcs-<tenant>.identity.oraclecloud.com -> tenant idcs-<tenant>, host identity.oraclecloud.com
HOSTPART="${DOMAIN#https://}"; HOSTPART="${HOSTPART%%/*}"
mkdir -p "$(dirname "$OUT")"
umask 077
printf 'host=%s\ntenant=%s\nclientId=%s\nclientSecret=%s\n' \
    "${HOSTPART#*.}" "${HOSTPART%%.*}" "$CLIENT_ID" "$CLIENT_SECRET" > "$OUT"
chmod 600 "$OUT"
echo "# wrote ${OUT} (client id and secret, mode 600)"
