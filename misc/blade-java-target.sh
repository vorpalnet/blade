# blade-java-target.sh — the platform of the OCCAS at $MW_HOME.
#
# Sourced by build scripts whose modules inherit BLADE's parent pom without
# going through blade's build.sh. The parent pom has no default Java target, and
# its WebLogic and OCCAS versions default to 8.1, so a build must state the
# installed OCCAS. This reads its version from $MW_HOME/inventory/registry.xml
# and maps it through build-profiles/platforms/occas-<ver>.conf, the table
# blade's build.sh uses.
#
#   source blade/misc/blade-java-target.sh
#   java=$(blade_java_target) || exit 1        # e.g. 21
#   flags=$(blade_platform_flags) || exit 1    # -Dblade.java.version=21 -Dblade.weblogic.version=14.1.2 -Dblade.occas.version=8.3
#
# Errors go to stderr.

_BLADE_JT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

# Prints the platform conf of the OCCAS at $MW_HOME.
_blade_platform_conf() {
    local registry="${MW_HOME:-}/inventory/registry.xml" occas platform
    if [ -z "${MW_HOME:-}" ] || [ ! -f "$registry" ]; then
        echo "ERROR: no OCCAS platform. Set \$MW_HOME to the OCCAS install, or pass -Dblade.java.version=<n>." >&2
        return 1
    fi
    occas=$(grep -oE 'name="Converged Application Server" version="[0-9]+\.[0-9]+' "$registry" \
            | grep -oE '[0-9]+\.[0-9]+$' | head -1 || true)
    platform="${_BLADE_JT_ROOT}/build-profiles/platforms/occas-${occas}.conf"
    if [ ! -f "$platform" ]; then
        echo "ERROR: OCCAS '${occas:-?}' at \$MW_HOME=${MW_HOME} has no platform conf (${platform})." >&2
        return 1
    fi
    echo "$platform"
}

_blade_platform_value() {
    grep "^$2=" "$1" 2>/dev/null | head -1 | cut -d= -f2 | tr -d '[:space:]' || true
}

blade_java_target() {
    local platform java
    platform=$(_blade_platform_conf) || return 1
    java=$(_blade_platform_value "$platform" java.version)
    if [ -z "$java" ]; then
        echo "ERROR: ${platform} has no java.version." >&2
        return 1
    fi
    echo "$(basename "$platform" .conf) (\$MW_HOME) → Java ${java} bytecode" >&2
    echo "$java"
}

# The three flags blade's build.sh passes for the installed OCCAS: Java target,
# WebLogic version and OCCAS version.
blade_platform_flags() {
    local platform java wl occas
    platform=$(_blade_platform_conf) || return 1
    java=$(_blade_platform_value "$platform" java.version)
    wl=$(_blade_platform_value "$platform" weblogic.version)
    occas=$(_blade_platform_value "$platform" occas.version)
    if [ -z "$java" ] || [ -z "$wl" ] || [ -z "$occas" ]; then
        echo "ERROR: ${platform} needs java.version, weblogic.version and occas.version." >&2
        return 1
    fi
    echo "OCCAS ${occas} (\$MW_HOME) → Java ${java}, WebLogic ${wl}" >&2
    echo "-Dblade.java.version=${java} -Dblade.weblogic.version=${wl} -Dblade.occas.version=${occas}"
}
