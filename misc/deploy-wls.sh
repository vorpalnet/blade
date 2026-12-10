#!/usr/bin/env bash
# deploy-wls.sh — deploy / redeploy / undeploy / status a WebLogic application or
# shared library via WLST. Self-contained: needs only the OCCAS install's
# wlst.sh (no Maven, no weblogic-maven-plugin). Driven entirely by env vars.
#
# Required: MW_HOME, WLS_ADMINURL (t3://host:port or t3s://host:sslport), and
#   for deploy/undeploy a WLS_NAME (and WLS_SOURCE/WLS_TARGETS for deploy).
# Optional: WLS_USER (weblogic), WLS_PASSWORD (else prompt), WLS_ACTION
#   (deploy|undeploy|status, default deploy), WLS_LIBRARY (true → shared library).
#   For t3s: WLS_TRUSTSTORE (+ WLS_TRUSTSTORE_TYPE, default PKCS12, and
#   WLS_TRUSTSTORE_PASSWORD) — CA trust for the AdminServer's cert. Without it
#   the JVM default truststore is used (CA imported into cacerts).
set -euo pipefail

: "${MW_HOME:?set MW_HOME}"
: "${WLS_ADMINURL:?set WLS_ADMINURL, e.g. t3://10.0.0.10:7001}"
WLS_USER="${WLS_USER:-weblogic}"
WLS_ACTION="${WLS_ACTION:-deploy}"
WLS_NAME="${WLS_NAME:-}"
WLS_SOURCE="${WLS_SOURCE:-}"
WLS_TARGETS="${WLS_TARGETS:-}"
WLS_LIBRARY="${WLS_LIBRARY:-false}"

[ -z "${WLS_PASSWORD:-}" ] && { read -rs -p "WebLogic password for ${WLS_USER}: " WLS_PASSWORD; echo; }

WLST="$MW_HOME/oracle_common/common/bin/wlst.sh"
[ -x "$WLST" ] || { echo "wlst.sh not found/executable: $WLST" >&2; exit 1; }

# t3s: hand SSL trust to the WLST JVM (wlst.sh honors WLST_PROPERTIES).
case "$WLS_ADMINURL" in
    t3s://*)
        # The AdminServer's identity cert names its own hostname (e.g. the CA CN),
        # but T3 rebinds the connection to the server's configured ListenAddress,
        # so the client verifies the cert against THAT and rejects the mismatch.
        # A blade domain is reached by its routable name, not the cert CN, so turn
        # hostname verification off — the trust check below still authenticates the
        # server. wlst.sh puts WLST_PROPERTIES on the java command line, so this is
        # a real startup property (unlike a late env-var read).
        WLST_PROPERTIES="${WLST_PROPERTIES:-} -Dweblogic.security.SSL.ignoreHostnameVerification=true"
        if [ -n "${WLS_TRUSTSTORE:-}" ]; then
            [ -f "$WLS_TRUSTSTORE" ] || { echo "WLS_TRUSTSTORE not found: $WLS_TRUSTSTORE" >&2; exit 1; }
            WLST_PROPERTIES="${WLST_PROPERTIES} -Dweblogic.security.TrustKeyStore=CustomTrust"
            WLST_PROPERTIES="${WLST_PROPERTIES} -Dweblogic.security.CustomTrustKeyStoreFileName=${WLS_TRUSTSTORE}"
            WLST_PROPERTIES="${WLST_PROPERTIES} -Dweblogic.security.CustomTrustKeyStoreType=${WLS_TRUSTSTORE_TYPE:-PKCS12}"
            [ -n "${WLS_TRUSTSTORE_PASSWORD:-}" ] && \
                WLST_PROPERTIES="${WLST_PROPERTIES} -Dweblogic.security.CustomTrustKeyStorePassPhrase=${WLS_TRUSTSTORE_PASSWORD}"
        fi
        export WLST_PROPERTIES
        ;;
esac

case "$WLS_ACTION" in
    deploy)   [ -n "$WLS_NAME" ] && [ -f "$WLS_SOURCE" ] && [ -n "$WLS_TARGETS" ] || { echo "deploy needs WLS_NAME + WLS_SOURCE(file) + WLS_TARGETS" >&2; exit 1; } ;;
    undeploy) [ -n "$WLS_NAME" ] || { echo "undeploy needs WLS_NAME" >&2; exit 1; } ;;
    status)   : ;;
    start|stop) [ -n "$WLS_NAME" ] || { echo "$WLS_ACTION needs WLS_NAME" >&2; exit 1; } ;;
    *) echo "WLS_ACTION must be deploy|undeploy|status|start|stop" >&2; exit 1 ;;
