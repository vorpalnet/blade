#!/usr/bin/env bash
# ============================================================================
# deploy.sh - Deploy a BLADE profile, or ONE named artifact, to WebLogic.
#
# Two modes. Name a <file> and a target and deploy.sh does exactly that, nothing
# else — no tier magic, the placement is yours. Name no <file> and it acts on the
# WHOLE profile: the shared library, then each tier as its EAR or loose WARs per
# the profile's ear.<tier> flags, in dependency order (what build.sh built).
#
# Usage:
#   ./deploy.sh <env> [action]                 whole profile (deploy everything)
#   ./deploy.sh <env> <file> [target] [action] [options]   one named artifact
#
# With no <file>, deploy.sh acts on EVERYTHING the profile builds, in dependency
# order (shared library, then each tier as its EAR or loose WARs per ear.<tier>,
# see --all) — the symmetry with 'build.sh <env>'. Name a <file> to act on one.
#
# <env>   ~/.blade/<env>.conf (or a path to a conf). Connection + secrets:
#         wls.adminurl, wls.user, admin.password (ENC), optional wls.target.
#         (Deploy shape — EAR vs loose WARs per tier — is read from the DIST
#         itself: a tier's blade-<tier>.ear present in the build means EAR.)
# <file>  the exact artifact to deploy: a path, or a bare filename found in the
#         newest dist/<ver>/ tree (searched across lib/ admin/ services/ test/
#         proto/ and the root). e.g. blade-admin.ear, gateway.war, blade-services.ear
# target  the WebLogic target (server or cluster name). If omitted, wls.target
#         from the conf is used; with neither, deploy.sh asks for one.
# action  deploy (default) | undeploy | status | start | stop
#         start/stop act on an already-deployed app (startApplication /
#         stopApplication) — for an app the container left PREPARED, not ACTIVE.
#
# Options:
#   --all            act on the whole profile (implied when no <file> is given)
#   --library        deploy/undeploy <file> as a WebLogic shared library
#   --approuter      copy <file> into approuter.dir on THIS host (the FSMAR
#                    mechanic) instead of a WebLogic deploy — no target, no WLS
#   --agent          copy <file> (blade-agent.jar) into agent.dir on THIS host,
#                    default <domain>/agent beside approuter.dir. install.sh's
#                    domain copy carries it to each engine host it provisions;
#                    servers load it from their start arguments (-javaagent)
#   --domain-lib     copy <file> (blade-overload.jar) into the domain's lib/ on
#                    THIS host (domain.lib.dir, default <domain>/lib beside
#                    approuter.dir); every server reads it at start (restart)
#   --name NAME      deployment name (default: filename without extension)
#   --build VER      take <file> from dist/<VER>/ instead of the newest build
#   --dry-run        print what would run; change nothing
#   --force          skip the EAR/loose-WAR collision pre-check (see below)
#
# Collision guard: a tier ships BOTH ways — the whole-tier EAR (blade-admin.ear)
# AND its loose member WARs (dist/admin/*.war). Deploying both to the SAME target
# collides their context roots and drops the tier into ADMIN mode (engines never
# reach RUNNING). Before a single EAR- or member-WAR deploy, deploy.sh queries the
# domain and refuses if the other representation is already on an overlapping
# target. --force overrides it; a status query that can't run degrades to a warning.
#
# Password priority (highest wins):
#   1. BLADE_WLS_PASSWORD environment variable
#   2. admin.password in the conf (ENC(...) wrapped)
#   3. Interactive prompt (read -s), with offer to save
#
# Examples:
#   ./deploy.sh staging                          # deploy everything in the profile
#   ./deploy.sh staging status                   # what's deployed
#   ./deploy.sh staging undeploy                 # undeploy everything
#   ./deploy.sh production blade-admin.ear AdminServer
#   ./deploy.sh production gateway.war cluster1
#   ./deploy.sh production blade-services.ear cluster1
#   ./deploy.sh production blade-shared-3.war cluster1 --library
#   ./deploy.sh production blade-fsmar.jar --approuter
#   ./deploy.sh production blade-agent.jar --agent
#   ./deploy.sh production blade-overload.jar --domain-lib
#   ./deploy.sh production gateway.war cluster1 undeploy
#   ./deploy.sh production ./dist/3.0.6-908/admin/blade-portal.war AdminServer --dry-run
# ============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROFILES_DIR="${SCRIPT_DIR}/build-profiles"
DEPLOY_DIR="${PROFILES_DIR}/deploy"

# The WebLogic Maven plugin coordinate. The VERSION must match the running
# server's WebLogic version (OCCAS 8.1 -> 14.1.1, OCCAS 8.2/8.3 -> 14.1.2); a
# mismatched plugin won't resolve from ~/.m2, since bootstrap.sh installs only
# the server's own version. Resolved once DIST_DIR is known:
#   1. wls.plugin.version in the deploy conf      (explicit override)
#   2. weblogic.version from the platform conf build.sh copied into dist/
#   3. WLS_PLUGIN_VERSION_DEFAULT below           (last-resort fallback + warn)
WLS_PLUGIN_ARTIFACT="com.oracle.weblogic:weblogic-maven-plugin"
# The plugin's real Maven coordinate is <weblogic.version>-0-0 (its jar descriptor
# carries the -0-0; the stripped 14.1.1 form is rejected by Maven 3.9+).
WLS_PLUGIN_VERSION_DEFAULT="14.1.1-0-0"
WLS_PLUGIN=""

# --- Colors (disabled if NO_COLOR set or not a tty) ---
if [ -z "${NO_COLOR:-}" ] && [ -t 1 ]; then
    C_RED=$'\033[31m'; C_GREEN=$'\033[32m'; C_YELLOW=$'\033[33m'
    C_BLUE=$'\033[34m'; C_DIM=$'\033[2m'; C_BOLD=$'\033[1m'; C_RESET=$'\033[0m'
else
    C_RED=""; C_GREEN=""; C_YELLOW=""; C_BLUE=""; C_DIM=""; C_BOLD=""; C_RESET=""
fi

log()  { printf '%s\n' "$*"; }
info() { printf '%s==>%s %s\n' "$C_BLUE" "$C_RESET" "$*"; }
ok()   { printf '%s\xe2\x9c\x93%s %s\n'   "$C_GREEN" "$C_RESET" "$*"; }
warn() { printf '%s\xe2\x9a\xa0%s %s\n'   "$C_YELLOW" "$C_RESET" "$*"; }
err()  { printf '%s\xe2\x9c\x97%s %s\n'   "$C_RED" "$C_RESET" "$*" >&2; }
die()  { err "$*"; exit 1; }

show_usage() {
    # Print the header comment block: everything between the top delimiter and the
    # closing one (so it never truncates when the header grows).
    awk 'NR>2 && /^# ={5,}/{exit} NR>2{sub(/^# ?/,""); print}' "${BASH_SOURCE[0]}"
    exit "${1:-0}"
}

