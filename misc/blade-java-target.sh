# blade-java-target.sh — the Java bytecode target for the OCCAS at $MW_HOME.
#
# Sourced by build scripts whose modules inherit BLADE's parent pom without
# going through blade's build.sh. The parent pom has no default target, since
# it depends on the OCCAS installed; this reads the OCCAS version from
# $MW_HOME/inventory/registry.xml and maps it through
# build-profiles/platforms/occas-<ver>.conf, the table blade's build.sh uses.
#
#   source blade/misc/blade-java-target.sh
#   java=$(blade_java_target) || exit 1      # prints e.g. 11; errors to stderr

_BLADE_JT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

blade_java_target() {
    local registry="${MW_HOME:-}/inventory/registry.xml" occas platform java
    if [ -z "${MW_HOME:-}" ] || [ ! -f "$registry" ]; then
        echo "ERROR: no Java target. Set \$MW_HOME to the OCCAS install, or pass -Dblade.java.version=<n>." >&2
        return 1
    fi
    occas=$(grep -oE 'name="Converged Application Server" version="[0-9]+\.[0-9]+' "$registry" \
            | grep -oE '[0-9]+\.[0-9]+$' | head -1 || true)
    platform="${_BLADE_JT_ROOT}/build-profiles/platforms/occas-${occas}.conf"
    java=$(grep '^java\.version=' "$platform" 2>/dev/null | head -1 | cut -d= -f2 | tr -d '[:space:]' || true)
    if [ -z "$java" ]; then
        echo "ERROR: OCCAS '${occas:-?}' at \$MW_HOME=${MW_HOME} has no platform conf (${platform})." >&2
        return 1
    fi
    echo "OCCAS ${occas} (\$MW_HOME) → Java ${java} bytecode" >&2
    echo "$java"
}
