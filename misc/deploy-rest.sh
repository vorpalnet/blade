#!/usr/bin/env bash
#
# deploy-rest.sh — deploy/undeploy/status via the WebLogic REST Management API
# over plain HTTPS. This is the tunnel-free remote engine: it talks to the same
# endpoint the WebLogic Remote Console uses (/management/weblogic/latest), so it
# rides the admin server's HTTPS listener (or an nginx in front of it) with no
# t3 port, no SSH tunnel, and no WLS HTTP-tunneling. deploy.sh selects it
# automatically when wls.adminurl is http(s); the wlst engine still serves
# on-admin-box deploys.
#
# Contract (env), matching misc/deploy-wls.sh:
#   WLS_ADMINURL  https://host[:port]   (no /management suffix, no t3)
#   WLS_USER WLS_PASSWORD               basic auth (password is plaintext here)
#   WLS_ACTION    deploy|undeploy|status|start|stop
#   WLS_NAME      deployment name
#   WLS_SOURCE    artifact path (deploy)
#   WLS_TARGETS   comma-separated WebLogic target NAMES (deploy)
#   WLS_LIBRARY   true → shared library, else application
#   WLS_INSECURE  true → skip TLS verify;  WLS_CACERT → PEM to verify against
# Exit: 0 ok, 3 could-not-connect (so a batch aborts), else 1.
set -u

BASE="${WLS_ADMINURL%/}/management/weblogic/latest"
ACTION="${WLS_ACTION:-status}"
NAME="${WLS_NAME:-}"
SOURCE="${WLS_SOURCE:-}"
TARGETS="${WLS_TARGETS:-}"
LIBRARY="${WLS_LIBRARY:-false}"
RES="appDeployments"; [ "$LIBRARY" = true ] && RES="libraries"

# Credentials go in a mode-600 config file, never on the command line (argv is
# world-readable via ps) nor in any echoed output.
cfg=$(mktemp "${TMPDIR:-/tmp}/blade-rest.XXXXXX")
body=$(mktemp "${TMPDIR:-/tmp}/blade-rest-body.XXXXXX")
trap 'rm -f "$cfg" "$body"' EXIT
umask 077
printf 'user = "%s:%s"\n' "$WLS_USER" "$WLS_PASSWORD" > "$cfg"

TLS=(); [ "${WLS_INSECURE:-}" = true ] && TLS=(-k)
[ -n "${WLS_CACERT:-}" ] && TLS=(--cacert "$WLS_CACERT")

# curl → prints HTTP code, leaves the response in $body. code 000 = no connect.
req() {
    curl -s ${TLS[@]+"${TLS[@]}"} -K "$cfg" -H 'X-Requested-By: blade-deploy' -H 'Accept: application/json' \
        --max-time 600 -o "$body" -w '%{http_code}' "$@"
}

# A deployment job response is a success unless a target actually failed. On this
# rig engine1/engine2 are down, so the operation is "deferred" for them and
# succeeds on engine0 — deferred is NOT failure; a non-empty failedTargets is.
job_failed() {
    grep -q '"progress"[[:space:]]*:[[:space:]]*"failed"' "$body" && return 0
    grep -Eq '"failedTargets"[[:space:]]*:[[:space:]]*\[[^]]*"[^]]*\]' "$body" && return 0
    return 1
}

# The REST API keeps every finished deployment job as a progress object and, at
# MAX_PROGRESS of them, refuses the next with HTTP 400 "Max count reached". The
# refusal is not harmless on a redeploy: seen on ashburn 2026-09-27, eighteen
# existing applications were REMOVED and never put back, taking the admin tier
# down. So count first, and refuse before WebLogic can. Nothing here clears them;
# that is an operator's call (Remote Console, or a restart of the AdminServer).
MAX_PROGRESS=20
refuse_if_full() {
    local c n
    c=$(req "$BASE/domainRuntime/deploymentManager/deploymentProgressObjects?fields=name&links=none")
    [ "$c" = 200 ] || return 0
    n=$(grep -o '"name"' "$body" | wc -l | tr -d ' ')
    if [ "$n" -ge "$MAX_PROGRESS" ]; then
        echo "  REFUSED: the AdminServer holds $n finished deployment jobs (its REST limit is $MAX_PROGRESS)." >&2
        echo "  A deploy now is refused, and a redeploy would remove $NAME without putting it back." >&2
        echo "  Clear them, or deploy on the admin box with the wlst engine (BLADE_DEPLOY_ENGINE=wlst)." >&2
        exit 1
    fi
}