# --- Parse args ---
# Positional after <env>: <file>, then an optional <target>, then an optional
# <action>. action is a closed set; target is "the remaining positional".
ENV_ARG=""
FILE_ARG=""
TARGET_ARG=""
ACTION="deploy"
MODE="app"          # app | library | approuter | agent | domainlib
NAME_OVERRIDE=""
BUILD_VER=""
DRY_RUN=false
DEPLOY_ALL=false
FORCE=false

POSITIONAL=()
while [ $# -gt 0 ]; do
    case "$1" in
        -h|--help)   show_usage 0 ;;
        --library)   MODE="library" ;;
        --approuter) MODE="approuter" ;;
        --agent)     MODE="agent" ;;
        --domain-lib) MODE="domainlib" ;;
        --name)      shift; NAME_OVERRIDE="${1:-}"; [ -n "$NAME_OVERRIDE" ] || die "--name requires an argument" ;;
        --name=*)    NAME_OVERRIDE="${1#--name=}" ;;
        --build)     shift; BUILD_VER="${1:-}"; [ -n "$BUILD_VER" ] || die "--build requires a version argument" ;;
        --build=*)   BUILD_VER="${1#--build=}" ;;
        --dry-run)   DRY_RUN=true ;;
        --all)       DEPLOY_ALL=true ;;
        --force)     FORCE=true ;;
        -*)          die "Unknown option: $1" ;;
        *)           POSITIONAL+=("$1") ;;
    esac
    shift
done

[ ${#POSITIONAL[@]} -ge 1 ] || { err "Environment required."; show_usage 1; }
ENV_ARG="${POSITIONAL[0]}"
# The file is required for a deploy, but the check is DEFERRED: a missing profile
# is built first, and 'deploy.sh <env>' with no file acts on the whole profile.
FILE_ARG="${POSITIONAL[1]:-}"
# 'deploy.sh <env> <action>' with no file: the 2nd positional is the ACTION, not a
# filename (artifacts always carry a .war/.ear/.jar extension, so a bare
# deploy/undeploy/status is never a file). Whole-profile deploy/undeploy/status.
case "$FILE_ARG" in
    deploy|undeploy|status|start|stop) ACTION="$FILE_ARG"; FILE_ARG="" ;;
esac

# Remaining positionals: an action keyword sets ACTION, anything else is target.
for i in "${!POSITIONAL[@]}"; do
    [ "$i" -le 1 ] && continue
    case "${POSITIONAL[$i]}" in
        deploy|undeploy|status|start|stop) ACTION="${POSITIONAL[$i]}" ;;
        *) [ -z "$TARGET_ARG" ] && TARGET_ARG="${POSITIONAL[$i]}" \
             || die "Unexpected argument: '${POSITIONAL[$i]}'" ;;
    esac
done
# With --all there is no <file>, so a lone action keyword lands in FILE_ARG (the
# second positional). Reassign it to ACTION so 'deploy.sh <env> --all undeploy' works.
if [ "$DEPLOY_ALL" = true ]; then
    case "$FILE_ARG" in deploy|undeploy|status|start|stop) ACTION="$FILE_ARG"; FILE_ARG="" ;; esac
fi

# --- Resolve <env> to its ONE config file (path or name). Config + secrets live
# together in ~/.blade/<env>/profile.conf; the build-profiles/deploy path is a
# fallback. blade_profile_conf migrates a legacy ~/.blade/<env>.conf in place. ---
BLADE_HOME="${BLADE_HOME:-$HOME/.blade}"
# shellcheck source=misc/blade-paths.sh
. "${SCRIPT_DIR}/misc/blade-paths.sh"
# shellcheck source=misc/blade-profile.sh
. "${SCRIPT_DIR}/misc/blade-profile.sh"
if [ -f "$ENV_ARG" ]; then
    CONF_FILE="$ENV_ARG"
    ENV_NAME="$(blade_name_for_conf "$ENV_ARG")"
else
    ENV_NAME="$ENV_ARG"
    CONF_FILE="$(blade_profile_conf "$ENV_NAME")"
    [ -f "$CONF_FILE" ] || CONF_FILE="${DEPLOY_DIR}/${ENV_NAME}.conf"
fi
SECRET_FILE="$CONF_FILE"

# --- Load non-secret properties ---
read_prop() {
    local file="$1" key="$2" v
    v="$({ grep "^${key}=" "$file" 2>/dev/null || true; } | head -1 | cut -d= -f2- | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')"
    case "$v" in ENC\(*\)) v="${v#ENC(}"; v="${v%)}" ;; esac   # secret: strip ENC() wrapper
    printf '%s' "$v"
}