esac

# Jython booleans for the WLST kwargs.
lib="false"; [ "$WLS_LIBRARY" = "true" ] && lib="true"

# For a library deploy, derive the to-deploy identity (Name#Spec@Impl) from the
# WAR manifest, the way WebLogic names a deployed library, and the contents
# digest the build wrote. WLST skips a version already deployed, and a build
# whose contents a deployed version already holds.
WLS_LIB_ID=""
WLS_LIB_DIGEST=""
if [ "$WLS_LIBRARY" = "true" ] && { [ "$WLS_ACTION" = "deploy" ] || [ "$WLS_ACTION" = "undeploy" ]; } && [ -f "$WLS_SOURCE" ] && command -v unzip >/dev/null 2>&1; then
    _mf="$(unzip -p "$WLS_SOURCE" META-INF/MANIFEST.MF 2>/dev/null | tr -d '\r')"
    _ext="$(printf  '%s' "$_mf" | sed -n 's/^Extension-Name:[[:space:]]*//p'        | head -1)"
    _spec="$(printf '%s' "$_mf" | sed -n 's/^Specification-Version:[[:space:]]*//p'  | head -1)"
    _impl="$(printf '%s' "$_mf" | sed -n 's/^Implementation-Version:[[:space:]]*//p' | head -1)"
    WLS_LIB_ID="$_ext"
    [ -n "$_spec" ] && WLS_LIB_ID="${WLS_LIB_ID}#${_spec}"
    [ -n "$_impl" ] && WLS_LIB_ID="${WLS_LIB_ID}@${_impl}"
    # The contents digest the build wrote (libs/shared), if any: hex only.
    WLS_LIB_DIGEST="$(unzip -p "$WLS_SOURCE" META-INF/blade-shared.digest 2>/dev/null | tr -cd '0-9a-f')"
fi

# For an application deploy, the archive's application version (empty when it
# carries none, as a dev build does). WebLogic cannot redeploy an unversioned
# application from a versioned archive, or the reverse; the WLST below refuses
# that before WebLogic is asked.
WLS_APP_VER=""
if [ "$WLS_LIBRARY" != "true" ] && [ "$WLS_ACTION" = "deploy" ] && [ -f "$WLS_SOURCE" ] && command -v unzip >/dev/null 2>&1; then
    WLS_APP_VER="$(unzip -p "$WLS_SOURCE" META-INF/MANIFEST.MF 2>/dev/null | tr -d '\r' \
        | sed -n 's/^WebLogic-Application-Version:[[:space:]]*//p' | head -1 | tr -cd 'A-Za-z0-9._-')"
fi

PY="$(mktemp /tmp/blade-deploy.XXXXXX.py)"
trap 'rm -f "$PY"' EXIT

# WLST is Jython 2.x — note 'except Exception, e'. Pure ASCII (no em-dashes!).
cat > "$PY" <<EOF
# -*- coding: utf-8 -*-
def base(n): return n.split('#')[0]
def app_map(): return dict((base(a.getName()), a.getName()) for a in cmo.getAppDeployments())
def lib_map(): return dict((base(l.getName()), l.getName()) for l in cmo.getLibraries())
def noted_digest(l):
    # The contents digest recorded on a library at deploy (its Notes), or ''.
    try:
        n = l.getNotes() or ''
    except:
        n = ''
    if n.startswith('digest='):
        return n[len('digest='):]
    return ''
def rank(l):
    # A library's Implementation-Version as numbers, for "newest first".
    impl = l.getName().split('@')[-1] if '@' in l.getName() else '0'
    out = []
    for p in impl.split('.'):
        try:
            out.append(long(p))
        except:
            out.append(0L)
    return out
def newest_first(libs):
    libs = list(libs)
    libs.sort(lambda a, b: cmp(rank(b), rank(a)))
    return libs