print_messages() {  # concise: the last few distinct deploy messages + any failure detail
    # JSON escapes embedded quotes as \" — swap to a placeholder so a message
    # (which itself contains "quoted" words) can be grabbed whole, then restore.
    sed 's/\\"/@/g' "$body" | grep -oE '\[Deployer:[0-9]+\][^"]*' | sed 's/@/"/g' \
        | awk '!seen[$0]++' | tail -4 | sed 's/^/    /'
    grep -oE '"detail"[[:space:]]*:[[:space:]]*"[^"]*"' "$body" \
        | sed -E 's/.*"detail"[^"]*"([^"]*)".*/    \1/'
}

# A library's identity as WebLogic names a deployed version (Name#Spec@Impl), read
# from the WAR's manifest, and the contents digest the build wrote (libs/shared).
# The same rules as deploy-wls.sh: each build is its own version and goes in
# beside the deployed ones, a version or contents already deployed is skipped,
# and the newest KEEP versions stay.
LIB_ID=""; LIB_DIGEST=""
if [ "$LIBRARY" = true ] && [ -f "$SOURCE" ]; then
    _mf="$(unzip -p "$SOURCE" META-INF/MANIFEST.MF 2>/dev/null | tr -d '\r')"
    _ext="$(printf  '%s' "$_mf" | sed -n 's/^Extension-Name:[[:space:]]*//p'        | head -1)"
    _spec="$(printf '%s' "$_mf" | sed -n 's/^Specification-Version:[[:space:]]*//p'  | head -1)"
    _impl="$(printf '%s' "$_mf" | sed -n 's/^Implementation-Version:[[:space:]]*//p' | head -1)"
    if [ -n "$_ext" ]; then
        LIB_ID="$_ext${_spec:+#$_spec}${_impl:+@$_impl}"
        LIB_IMPL="$_impl"
    fi
    LIB_DIGEST="$(unzip -p "$SOURCE" META-INF/blade-shared.digest 2>/dev/null | tr -cd '0-9a-f')"
fi
KEEP=2

# A library identity in a REST path: # and @ escaped.
lib_path() { local x="${1//#/%23}"; printf '%s' "${x//@/%40}"; }