# Build ~/.blade/<env>.conf interactively when the named env has no profile yet,
# collecting only what a deploy needs: admin URL, user, optional target + password,
# and the t3s trust. Mirrors install.sh's "name it and fill it in" step so a fresh
# server isn't a dead end -- and it writes the SAME keys install.sh does, so the
# installer and deploy share one profile. Sets BUILT_PROFILE=true on success.
build_profile() {
    # A new profile is always a bare NAME landing in ~/.blade, never a path (and
    # never inside the repo, where a secret must not go).
    case "$ENV_NAME" in */*) die "To create a profile, give a NAME (e.g. 'production'), not a path." ;; esac
    mkdir -p "$BLADE_HOME"; chmod 700 "$BLADE_HOME" 2>/dev/null || true
    CONF_FILE="${BLADE_HOME}/${ENV_NAME}.conf"; SECRET_FILE="$CONF_FILE"

    local existing=() n
    while IFS= read -r n; do [ -n "$n" ] && existing+=("$n"); done < <(blade_list_profiles)
    log ""
    warn "No deploy profile '${ENV_NAME}'."
    [ "${#existing[@]}" -gt 0 ] && log "  existing profiles: ${existing[*]}"
    printf 'Create it now? [Y/n] '; local yn; read -r yn
    case "$yn" in [Nn]*) die "Aborted — no profile created." ;; esac

    # Admin URL, assembled from host + TLS choice + port so the user never has to
    # remember the t3s scheme or the default ports.
    local host tls scheme port p
    printf '  AdminServer host (name or IP): '; read -r host
    [ -n "$host" ] || die "host is required."
    printf '  Use TLS (t3s)? [Y/n] '; read -r tls
    case "$tls" in [Nn]*) scheme=t3; port=7001 ;; *) scheme=t3s; port=7002 ;; esac
    printf '  Admin port [%s]: ' "$port"; read -r p; [ -n "$p" ] && port="$p"
    local url="${scheme}://${host}:${port}"

    local user target
    printf '  Admin user [weblogic]: '; read -r user; user="${user:-weblogic}"
    printf '  Default target (server/cluster; blank = choose per deploy): '; read -r target

    ( umask 077; {
        printf '# BLADE deploy profile for %s (mode 600). Secrets are key=ENC(...).\n' "$ENV_NAME"
        printf 'wls.adminurl=%s\n' "$url"
        printf 'wls.user=%s\n' "$user"
        [ -n "$target" ] && printf 'wls.target=%s\n' "$target"
    } > "$CONF_FILE" )
    chmod 600 "$CONF_FILE"

    # Password now is optional — deploy.sh will prompt (and offer to save) at
    # deploy time if it isn't here.
    local sp pw
    printf '  Save the admin password now? [y/N] '; read -r sp
    if [[ "$sp" =~ ^[Yy]$ ]]; then
        printf '  WebLogic password for %s: ' "$user"; read -rs pw; printf '\n'
        [ -n "$pw" ] && { printf 'admin.password=ENC(%s)\n' "$pw" >> "$CONF_FILE"; ok "saved admin.password"; }
    fi

    # t3s needs a trust store for the BLADE CA. deploy.sh auto-uses
    # ~/.blade/<env>/blade-trust.p12 when present; otherwise let them point at one.
    if [ "$scheme" = t3s ]; then
        local tp="${BLADE_HOME}/${ENV_NAME}/blade-trust.p12" ts
        if [ -f "$tp" ]; then
            ok "t3s trust: ${tp} found (used automatically)."
        else
            warn "t3s trust: ${tp} not found."
            printf '  Path to a PKCS12 trust store (blank to skip): '; read -r ts; ts="${ts/#\~/$HOME}"
            if [ -n "$ts" ] && [ -f "$ts" ]; then
                printf 'wls.truststore=%s\n' "$ts" >> "$CONF_FILE"
            elif [ -n "$ts" ]; then
                warn "  ${ts} not found — left unset; a t3s deploy will fail until trust is configured."
            fi
        fi
    fi

    # Record the OCCAS home so the self-contained wlst deploy engine works from
    # this profile (auto-detected; without it deploy falls back to the Maven plugin).
    local oh="${MW_HOME:-}"
    [ -z "$oh" ] && [ -d /opt/oracle/occas/current ] && oh=/opt/oracle/occas/current
    [ -n "$oh" ] && printf 'oracle.home=%s\n' "$oh" >> "$CONF_FILE"

    ok "Wrote ${CONF_FILE}"
    BUILT_PROFILE=true
}

# No profile for this env yet -> build one instead of dying. deploy.sh is the
# app's deploy tool; a first run against a new server shouldn't dead-end.
BUILT_PROFILE=false
[ -f "$CONF_FILE" ] || build_profile

# 'deploy.sh <env>' with no file named deploys EVERYTHING in the profile — the
# common case, and the symmetry with 'build.sh <env>'. Name a <file> to deploy just
# one. A profile we just created is the exception: nothing is built yet, so point
# the way instead of deploying into an empty dist.
if [ -z "$FILE_ARG" ] && [ "$DEPLOY_ALL" = false ]; then
    if [ "$BUILT_PROFILE" = true ]; then
        log ""; ok "Profile '${ENV_NAME}' ready."
        log "Build then deploy:  ./build.sh ${ENV_NAME} && ./deploy.sh ${ENV_NAME}"
        exit 0
    fi
    DEPLOY_ALL=true   # bare 'deploy.sh <env> [action]' = whole-profile deploy/undeploy/status
fi

WLS_ADMINURL=$(read_prop   "$CONF_FILE" "wls.adminurl")
WLS_TRUSTSTORE=$(read_prop "$CONF_FILE" "wls.truststore"); WLS_TRUSTSTORE="${WLS_TRUSTSTORE/#\~/$HOME}"
WLS_TRUSTSTORE_TYPE=$(read_prop "$CONF_FILE" "wls.truststore.type"); WLS_TRUSTSTORE_TYPE="${WLS_TRUSTSTORE_TYPE:-PKCS12}"
WLS_USER=$(read_prop       "$CONF_FILE" "wls.user")
WLS_TARGET_DEFAULT=$(read_prop "$CONF_FILE" "wls.target")
APPROUTER_DIR=$(read_prop  "$CONF_FILE" "approuter.dir")
AGENT_DIR=$(read_prop      "$CONF_FILE" "agent.dir")
[ -z "$AGENT_DIR" ] && [ -n "$APPROUTER_DIR" ] && AGENT_DIR="$(dirname "$APPROUTER_DIR")/agent"
DOMAIN_LIB_DIR=$(read_prop "$CONF_FILE" "domain.lib.dir")
[ -z "$DOMAIN_LIB_DIR" ] && [ -n "$APPROUTER_DIR" ] && DOMAIN_LIB_DIR="$(dirname "$APPROUTER_DIR")/lib"
WLS_PLUGIN_VERSION=$(read_prop "$CONF_FILE" "wls.plugin.version")
WLS_INSECURE=$(read_prop "$CONF_FILE" "wls.insecure")          # rest engine: skip TLS verify
WLS_CACERT=$(read_prop "$CONF_FILE" "wls.cacert"); WLS_CACERT="${WLS_CACERT/#\~/$HOME}"  # rest engine: PEM to verify against

# Does this run talk to WebLogic? (approuter and agent are plain file copies — they do not.)
NEEDS_WLS=true
[ "$MODE" = "approuter" ] && NEEDS_WLS=false
[ "$MODE" = "agent" ] && NEEDS_WLS=false
[ "$MODE" = "domainlib" ] && NEEDS_WLS=false

if [ "$NEEDS_WLS" = true ]; then
    [ -n "$WLS_ADMINURL" ] || die "${CONF_FILE}: missing wls.adminurl"
    [ -n "$WLS_USER" ]     || die "${CONF_FILE}: missing wls.user"
fi

# --- Secret safeguards ---
check_secret_safety() {
    local f="$1"
    if ! git -C "$SCRIPT_DIR" check-ignore -q "$f" 2>/dev/null; then
        # Only a concern for files under the repo; a conf in ~/.blade is fine.
        case "$f" in "$SCRIPT_DIR"/*)
            err "REFUSING: ${f} is not gitignored. This file contains passwords."
            err "Fix .gitignore or build-profiles/deploy/.gitignore before proceeding."
            exit 1 ;;
        esac
    fi
}
check_secret_safety "$SECRET_FILE"

# --- Resolve password (env var > conf > interactive prompt) ---
WLS_PASSWORD=""
if [ "$NEEDS_WLS" = true ]; then
    if [ -n "${BLADE_WLS_PASSWORD:-}" ]; then
        WLS_PASSWORD="$BLADE_WLS_PASSWORD"
    elif [ -f "$SECRET_FILE" ]; then
        WLS_PASSWORD=$(read_prop "$SECRET_FILE" "admin.password")
    fi
    if [ -z "$WLS_PASSWORD" ] && [ "$DRY_RUN" = false ] && [ "$ACTION" != "status" ]; then
        printf 'WebLogic password for %s@%s: ' "$WLS_USER" "$WLS_ADMINURL"
        read -rs WLS_PASSWORD; printf '\n'
        [ -n "$WLS_PASSWORD" ] || die "No password provided."
        printf 'Save to %s? [y/N] ' "$SECRET_FILE"
        read -r save_choice
        if [[ "$save_choice" =~ ^[Yy]$ ]]; then
            printf 'admin.password=ENC(%s)\n' "$WLS_PASSWORD" >> "$SECRET_FILE"
            chmod 600 "$SECRET_FILE"
            ok "Saved admin.password to ${SECRET_FILE} (mode 600)"
            check_secret_safety "$SECRET_FILE"
        fi
    fi
fi

# --- t3s: SSL trust for the WebLogic Maven plugin's Deployer JVM ---
case "$WLS_ADMINURL" in
    t3s://*)
        if [ -z "$WLS_TRUSTSTORE" ]; then
            # Default cert store is ~/.blade/<env> (beside the config); certs.dir overrides.
            _cd="$(read_prop "$CONF_FILE" "certs.dir")"; _cd="${_cd/#\~/$HOME}"
            [ -z "$_cd" ] && _cd="${BLADE_HOME}/${ENV_NAME}"
            [ -f "${_cd}/blade-trust.p12" ] && { WLS_TRUSTSTORE="${_cd}/blade-trust.p12"; WLS_TRUSTSTORE_TYPE=PKCS12; }
        fi
        if [ -n "$WLS_TRUSTSTORE" ]; then
            [ -f "$WLS_TRUSTSTORE" ] || die "wls.truststore not found: ${WLS_TRUSTSTORE}"
            TRUST_PW="${BLADE_TRUST_PASSWORD:-${BLADE_STORE_PASSWORD:-}}"
            [ -z "$TRUST_PW" ] && [ -f "$SECRET_FILE" ] && TRUST_PW=$(read_prop "$SECRET_FILE" "tls.trust.passphrase")
            [ -z "$TRUST_PW" ] && [ -f "$SECRET_FILE" ] && TRUST_PW=$(read_prop "$SECRET_FILE" "store.password")
            export MAVEN_OPTS="${MAVEN_OPTS:-} -Dweblogic.security.TrustKeyStore=CustomTrust \
-Dweblogic.security.CustomTrustKeyStoreFileName=${WLS_TRUSTSTORE} \
-Dweblogic.security.CustomTrustKeyStoreType=${WLS_TRUSTSTORE_TYPE}${TRUST_PW:+ -Dweblogic.security.CustomTrustKeyStorePassPhrase=${TRUST_PW}}"
        else
            warn "t3s admin URL with no trust store — relying on the JVM default truststore (CA must be in cacerts)."
        fi
        ;;
esac

# --- Locate the dist directory (only needed when <file> is a bare name) ---
DIST_ROOT="${SCRIPT_DIR}/dist"
DIST_DIR=""
if [ -n "$BUILD_VER" ]; then
    DIST_DIR="${DIST_ROOT}/${BUILD_VER}"
    [ -d "$DIST_DIR" ] || die "dist/${BUILD_VER}/ not found."
elif [ -d "$DIST_ROOT" ]; then
    # A development build writes flat into dist/, holding the reserved tier subdirs
    # (lib/admin/services/test/proto) directly; a production build nests each release
    # in dist/<rev>-<build>/. Detect the flat tree by those tier subdirs — NOT by a
    # root *.ear/*.war, which a build with all its EAR tiers turned off does not
    # have (that heuristic then fell through and grabbed a tier folder like dist/test
    # as if it were the build). A release dir is named <rev>-<build>, never a tier
    # name, so this is unambiguous. Prefer the flat dev tree; else newest release.
    _flat=false
    for _t in lib admin services test proto; do
        [ -d "$DIST_ROOT/$_t" ] && { _flat=true; break; }
    done
    if [ "$_flat" = true ]; then
        DIST_DIR="$DIST_ROOT"
    else
        DIST_DIR=$(ls -1t "$DIST_ROOT" 2>/dev/null | while read -r d; do
            [ -d "$DIST_ROOT/$d" ] && echo "$DIST_ROOT/$d" && break
        done)
    fi
fi

# Tier-aware artifact search within the resolved dist tree. On the flat dev tree
# (DIST_DIR == dist/) search only the root + tier folders, so a bare filename can
# never match an artifact inside a prod dist/<rev>-<build>/ release; a versioned
# tree has no nested releases, so maxdepth 2 (root + tier subdirs) is right there.
find_in_dist() {   # $1 = -name pattern
    if [ "$DIST_DIR" = "$DIST_ROOT" ]; then
        find "$DIST_DIR" -maxdepth 1 -type f -name "$1" 2>/dev/null
        local t
        for t in lib admin services test proto; do
            [ -d "$DIST_DIR/$t" ] && find "$DIST_DIR/$t" -maxdepth 1 -type f -name "$1" 2>/dev/null
        done
    else
        find "$DIST_DIR" -maxdepth 2 -type f -name "$1" 2>/dev/null
    fi
}

# --- Deploy engine ---------------------------------------------------------
# wlst.sh (self-contained; runs on the admin box, which has no Maven) when an
# OCCAS home is resolvable; otherwise the WebLogic Maven plugin. The wlst engine
# is misc/deploy-wls.sh — the SAME one install.sh uses, so there is one deploy
# code path. Override with BLADE_DEPLOY_ENGINE=wlst|maven.
OCCAS_HOME="$(read_prop "$CONF_FILE" oracle.home)"
[ -z "$OCCAS_HOME" ] && [ -n "${MW_HOME:-}" ] && OCCAS_HOME="$MW_HOME"
[ -z "$OCCAS_HOME" ] && [ -d /opt/oracle/occas/current ] && OCCAS_HOME=/opt/oracle/occas/current
ENGINE="${BLADE_DEPLOY_ENGINE:-}"
if [ -z "$ENGINE" ]; then
    # An http(s) adminurl → the REST engine (misc/deploy-rest.sh): tunnel-free,
    # the same channel the WebLogic Remote Console uses. A t3/t3s adminurl on the
    # admin box → wlst (no Maven there); otherwise the Maven plugin.
    case "$WLS_ADMINURL" in
        http://*|https://*) ENGINE=rest ;;
        *) if [ -n "$OCCAS_HOME" ] && [ -x "${OCCAS_HOME}/oracle_common/common/bin/wlst.sh" ]; then ENGINE=wlst; else ENGINE=maven; fi ;;
    esac
fi
DEPLOY_JAVA_HOME="$(read_prop "$CONF_FILE" java.home)"
[ -z "$DEPLOY_JAVA_HOME" ] && [ -d /opt/oracle/java/current ] && DEPLOY_JAVA_HOME=/opt/oracle/java/current
[ -z "$DEPLOY_JAVA_HOME" ] && DEPLOY_JAVA_HOME="${JAVA_HOME:-}"

# The Maven plugin version only matters to the maven engine.
WLS_PLUGIN_VERSION_SOURCE=""
if [ "$NEEDS_WLS" = true ] && [ "$ENGINE" = maven ]; then
    if [ -n "$WLS_PLUGIN_VERSION" ]; then
        WLS_PLUGIN_VERSION_SOURCE="wls.plugin.version in ${ENV_NAME}.conf"
    elif [ -n "$DIST_DIR" ]; then
        plat_conf=$(ls -1 "$DIST_DIR"/occas-*.conf 2>/dev/null | head -1)
        if [ -n "$plat_conf" ]; then
            WLS_PLUGIN_VERSION=$(read_prop "$plat_conf" "weblogic.version")
            # weblogic.version is the bare 14.1.1; the plugin coordinate is -0-0.
            case "$WLS_PLUGIN_VERSION" in ""|*-*) : ;; *) WLS_PLUGIN_VERSION="${WLS_PLUGIN_VERSION}-0-0" ;; esac
            [ -n "$WLS_PLUGIN_VERSION" ] && WLS_PLUGIN_VERSION_SOURCE="$(basename "$plat_conf") (+-0-0)"
        fi
    fi
    if [ -z "$WLS_PLUGIN_VERSION" ]; then
        WLS_PLUGIN_VERSION="$WLS_PLUGIN_VERSION_DEFAULT"
        WLS_PLUGIN_VERSION_SOURCE="fallback default"
        warn "Could not determine WebLogic version; defaulting weblogic-maven-plugin to ${WLS_PLUGIN_VERSION}."
        warn "Set wls.plugin.version in ${CONF_FILE} if deploys fail to resolve it."
    fi
    WLS_PLUGIN="${WLS_PLUGIN_ARTIFACT}:${WLS_PLUGIN_VERSION}"
fi

MVNW="${SCRIPT_DIR}/mvnw"
run_mvn() {
    if [ "$DRY_RUN" = true ]; then
        log "${C_DIM}  [dry-run] mvnw $*${C_RESET}" | sed 's/-Dpassword=[^ ]*/-Dpassword=***/'
        return 0
    fi
    "$MVNW" -q "$@"
}