def note_digest(lib_id, digest):
    # Records the contents digest on the library's configuration, so a later
    # deploy of the same contents under a newer build time is skipped.
    edit()
    startEdit()
    try:
        getMBean('/Libraries/' + lib_id).setNotes('digest=' + digest)
        save()
        activate(block='true')
    except Exception, ne:
        try:
            cancelEdit('y')
        except:
            pass
        print('NOTE_FAILED ' + lib_id + ': ' + str(ne))
    serverConfig()
def add_targets(lib_id, targets):
    # A version already deployed may lack the target this deploy names: the first
    # deploy of a build targets one place, and the next deploys of the same build
    # find it "unchanged". Add the missing targets, so every target runs the build.
    want = [t for t in targets.split(',') if t]
    lib = [l for l in cmo.getLibraries() if l.getName() == lib_id]
    if not want or not lib:
        return
    have = [t.getName() for t in lib[0].getTargets()]
    missing = [t for t in want if t not in have]
    if not missing:
        return
    edit()
    startEdit()
    try:
        mbean = getMBean('/Libraries/' + lib_id)
        for t in missing:
            target = getMBean('/Clusters/' + t) or getMBean('/Servers/' + t)
            if target is None:
                raise Exception('no cluster or server named ' + t)
            mbean.addTarget(target)
        save()
        activate(block='true')
        print('TARGETED_LIBRARY ' + lib_id + ' -> ' + ','.join(missing))
    except Exception, te:
        try:
            cancelEdit('y')
        except:
            pass
        print('TARGET_FAILED ' + lib_id + ': ' + str(te))
    serverConfig()
# Connect on its own: a connect failure means the AdminServer is unreachable, so
# EVERY app in a batch would fail identically. Exit with a distinct code (3) so
# the caller aborts the whole run instead of retrying a fresh WLST per app.
try:
    connect('${WLS_USER}', '${WLS_PASSWORD}', '${WLS_ADMINURL}')
except Exception, e:
    print('CONNECT_FAILED: ' + str(e))
    exit(exitcode=3)