# The deployed versions of library $NAME, one per line: "<name> <notes>", from
# the pretty JSON the list returns (notes before name in each item).
lib_versions() {
    req "$BASE/edit/libraries?fields=name,notes&links=none" >/dev/null
    awk -F'"' -v base="$NAME" '
        /"notes":/ { nt = ($0 ~ /null/) ? "" : $4; next }
        /"name":/  { n = $4; b = n; sub(/#.*/, "", b); if (b == base) print n " " nt; nt = "" }
    ' "$body"
}

# The newest version first, by Implementation-Version (WebLogic compares them as numbers).
newest_first() { awk '{ i = $1; sub(/.*@/, "", i); print i " " $1 }' | sort -V -r | awk '{ print $2 }'; }

# A deployed library's targets as edit-tree identities, the way the create body takes them.
lib_targets() {
    req "$BASE/edit/libraries/$(lib_path "$1")?fields=targets&links=none" >/dev/null
    awk -F'"' '
        /"identity"/ { want = 2; k = ""; next }
        want == 2 && NF >= 3 { k = $2; want = 1; next }
        want == 1 && NF >= 3 { out = out (out == "" ? "" : ",") "{\"identity\":[\"" k "\",\"" $2 "\"]}"; want = 0 }
        END { printf "[%s]", out }
    ' "$body"
}

# A version already deployed may lack the target this deploy names: the first
# deploy of a build targets one place, and the next deploys of the same build find
# it unchanged. Add the missing targets, so every target runs the build.
add_lib_targets() {
    [ -n "$TARGETS" ] || return 0
    local have all code
    have=$(lib_targets "$1" | grep -o '{"identity":\[[^]]*\]}' | sort -u)
    all=$( { printf '%s\n' "$have"; target_identities | grep -o '{"identity":\[[^]]*\]}'; } | awk 'NF' | sort -u)
    [ "$(printf '%s\n' "$all" | awk 'NF' | wc -l)" -gt "$(printf '%s\n' "$have" | awk 'NF' | wc -l)" ] || return 0
    code=$(req -H 'Content-Type: application/json' -d "{\"targets\":[$(printf '%s\n' "$all" | paste -sd, -)]}" \
               -X POST "$BASE/edit/libraries/$(lib_path "$1")")
    if [ "$code" -lt 400 ] && ! job_failed; then echo "  targeted library $1 -> $TARGETS"
    else echo "  could not add $TARGETS to library $1 (HTTP $code)" >&2; print_messages >&2; exit 1; fi
}

deploy_library() {
    [ -n "$LIB_ID" ] || { echo "  $SOURCE has no Extension-Name in its manifest" >&2; exit 1; }
    local versions same held tg code old
    versions=$(lib_versions)
    same=$(printf '%s\n' "$versions" | awk -v id="$LIB_ID" '$1 == id')
    if [ -n "$same" ]; then
        held=$(printf '%s' "$same" | awk '{ print $2 }'); held="${held#digest=}"
        if [ -n "$LIB_DIGEST" ] && [ -n "$held" ] && [ "$held" != "$LIB_DIGEST" ]; then
            echo "  $LIB_ID is deployed with different contents; rebuild and deploy again" >&2; exit 1
        fi
        echo "  $LIB_ID is already deployed"; add_lib_targets "$LIB_ID"; exit 0
    fi
    if [ -n "$LIB_DIGEST" ]; then
        same=$(printf '%s\n' "$versions" | awk -v d="digest=$LIB_DIGEST" '$2 == d { print $1; exit }')
        [ -n "$same" ] && { echo "  $same holds the same contents as $LIB_ID (not deploying)"; add_lib_targets "$same"; exit 0; }
    fi
    refuse_if_full
    # Without a target the new version takes the newest deployed version's targets.
    if [ -n "$TARGETS" ]; then
        tg=$(target_identities)
    else
        old=$(printf '%s\n' "$versions" | awk 'NF' | newest_first | head -1)
        tg="[]"; [ -n "$old" ] && tg=$(lib_targets "$old")
    fi
    # The upload is named for its version. WebLogic stores a REST upload under the
    # file name the request gives it, so a plain blade-shared-3.war is one file
    # every version shares: each deploy overwrote the source of the versions
    # before it, and a server that started after that refused them all.
    code=$(req -F "model={\"name\":\"$NAME\",\"targets\":$tg};type=application/json" \
               -F "sourcePath=@${SOURCE};filename=${NAME}-${LIB_IMPL:-${LIB_ID##*@}}.war" -X POST "$BASE/edit/libraries")
    [ "$code" = 000 ] && { echo "  could not connect to $WLS_ADMINURL" >&2; exit 3; }
    if [ "$code" -ge 400 ] || job_failed; then echo "  deploy $LIB_ID failed (HTTP $code)" >&2; print_messages >&2; exit 1; fi
    echo "  deployed library $LIB_ID (apps bind to it when next deployed)"; print_messages
    if [ -n "$LIB_DIGEST" ]; then
        code=$(req -H 'Content-Type: application/json' -d "{\"notes\":\"digest=$LIB_DIGEST\"}" \
                   -X POST "$BASE/edit/libraries/$(lib_path "$LIB_ID")")
        [ "$code" -lt 400 ] || echo "  could not record the contents digest on $LIB_ID (HTTP $code)" >&2
    fi
    # Keep the newest KEEP versions for rollback; undeploy the older ones no
    # application references. WebLogic refuses a referenced one, which is the
    # guard: it stays until its applications move on.
    local older; older=$(lib_versions | awk 'NF' | newest_first | tail -n +$((KEEP + 1)))
    for old in $older; do
        [ "$old" = "$LIB_ID" ] && continue
        code=$(req -X DELETE "$BASE/edit/libraries/$(lib_path "$old")")
        if [ "$code" -lt 400 ] && ! job_failed; then echo "  pruned library $old"; else echo "  kept library $old (still referenced)"; fi
    done
    exit 0
}

# Map a target NAME to its edit-tree identity (clusters vs servers): /edit/clusters/<n> is 200 for a cluster.
target_identities() {
    local out="" t code
    IFS=',' read -ra names <<< "$TARGETS"
    for t in ${names[@]+"${names[@]}"}; do
        t="${t// /}"; [ -n "$t" ] || continue
        code=$(req "$BASE/edit/clusters/$t?fields=name&links=none")
        local kind="servers"; [ "$code" = 200 ] && kind="clusters"
        out="${out:+$out,}{\"identity\":[\"$kind\",\"$t\"]}"
    done
    printf '[%s]' "$out"
}

case "$ACTION" in
  status)
    # Emit the same machine-readable listing the wlst/maven engines do, so the
    # deploy.sh EAR/loose-WAR collision pre-check can read it:
    #   [app] <name> @ <csv targets>   [lib] <name>   then the DEPLOY_OK sentinel.
    code=$(req "$BASE/edit/appDeployments?fields=name,targets&links=none")
    [ "$code" = 000 ] && { echo "  could not connect to $WLS_ADMINURL" >&2; exit 3; }
    if [ "$code" != 200 ]; then echo "  status query failed (HTTP $code)" >&2; print_messages >&2; exit 1; fi
    # In the pretty JSON, a target is the quoted line right after "clusters"/"servers".
    awk -F'"' '
        /"name":/ { if (nm!="") print "  [app] " nm " @ " tg; nm=$4; tg=""; next }
        ($2=="clusters" || $2=="servers") && $0 !~ /:/ { want=1; next }
        want==1 { tg=(tg==""?$2:tg","$2); want=0; next }
        END { if (nm!="") print "  [app] " nm " @ " tg }
    ' "$body"
    if [ "$(req "$BASE/edit/libraries?fields=name&links=none")" = 200 ]; then
        awk -F'"' '/"name":/ { print "  [lib] " $4 }' "$body"
    fi
    echo "DEPLOY_OK"
    exit 0 ;;

  undeploy)
    # A library is undeployed by version: the one the given WAR's manifest names.
    [ -n "$LIB_ID" ] && NAME=$(lib_path "$LIB_ID")
    code=$(req -X DELETE "$BASE/edit/$RES/$NAME")
    [ "$code" = 000 ] && { echo "  could not connect to $WLS_ADMINURL" >&2; exit 3; }
    if [ "$code" -ge 400 ] || job_failed; then echo "  undeploy $NAME failed (HTTP $code)" >&2; print_messages >&2; exit 1; fi
    echo "  undeployed $NAME"; exit 0 ;;

  deploy)
    [ -f "$SOURCE" ] || { echo "  source not found: $SOURCE" >&2; exit 1; }
    [ "$LIBRARY" = true ] && deploy_library
    refuse_if_full
    # exists → redeploy (keeps targets); else create with the requested targets.
    code=$(req "$BASE/edit/$RES/$NAME?fields=name&links=none")
    [ "$code" = 000 ] && { echo "  could not connect to $WLS_ADMINURL" >&2; exit 3; }
    if [ "$code" = 200 ]; then
        code=$(req -F "model={\"name\":\"$NAME\"};type=application/json" -F "sourcePath=@${SOURCE}" \
                   -X POST "$BASE/edit/$RES/$NAME/redeploy")
        verb="redeployed"
    else
        local_targets=$(target_identities)
        code=$(req -F "model={\"name\":\"$NAME\",\"targets\":$local_targets};type=application/json" \
                   -F "sourcePath=@${SOURCE}" -X POST "$BASE/edit/$RES")
        verb="deployed"
    fi
    [ "$code" = 000 ] && { echo "  could not connect to $WLS_ADMINURL" >&2; exit 3; }
    if [ "$code" -ge 400 ] || job_failed; then echo "  deploy $NAME failed (HTTP $code)" >&2; print_messages >&2; exit 1; fi
    echo "  $verb $NAME${TARGETS:+ -> $TARGETS}"; print_messages; exit 0 ;;

  start|stop)
    code=$(req -X POST "$BASE/edit/$RES/$NAME/$ACTION")
    [ "$code" = 000 ] && { echo "  could not connect to $WLS_ADMINURL" >&2; exit 3; }
    if [ "$code" -ge 400 ] || job_failed; then echo "  $ACTION $NAME failed (HTTP $code)" >&2; print_messages >&2; exit 1; fi
    echo "  ${ACTION}ed $NAME"; exit 0 ;;

  *) echo "  unknown action: $ACTION" >&2; exit 1 ;;
esac