# One WebLogic deploy/undeploy/status via the selected engine. Returns 0 on
# success, 3 = could not connect (only the wlst engine distinguishes this, so a
# batch can abort), else non-zero.
wls_deploy_one() {
    local action="$1" name="$2" source="$3" targets="$4" islib="${5:-false}" drc=0
    if [ "$ENGINE" = rest ]; then
        if [ "$DRY_RUN" = true ]; then
            log "${C_DIM}  [dry-run] rest ${action} ${name}${source:+ src=$(basename "$source")}${targets:+ -> ${targets}}$([ "$islib" = true ] && echo ' (library)')${C_RESET}"
            return 0
        fi
        WLS_ADMINURL="$WLS_ADMINURL" WLS_USER="$WLS_USER" WLS_PASSWORD="$WLS_PASSWORD" \
            WLS_INSECURE="${WLS_INSECURE:-}" WLS_CACERT="${WLS_CACERT:-}" \
            WLS_ACTION="$action" WLS_NAME="$name" WLS_SOURCE="$source" WLS_TARGETS="$targets" WLS_LIBRARY="$islib" \
            bash "${SCRIPT_DIR}/misc/deploy-rest.sh" || drc=$?
        return "$drc"
    fi
    if [ "$ENGINE" = wlst ]; then
        if [ "$DRY_RUN" = true ]; then
            log "${C_DIM}  [dry-run] wlst ${action} ${name}${source:+ src=$(basename "$source")}${targets:+ -> ${targets}}$([ "$islib" = true ] && echo ' (library)')${C_RESET}"
            return 0
        fi
        MW_HOME="$OCCAS_HOME" JAVA_HOME="$DEPLOY_JAVA_HOME" JAVA_VENDOR=Oracle \
            WLS_ADMINURL="$WLS_ADMINURL" WLS_USER="$WLS_USER" WLS_PASSWORD="$WLS_PASSWORD" \
            WLS_TRUSTSTORE="${WLS_TRUSTSTORE:-}" WLS_TRUSTSTORE_TYPE="${WLS_TRUSTSTORE_TYPE:-PKCS12}" WLS_TRUSTSTORE_PASSWORD="${TRUST_PW:-}" \
            WLS_ACTION="$action" WLS_NAME="$name" WLS_SOURCE="$source" WLS_TARGETS="$targets" WLS_LIBRARY="$islib" \
            bash "${SCRIPT_DIR}/misc/deploy-wls.sh" || drc=$?
        return "$drc"
    fi
    local libflag=(); [ "$islib" = true ] && libflag=(-Dlibrary=true)
    case "$action" in
        deploy)   run_mvn "${WLS_PLUGIN}:deploy" -Dadminurl="$WLS_ADMINURL" -Duser="$WLS_USER" -Dpassword="$WLS_PASSWORD" -Dtargets="$targets" -Dsource="$source" -Dname="$name" -Dupload=true "${libflag[@]}" || drc=$? ;;
        undeploy) run_mvn "${WLS_PLUGIN}:undeploy" -Dadminurl="$WLS_ADMINURL" -Duser="$WLS_USER" -Dpassword="$WLS_PASSWORD" -Dname="$name" "${libflag[@]}" || drc=$? ;;
        status)   run_mvn "${WLS_PLUGIN}:list-apps" -Dadminurl="$WLS_ADMINURL" -Duser="$WLS_USER" -Dpassword="$WLS_PASSWORD" || drc=$? ;;
    esac
    return "$drc"
}