refused = 0
try:
    action = '${WLS_ACTION}'
    name   = '${WLS_NAME}'
    isLib  = ${lib}
    if action == 'status':
        print('--- deployments on ${WLS_ADMINURL} ---')
        for l in cmo.getLibraries():       print('  [lib] ' + l.getName())
        for a in cmo.getAppDeployments():
            # Append the app's targets (server/cluster names) so a caller can tell
            # WHERE each app runs: a context-root collision is per-target, so the
            # deploy.sh pre-deploy collision guard needs this to scope its check.
            try:    tg = ','.join([t.getName() for t in a.getTargets()])
            except: tg = ''
            print('  [app] ' + a.getName() + ' @ ' + tg)
        print('DEPLOY_OK')
    elif action in ('start', 'stop'):
        # An app the container left PREPARED (activation deferred) is started in
        # place; stop is the mirror. Both need the deployed name (Name#Version).
        m = app_map()
        if name in m:
            if action == 'start': startApplication(m[name], block='true')
            else:                 stopApplication(m[name], block='true')
            print(action.upper() + 'ED ' + m[name])
        else:
            print('NOT_DEPLOYED ' + name)
        print('DEPLOY_OK')
    elif action == 'undeploy':
        m = lib_map() if isLib else app_map()
        # A library has a version per build: undeploy the one this WAR names, never
        # whichever version the name happens to map to.
        if isLib and '${WLS_LIB_ID}':
            m = {}
            if '${WLS_LIB_ID}' in [l.getName() for l in cmo.getLibraries()]:
                m[name] = '${WLS_LIB_ID}'
        if name in m:
            if isLib: undeploy(m[name], block='true', libraryModule='true')
            else:     undeploy(m[name], block='true')
            print('UNDEPLOYED ' + m[name])
        else:
            print('NOT_DEPLOYED ' + name)
        print('DEPLOY_OK')
    else:
        if isLib:
            target_id = '${WLS_LIB_ID}'
            digest = '${WLS_LIB_DIGEST}'
            versions = [l for l in cmo.getLibraries() if base(l.getName()) == name]
            same_id = [l for l in versions if l.getName() == target_id]
            same_contents = [l.getName() for l in versions if digest and noted_digest(l) == digest]
            if same_id:
                held = noted_digest(same_id[0])
                if digest and held and held != digest:
                    # Two builds stamped the same second with different contents.
                    print('LIBRARY_CONFLICT ' + target_id + ' is deployed with different contents; rebuild and deploy again')
                    refused = 1
                else:
                    print('LIBRARY_UNCHANGED ' + target_id + ' (already deployed)')
                    add_targets(target_id, '${WLS_TARGETS}')
            elif same_contents:
                # A rebuild of unchanged contents: the version already deployed serves.
                print('LIBRARY_UNCHANGED ' + same_contents[0] + ' holds the same contents as ' + target_id + ' (not deploying)')
                add_targets(same_contents[0], '${WLS_TARGETS}')
            else:
                # Each build is its own version (<spec>.<UTC build time>), so a new one
                # goes in BESIDE the deployed ones: a referenced library can't be
                # replaced in place. Each app binds to the newest version at or above
                # its floor when it is next deployed. Without a target it takes the
                # newest deployed version's targets.
                tg = '${WLS_TARGETS}'
                if not tg and versions:
                    tg = ','.join([t.getName() for t in newest_first(versions)[0].getTargets()])
                print('deploy library ' + name + ' (' + target_id + ')'
                      + (versions and ' beside ' + ', '.join([l.getName() for l in versions]) or '') + ' -> ' + tg + ' ...')
                deploy(name, '${WLS_SOURCE}', targets=tg, upload='true', block='true', libraryModule='true')
                print('DEPLOYED_LIBRARY ' + target_id + ' (apps bind to it when next deployed)')
                if digest:
                    note_digest(target_id, digest)
                # Keep the newest KEEP versions for rollback; undeploy the older ones
                # no application references. WebLogic refuses to undeploy a referenced
                # one, which is the guard: it stays until its applications move on.
                KEEP = 2
                now = newest_first([l for l in cmo.getLibraries() if base(l.getName()) == name])
                for l in now[KEEP:]:
                    old = l.getName()
                    if old == target_id:
                        continue
                    try:
                        undeploy(old, block='true', libraryModule='true')
                        print('PRUNED_LIBRARY ' + old)
                    except Exception, pe:
                        print('KEPT_LIBRARY ' + old + ' (still referenced)')
        else:
            m = app_map()
            archive_ver = '${WLS_APP_VER}'
            deployed_ver = (name in m and '#' in m[name]) and m[name].split('#', 1)[1] or ''
            if name in m and (archive_ver == '') != (deployed_ver == ''):
                # WebLogic refuses to swap an unversioned application for a versioned
                # one, or the reverse. Say which is which, and change nothing.
                if deployed_ver:
                    print('VERSION_MISMATCH ' + m[name] + ' is deployed with application version ' + deployed_ver
                          + ', but ${WLS_SOURCE} carries none (a dev build).')
                else:
                    print('VERSION_MISMATCH ' + m[name] + ' is deployed without an application version, but'
                          + ' ${WLS_SOURCE} carries ' + archive_ver + ' (a --prod or customer build).')
                print('  Deploy a build of the same kind, or undeploy ' + name + ' first (its calls end).')
                refused = 1
            elif name in m:
                # redeploy()'s 2nd positional is planPath (a deployment-plan XML),
                # NOT the archive. Passing the .war there makes WLST parse the ZIP
                # as XML: "Malformed UTF-8 char -- is an XML encoding declaration
                # missing?". The new archive goes in the appPath option instead.
                print('redeploy ' + m[name] + ' from ${WLS_SOURCE} ...')
                redeploy(m[name], upload='true', block='true', appPath='${WLS_SOURCE}')
                print('REDEPLOYED ' + m[name])
            else:
                print('deploy ' + name + ' -> ${WLS_TARGETS} ...')
                deploy(name, '${WLS_SOURCE}', targets='${WLS_TARGETS}', upload='true', block='true')
                print('DEPLOYED ' + name)
        # A refused library update is not a deploy: the old version is still the one
        # every app binds. Reporting DEPLOY_OK here made a whole-profile run say "done".
        if refused:
            print('DEPLOY_REFUSED')
        else:
            print('DEPLOY_OK')
    disconnect()
except Exception, e:
    print('DEPLOY_FAILED: ' + str(e))
    exit(exitcode=1)
if refused:
    exit(exitcode=2)
EOF

echo "WLST ${WLS_ACTION} ${WLS_NAME} via ${WLS_ADMINURL} ..."
"$WLST" "$PY"
