#!/usr/bin/env bash
# ============================================================================
# bundle.sh — put the shared library's JARs inside each WAR, for a build whose
# applications don't use the blade-shared-3 shared library (blade.libraries=war).
#
#   bundle.sh <shared|war> <blade-shared-3.war> <artifact.war|artifact.ear>...
#
# A WAR whose WEB-INF/weblogic.xml references blade-shared-* gets:
#   - every JAR in the library's WEB-INF/lib, in its own WEB-INF/lib (a JAR of
#     the same file name already there is kept);
#   - its weblogic.xml without that library-ref, and with the library's
#     prefer-application-packages and prefer-application-resources in its
#     container-descriptor. Without them WebLogic's own copies of Jackson,
#     slf4j and the rest win over the bundled ones, as they would over the
#     library's. A WAR that sets prefer-web-inf-classes already prefers its
#     own classes, and that switch excludes prefer-application-packages, so
#     it gets only prefer-application-resources.
# An EAR gets the same treatment for each WAR inside it: every WAR keeps its
# own copy, as it does when deployed loose, so each application has its own
# framework classes (their statics, AsyncSipServlet.sipLogger among them)
# exactly as it does under the shared library.
# A WAR that doesn't reference the library (the library itself, static-content
# WARs) is left as it is. With <shared>, nothing changes.
#
# The JARs come from the built library WAR, so a bundled WAR carries exactly
# what the shared library would have given it: the same JARs, multi-release
# classes already stripped to the Java target, the same class-loading filter.
# ============================================================================
set -euo pipefail

die() { echo "bundle.sh: $*" >&2; exit 1; }

[ $# -ge 2 ] || die "usage: bundle.sh <shared|war> <blade-shared-3.war> <artifact>..."
STYLE="$1"; SHARED_WAR="$2"; shift 2
case "$STYLE" in
    shared) exit 0 ;;
    war) ;;
    *) die "blade.libraries must be shared or war, not '${STYLE}'" ;;
esac
[ -f "$SHARED_WAR" ] || die "no shared library at ${SHARED_WAR}: build libs/shared first"
abs() { printf '%s/%s' "$(cd "$(dirname "$1")" && pwd)" "$(basename "$1")"; }
SHARED_WAR="$(abs "$SHARED_WAR")"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/blade-bundle.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

# The library's JARs and its class-loading filter, read once.
mkdir -p "$WORK/lib"
( cd "$WORK/lib" && unzip -q -o "$SHARED_WAR" 'WEB-INF/lib/*.jar' WEB-INF/weblogic.xml )
LIB_JARS="$WORK/lib/WEB-INF/lib"
export PREFER_ALL="$WORK/prefer-all.xml" PREFER_RES="$WORK/prefer-resources.xml"
perl -0777 -ne 'print "$1\n" while m{(\s*<wls:prefer-application-(?:packages|resources)>.*?</wls:prefer-application-(?:packages|resources)>)}gs' \
    "$WORK/lib/WEB-INF/weblogic.xml" > "$PREFER_ALL"
perl -0777 -ne 'print "$1\n" while m{(\s*<wls:prefer-application-resources>.*?</wls:prefer-application-resources>)}gs' \
    "$WORK/lib/WEB-INF/weblogic.xml" > "$PREFER_RES"
grep -q 'package-name' "$PREFER_ALL" || die "${SHARED_WAR} has no prefer-application-packages in its weblogic.xml"
JAR_COUNT=$(ls "$LIB_JARS"/*.jar | wc -l | tr -d ' ')

# bundle_war <war>: returns 0 when the WAR was changed, 1 when it was left alone.
bundle_war() {
    local war="$1" d="$WORK/war" j added=0
    rm -rf "$d"; mkdir -p "$d"
    ( cd "$d" && unzip -q "$war" WEB-INF/weblogic.xml 2>/dev/null ) || return 1
    grep -q '<wls:library-name>blade-shared' "$d/WEB-INF/weblogic.xml" || return 1

    perl -0777 -i -pe '
        BEGIN {
            my $f = $ENV{PREFER_ALL};
            open(my $h, "<", $f) or die "$f: $!"; local $/; $all = <$h>; close $h;
            $f = $ENV{PREFER_RES};
            open($h, "<", $f) or die "$f: $!"; $res = <$h>; close $h;
        }
        # Comments are set aside first, so a commented-out element is never
        # read or edited, then put back.
        my @c; s{(<!--.*?-->)}{push @c, $1; "\x00C" . $#c . "\x00"}gse;
        s{\s*<wls:library-ref>\s*<wls:library-name>blade-shared[^<]*</wls:library-name>.*?</wls:library-ref>}{}s
            or die "library-ref not removed\n";
        my $p = m{<wls:prefer-web-inf-classes>\s*true\s*</wls:prefer-web-inf-classes>} ? $res : $all;
        $p =~ s/\n+\z//;
        if (m{</wls:container-descriptor>}) {
            s{(\s*</wls:container-descriptor>)}{$p$1}s;
        } else {
            s{(\s*</wls:weblogic-web-app>)}{\n\t<wls:container-descriptor>$p\n\t</wls:container-descriptor>$1}s;
        }
        s{\x00C(\d+)\x00}{$c[$1]}g;
    ' "$d/WEB-INF/weblogic.xml"

    mkdir -p "$d/WEB-INF/lib"
    for j in "$LIB_JARS"/*.jar; do
        unzip -l "$war" "WEB-INF/lib/$(basename "$j")" >/dev/null 2>&1 && continue
        cp "$j" "$d/WEB-INF/lib/"
        added=$((added + 1))
    done
    jar uf "$war" -C "$d" WEB-INF
    echo "  bundled $(basename "$war"): ${added} of ${JAR_COUNT} library JARs, library-ref removed"
    return 0
}

bundle_ear() {
    local ear="$1" e="$WORK/ear" w changed=()
    rm -rf "$e"; mkdir -p "$e"
    ( cd "$e" && unzip -q "$ear" '*.war' 2>/dev/null ) || return 0
    for w in "$e"/*.war; do
        [ -f "$w" ] || continue
        bundle_war "$w" && changed+=(-C "$e" "$(basename "$w")")
    done
    [ ${#changed[@]} -gt 0 ] && jar uf "$ear" "${changed[@]}"
    return 0
}

for a in "$@"; do
    [ -f "$a" ] || continue
    a="$(abs "$a")"
    case "$a" in
        *.war) bundle_war "$a" || true ;;
        *.ear) bundle_ear "$a" ;;
    esac
done