# Deploy (or undeploy) the whole build in dependency order: shared library, admin
# EAR, service WARs, test EAR. Targets come from the profile (install.sh writes
# wls.targets.*). A connect failure (engine rc 3) aborts the batch at once.
do_all() {
    local action="$1" rc=0 did=0
    # status is a single listing of what's deployed — no dist, no per-tier loop.
    if [ "$action" = status ]; then
        wls_deploy_one status "" "" "" || rc=$?
        return "$rc"
    fi
    [ -n "$DIST_DIR" ] && [ -d "$DIST_DIR" ] || die "No dist/ build — run ./build.sh first (or pass --build VER)."
    local t_admin t_cluster t_both t_test
    t_admin="$(read_prop "$CONF_FILE" wls.targets.admin)";     t_admin="${t_admin:-AdminServer}"
    t_cluster="$(read_prop "$CONF_FILE" wls.targets.cluster)"; t_cluster="${t_cluster:-BEA_ENGINE_TIER_CLUST}"
    t_both="$(read_prop "$CONF_FILE" wls.targets.both)";       t_both="${t_both:-${t_admin},${t_cluster}}"
    t_test="$(read_prop "$CONF_FILE" wls.targets.test)";       t_test="${t_test:-$t_cluster}"


    _one() {  # <name> <file> <target> <islib> ; sets rc / returns 3 to abort
        local n="$1" f="$2" tg="$3" lib="$4" trc=0
        [ -f "$f" ] || { [ "$action" = deploy ] && warn "skip ${n}: not in this build (${f})."; return 0; }
        did=$((did + 1))
        wls_deploy_one "$action" "$n" "$f" "$tg" "$lib" || trc=$?
        [ "$trc" -eq 3 ] && { warn "aborting — the AdminServer is unreachable (is it RUNNING? is the t3s trust in place?)."; return 3; }
        [ "$trc" -ne 0 ] && rc=1
        return 0
    }
    # Deploy shape comes from the DIST, not from config: a tier whose whole-tier
    # .ear is IN this build deploys as that EAR; otherwise its loose WARs. The
    # build output is self-describing, so config and artifacts cannot drift.
    _tier() {  # <tier-dir> <target> <earname> ; EAR when present in dist, else loose WARs
        local tier="$1" tg="$2" earname="$3" war
        if [ -f "${DIST_DIR}/${earname}.ear" ]; then
            _one "$earname" "${DIST_DIR}/${earname}.ear" "$tg" false; return $?
        fi
        [ -d "${DIST_DIR}/${tier}" ] || return 0
        shopt -s nullglob
        for war in "${DIST_DIR}/${tier}"/*.war; do
            _one "$(basename "${war%.war}")" "$war" "$tg" false || { shopt -u nullglob; return 3; }
        done
        shopt -u nullglob
        return 0
    }

    # The shared library is named for its compatibility line (blade-shared-3), so
    # find it by pattern rather than by one fixed name. The pattern also takes the
    # pre-3.1 blade-shared.war, so --build of an older release still deploys it.
    local shared_war shared_name
    shared_war="$(ls "${DIST_DIR}/lib"/blade-shared*.war 2>/dev/null | head -1)"
    shared_war="${shared_war:-${DIST_DIR}/lib/blade-shared-3.war}"
    shared_name="$(basename "${shared_war%.war}")"

    if [ "$action" = undeploy ]; then
        _tier test     "$t_test"    blade-test     || return 1
        _tier services "$t_cluster" blade-services || return 1
        _tier admin    "$t_admin"   blade-admin    || return 1
        _one "$shared_name" "$shared_war" "$t_both" true || return 1
    else
        _one "$shared_name" "$shared_war" "$t_both" true || return 1
        _tier admin    "$t_admin"   blade-admin    || return 1
        _tier services "$t_cluster" blade-services || return 1
        _tier test     "$t_test"    blade-test     || return 1
    fi
    # A whole-profile run that touched NOTHING almost always means the dist tree is
    # wrong (empty, or pointed at the wrong build) — warn instead of a silent "done".
    [ "$did" -eq 0 ] && warn "nothing to ${action}: no expected artifacts under ${DIST_DIR}. Did ./build.sh write this dist?"
    return "$rc"
}

if [ "$DEPLOY_ALL" = true ]; then
    log "${C_BOLD}BLADE deploy — all${C_RESET}"
    log "  environment:  ${ENV_NAME}  (${CONF_FILE})"
    log "  build:        ${DIST_DIR:-<none>}"
    [ "$NEEDS_WLS" = true ] && log "  WebLogic:     ${WLS_USER}@${WLS_ADMINURL}  (engine: ${ENGINE})"
    log "  action:       ${ACTION}"
    [ "$DRY_RUN" = true ] && log "  ${C_YELLOW}** DRY RUN — no changes will be made **${C_RESET}"
    log ""
    arc=0; do_all "$ACTION" || arc=$?
    log ""
    [ "$arc" -eq 0 ] || die "deploy --all (${ACTION}): finished with errors (exit ${arc})"
    ok "deploy --all (${ACTION}): done"
    exit 0
fi

# --- Resolve <file> to an actual artifact path ---
# A path (contains a slash or exists as given) is used verbatim; otherwise the
# newest dist tree is searched for a file of that name.
ART=""
if [ -f "$FILE_ARG" ]; then
    ART="$FILE_ARG"
elif [[ "$FILE_ARG" == */* ]]; then
    die "File not found: ${FILE_ARG}"
