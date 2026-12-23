#!/usr/bin/env bash
# Builds a WebLogic security provider jar with WebLogicMBeanMaker: generates the
# provider's MBean from its MDF, then compiles that together with the provider's
# own sources and packs the result for <occas>/wlserver/server/lib/mbeantypes.
#
# Run by Maven (libs/security/pom.xml, package phase), not by hand:
#   mbeanmaker.sh <occas-home> <mdf> <java-source-dir> <work-dir> <output-jar>
#
# MBeanMaker runs on the JDK the OCCAS install records, not the JDK running
# Maven: it compiles with the javac of whatever JVM runs it, the jar must load on
# the servers' JDK, and JDK 25's javac rejects an option MBeanMaker passes.
set -euo pipefail

occas="$1" mdf="$2" src="$3" work="$4" jar="$5"

weblogic="$occas/wlserver/server/lib/weblogic.jar"
[ -f "$weblogic" ] || { echo "mbeanmaker: no WebLogic at $occas (set MW_HOME)" >&2; exit 1; }

jdk=$(sed -n 's/^JAVA_HOME=//p' "$occas/oui/.globalEnv.properties" 2>/dev/null | head -1)
[ -x "${jdk:-}/bin/java" ] || jdk="${JAVA_HOME:-}"
[ -x "${jdk:-}/bin/java" ] || { echo "mbeanmaker: no JDK for the OCCAS install at $occas" >&2; exit 1; }

rm -rf "$work"
mkdir -p "$work/files"
cd "$work"

# 1. The MBean interface and the MBean implementation stub, from the MDF.
"$jdk/bin/java" -cp "$weblogic" -DMDF="$mdf" -Dfiles="$work/files" -DcreateStubs=true \
    weblogic.management.commo.WebLogicMBeanMaker > "$work/mdf.log" 2>&1 \
    || { cat "$work/mdf.log" >&2; exit 1; }

# 2. Our sources beside them; MBeanMaker compiles the lot and adds the bean
#    infos, schema and binding files WebLogic reads when it loads the jar.
cp -R "$src"/. "$work/files/"
"$jdk/bin/java" -cp "$weblogic" -Dfiles="$work/files" -DMJF="$jar" \
    weblogic.management.commo.WebLogicMBeanMaker > "$work/mjf.log" 2>&1 \
    || { cat "$work/mjf.log" >&2; exit 1; }

echo "mbeanmaker: built $jar with $jdk"