else
    [ -n "$DIST_DIR" ] && [ -d "$DIST_DIR" ] || die "No dist/ to search for '${FILE_ARG}'. Run ./build.sh first, give a path, or pass --build VER."
    # Tier-aware search (see find_in_dist): the flat dev tree stays out of prod releases.
    ART=$(find_in_dist "$FILE_ARG" | head -1)
    [ -n "$ART" ] || die "No artifact named '${FILE_ARG}' under ${DIST_DIR}. Available:
$(find_in_dist '*' | while read -r f; do basename "$f"; done | grep -E '\.(war|ear|jar)$' | sort | sed 's/^/  /')"
fi
ART_BASE=$(basename "$ART")

# Deployment name: filename without extension, unless overridden.
APP_NAME="${NAME_OVERRIDE:-${ART_BASE%.*}}"

# --- OpenID Connect client settings, per environment -----------------------
# A web application's OpenID Connect client settings (issuer, client id, client
# secret, redirect URL, scope) live beside the profile, never in a WAR in the
# repository, and are added to a scratch copy of the WAR here, at deploy time:
#
#   ~/.blade/<env>/oidc/<name>.properties   this one application, if present
#   ~/.blade/<env>/oidc.properties          otherwise, every WAR whose web.xml
#                                           names OidcLoginFilter
#
# The environment's one file is how OpenID Connect is switched on for a whole
# environment: one client at the provider, a redirect URL templated with
# ${host} and ${contextPath}. With neither file a WAR deploys as built and
# signs in with the WebLogic login, the way it always did.
#
# The file lands as WEB-INF/blade-oidc.properties, which the framework's
# OidcLoginFilter reads. A file that says provider=container lands as
# WEB-INF/oidcAuth.properties instead, for the container's own provider (see
# misc/configure-oidc.py); the two never coexist in one WAR, since the
# container's provider takes over any application carrying its file.
OIDC_PROPS="${BLADE_HOME}/${ENV_NAME}/oidc/${APP_NAME}.properties"
if [ ! -f "$OIDC_PROPS" ] && [[ "$ART" == *.war ]] && [ -f "${BLADE_HOME}/${ENV_NAME}/oidc.properties" ] \
        && unzip -p "$ART" WEB-INF/web.xml 2>/dev/null | grep -q OidcLoginFilter; then
    OIDC_PROPS="${BLADE_HOME}/${ENV_NAME}/oidc.properties"
fi
if [[ "$ART" == *.war ]] && [ -f "$OIDC_PROPS" ] && [ "$ACTION" = deploy ]; then
    OIDC_TARGET=WEB-INF/blade-oidc.properties
    grep -q '^provider=container' "$OIDC_PROPS" && OIDC_TARGET=WEB-INF/oidcAuth.properties
    OIDC_WORK=$(mktemp -d "${TMPDIR:-/tmp}/blade-oidc.XXXXXX")
    cp "$ART" "${OIDC_WORK}/${ART_BASE}"
    mkdir -p "${OIDC_WORK}/WEB-INF"
    cp "$OIDC_PROPS" "${OIDC_WORK}/${OIDC_TARGET}"
    (cd "$OIDC_WORK" && zip -q "${ART_BASE}" "$OIDC_TARGET") || die "could not add ${OIDC_PROPS} to ${ART_BASE}"
    ART="${OIDC_WORK}/${ART_BASE}"
    log "  OpenID:       ${OIDC_PROPS} -> ${OIDC_TARGET}"
fi

# --- Resolve the target (WebLogic modes only) ---
TARGET=""
if [ "$NEEDS_WLS" = true ]; then
    TARGET="${TARGET_ARG:-$WLS_TARGET_DEFAULT}"
    if [ -z "$TARGET" ] && [ "$ACTION" = "deploy" ]; then
        die "No target given and no wls.target in ${CONF_FILE}. Name the WebLogic target (server or cluster), e.g. ./deploy.sh ${ENV_NAME} ${ART_BASE} <target>."
    fi
fi

# A shared library deployed as an application is not just refused: WebLogic stores
# the upload over the source of a library version already deployed under that name,
# and every server that restarts afterwards refuses that version and comes up in
# ADMIN mode. So an archive whose manifest names an Extension-Name needs --library.
if [ "$MODE" = "app" ] && [ "$ACTION" = "deploy" ] && [ -f "$ART" ] && command -v unzip >/dev/null 2>&1 \
        && unzip -p "$ART" META-INF/MANIFEST.MF 2>/dev/null | grep -q '^Extension-Name:'; then
    die "${ART_BASE} is a shared library (its manifest names an Extension-Name). Deploy it with --library."
fi

# --- Header ---
log "${C_BOLD}BLADE deploy${C_RESET}"
log "  environment:  ${ENV_NAME}  (${CONF_FILE})"
log "  artifact:     ${ART}"
log "  name:         ${APP_NAME}"
case "$MODE" in
    app)       log "  mode:         WebLogic application"; log "  target:       ${TARGET:-<none>}" ;;
    library)   log "  mode:         WebLogic shared library"; log "  target:       ${TARGET:-<none>}" ;;
    approuter) log "  mode:         approuter copy (FSMAR)"; log "  approuter:    ${APPROUTER_DIR:-<unset>}" ;;
    agent)     log "  mode:         agent copy (network agent)"; log "  agent dir:    ${AGENT_DIR:-<unset>}" ;;
    domainlib) log "  mode:         domain lib copy"; log "  domain lib:   ${DOMAIN_LIB_DIR:-<unset>}" ;;
esac
[ "$NEEDS_WLS" = true ] && log "  WebLogic:     ${WLS_USER}@${WLS_ADMINURL}  (engine: ${ENGINE})"
[ "$NEEDS_WLS" = true ] && [ "$ENGINE" = maven ] && log "  WLS plugin:   ${WLS_PLUGIN_VERSION} (${WLS_PLUGIN_VERSION_SOURCE})"
log "  action:       ${ACTION}"
[ "$DRY_RUN" = true ] && log "  ${C_YELLOW}** DRY RUN — no changes will be made **${C_RESET}"
log ""

# --- EAR / loose-WAR collision pre-check -----------------------------------
# A tier ships both ways: the whole-tier EAR (blade-admin.ear) AND its loose
# member WARs (dist/admin/*.war). Both on the same target collide their context
# roots and drop the tier to ADMIN mode. Before a
# single EAR- or member-WAR deploy, check the domain for the OTHER representation
# on an overlapping target and refuse. --force overrides; an unreadable status
# degrades to a warning (never block a deploy because the check couldn't run).

# Capture the domain's deployment listing (engine-native), stdout+stderr.
query_deploy_status() {
    if [ "$ENGINE" = rest ]; then
        WLS_ADMINURL="$WLS_ADMINURL" WLS_USER="$WLS_USER" WLS_PASSWORD="$WLS_PASSWORD" \
            WLS_INSECURE="${WLS_INSECURE:-}" WLS_CACERT="${WLS_CACERT:-}" WLS_ACTION=status \
            bash "${SCRIPT_DIR}/misc/deploy-rest.sh" 2>&1
        return
    fi
    if [ "$ENGINE" = wlst ]; then
        MW_HOME="$OCCAS_HOME" JAVA_HOME="$DEPLOY_JAVA_HOME" JAVA_VENDOR=Oracle \
            WLS_ADMINURL="$WLS_ADMINURL" WLS_USER="$WLS_USER" WLS_PASSWORD="$WLS_PASSWORD" \
            WLS_TRUSTSTORE="${WLS_TRUSTSTORE:-}" WLS_TRUSTSTORE_TYPE="${WLS_TRUSTSTORE_TYPE:-PKCS12}" WLS_TRUSTSTORE_PASSWORD="${TRUST_PW:-}" \
            WLS_ACTION=status \
            bash "${SCRIPT_DIR}/misc/deploy-wls.sh" 2>&1
    else
        "$MVNW" -q "${WLS_PLUGIN}:list-apps" -Dadminurl="$WLS_ADMINURL" -Duser="$WLS_USER" -Dpassword="$WLS_PASSWORD" 2>&1
    fi
}

# Deployment names that would collide with APP_NAME on a shared target. A tier EAR
# conflicts with its loose member WARs, and a member WAR conflicts with its EAR.
# Derived from the dist tree: dist/<tier>/*.war are the members bundled in
# blade-<tier>.ear. Echoes conflicting deployment names, one per line.
conflict_names() {
    local tier=""
    case "$APP_NAME" in
        blade-admin)    tier=admin ;;
        blade-services) tier=services ;;
        blade-test)     tier=test ;;
        *)
            case "$ART" in
                */admin/*.war)    echo "blade-admin" ;;
                */services/*.war) echo "blade-services" ;;
                */test/*.war)     echo "blade-test" ;;
            esac
            return ;;
    esac
    [ -n "$DIST_DIR" ] && [ -d "${DIST_DIR}/${tier}" ] || return
    local w; shopt -s nullglob
    for w in "${DIST_DIR}/${tier}"/*.war; do basename "${w%.war}"; done
    shopt -u nullglob
}

# Do the deployed targets (csv) and the requested target(s) (csv) share a name?
targets_overlap() {
    local a b oldifs="$IFS"; IFS=,
    for a in $1; do a="${a// /}"; [ -n "$a" ] || continue
        for b in $2; do b="${b// /}"; [ "$a" = "$b" ] && { IFS="$oldifs"; return 0; }; done
    done
    IFS="$oldifs"; return 1
}

collision_precheck() {
    [ "$MODE" = app ] && [ "$ACTION" = deploy ] && [ "$DRY_RUN" = false ] || return 0
    if [ "$FORCE" = true ]; then warn "EAR/loose-WAR collision pre-check skipped (--force)."; return 0; fi

    local -a conflicts=(); local n
    while IFS= read -r n; do [ -n "$n" ] && conflicts+=("$n"); done < <(conflict_names)
    [ "${#conflicts[@]}" -gt 0 ] || return 0

    info "checking ${WLS_ADMINURL} for a conflicting deployment ..."
    local out rc=0; out="$(query_deploy_status)" || rc=$?
    if [ "$rc" -ne 0 ] || ! printf '%s\n' "$out" | grep -q 'DEPLOY_OK'; then
        warn "could not read current deployments — proceeding without the collision check."
        warn "if the ${APP_NAME} tier drops to ADMIN mode, undeploy the other representation and retry."
        return 0
    fi

    local -a hits=(); local line dep_name dep_tg have_tg
    while IFS= read -r line; do
        case "$line" in *'[app] '*) ;; *) continue ;; esac
        dep_name="${line#*'[app] '}"; dep_tg=""; have_tg=0
        case "$dep_name" in *' @ '*) dep_tg="${dep_name#* @ }"; dep_name="${dep_name%% @ *}"; have_tg=1 ;; esac
        dep_name="${dep_name%"${dep_name##*[![:space:]]}"}"   # rstrip
        for n in "${conflicts[@]}"; do
            [ "$dep_name" = "$n" ] || continue
            if [ "$have_tg" = 1 ] && [ -n "$dep_tg" ] && [ -n "$TARGET" ]; then
                targets_overlap "$dep_tg" "$TARGET" || continue
            fi
            hits+=("${dep_name}${dep_tg:+ @ ${dep_tg}}")
        done
    done < <(printf '%s\n' "$out")

    [ "${#hits[@]}" -gt 0 ] || return 0
    err "Deploy refused: ${APP_NAME} collides with an already-deployed representation of the same tier:"
    for line in "${hits[@]}"; do err "    already deployed: ${line}"; done
    err "  A tier's EAR and its loose member WARs share context roots; both on one"
    err "  target drops the tier to ADMIN mode. Deploy ONE representation per target:"
    err "    - undeploy the conflicting app(s) above, then retry, or"
    err "    - deploy the other representation instead."
    err "  Override with --force if the targets don't actually overlap."
    exit 1
}
collision_precheck

# --- Do it ---
rc=0

# Copies a file into the domain. The domain's files belong to the user
# WebLogic runs as (oracle), and deploy.sh usually runs as someone else (opc),
# so a file already there cannot be overwritten in place. Then it goes in as
# that owner, through sudo, staged in /tmp first: the owner need not be able
# to read this user's home. Without sudo the error is the copy's own.
copy_into_domain() {
    local src="$1" dest="$2" owner tmp
    if { [ -e "$dest" ] && [ -w "$dest" ]; } || { [ ! -e "$dest" ] && [ -w "$(dirname "$dest")" ]; }; then
        cp "$src" "$dest"; return
    fi
    owner="$(ls -ld "$( [ -e "$dest" ] && echo "$dest" || dirname "$dest")" | awk '{print $3}')"
    if [ -n "$owner" ] && [ "$owner" != "$(id -un)" ] && sudo -n -u "$owner" true 2>/dev/null; then
        tmp="$(mktemp /tmp/blade-deploy.XXXXXX)"
        cp "$src" "$tmp" && chmod 644 "$tmp" && sudo -n -u "$owner" cp "$tmp" "$dest"
        local r=$?; rm -f "$tmp"; return $r
    fi
    cp "$src" "$dest"
}
case "$MODE" in
    approuter)
        [ -n "$APPROUTER_DIR" ] || die "${CONF_FILE}: missing approuter.dir (required for --approuter)"
        dest="${APPROUTER_DIR}/${ART_BASE}"
        info "approuter ${ACTION}: ${dest}"
        case "$ACTION" in
            deploy)
                if [ "$DRY_RUN" = true ]; then log "${C_DIM}  [dry-run] cp ${ART} ${dest}${C_RESET}"
                else [ -d "$APPROUTER_DIR" ] || die "approuter.dir does not exist: ${APPROUTER_DIR}"; copy_into_domain "$ART" "$dest" || rc=$?; fi
                warn "Restart the engine tier so each engine re-fetches the App Router from the admin." ;;
            undeploy)
                if [ "$DRY_RUN" = true ]; then log "${C_DIM}  [dry-run] rm -f ${dest}${C_RESET}"; else rm -f "$dest" || rc=$?; fi
                warn "Restart the engine tier so the removed App Router is cleared." ;;
            status)
                if [ "$DRY_RUN" = true ]; then log "${C_DIM}  [dry-run] ls -l ${dest}${C_RESET}"; else ls -l "$dest" 2>&1 || warn "${ART_BASE} not present at ${dest}"; fi ;;
        esac ;;

    agent)
        [ -n "$AGENT_DIR" ] || die "${CONF_FILE}: missing agent.dir (or approuter.dir to derive it from)"
        dest="${AGENT_DIR}/${ART_BASE}"
        info "agent ${ACTION}: ${dest}"
        case "$ACTION" in
            deploy)
                if [ "$DRY_RUN" = true ]; then log "${C_DIM}  [dry-run] cp ${ART} ${dest}${C_RESET}"
                else mkdir -p "$AGENT_DIR" && cp "$ART" "$dest" || rc=$?; fi
                warn "Each engine host needs this file at ${dest} before its start arguments name it:"
                warn "  install.sh copies the domain to the hosts it provisions; then add"
                warn "  -javaagent:${dest} to the engine template (and engine0) and restart." ;;
            undeploy)
                warn "Remove -javaagent:${dest} from every server's start arguments and restart them FIRST:"
                warn "  a JVM whose -javaagent JAR is missing does not start."
                if [ "$DRY_RUN" = true ]; then log "${C_DIM}  [dry-run] rm -f ${dest}${C_RESET}"; else rm -f "$dest" || rc=$?; fi ;;
            status)
                if [ "$DRY_RUN" = true ]; then log "${C_DIM}  [dry-run] ls -l ${dest}${C_RESET}"; else ls -l "$dest" 2>&1 || warn "${ART_BASE} not present at ${dest}"; fi ;;
        esac ;;

    domainlib)
        [ -n "$DOMAIN_LIB_DIR" ] || die "${CONF_FILE}: missing domain.lib.dir (or approuter.dir to derive it from)"
        dest="${DOMAIN_LIB_DIR}/${ART_BASE}"
        info "domain lib ${ACTION}: ${dest}"
        case "$ACTION" in
            deploy)
                if [ "$DRY_RUN" = true ]; then log "${C_DIM}  [dry-run] cp ${ART} ${dest}${C_RESET}"
                else mkdir -p "$DOMAIN_LIB_DIR" && cp "$ART" "$dest" || rc=$?; fi
                warn "Every server reads <domain>/lib at start: copy ${ART_BASE} to each engine host's"
                warn "  ${DOMAIN_LIB_DIR} (install.sh's domain copy does it for hosts it provisions), then restart."
                [ "$ART_BASE" = "blade-overload.jar" ] && warn "  sipserver.xml must name its collector: ./install.sh <env> overload" ;;
            undeploy)
                if [ "$DRY_RUN" = true ]; then log "${C_DIM}  [dry-run] rm -f ${dest}${C_RESET}"; else rm -f "$dest" || rc=$?; fi
                warn "Restart the servers to unload it; remove it from each engine host's ${DOMAIN_LIB_DIR} too." ;;
            status)
                if [ "$DRY_RUN" = true ]; then log "${C_DIM}  [dry-run] ls -l ${dest}${C_RESET}"; else ls -l "$dest" 2>&1 || warn "${ART_BASE} not present at ${dest}"; fi ;;
        esac ;;

    library|app)
        islib=false; [ "$MODE" = "library" ] && islib=true
        wls_deploy_one "$ACTION" "$APP_NAME" "$ART" "$TARGET" "$islib" || rc=$?
        [ "$rc" = 3 ] && err "Could not connect to ${WLS_ADMINURL} — is the AdminServer running and the t3s trust in place?" ;;
esac

log ""
if [ $rc -eq 0 ]; then
    ok "${APP_NAME} ${ACTION}: done"
else
    die "${APP_NAME} ${ACTION}: failed (exit ${rc})"
fi
