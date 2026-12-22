# Shared Library (`blade-shared-3`)

The WebLogic shared library every BLADE application runs on: the BLADE framework plus every
third-party JAR BLADE needs, about 65 of them. Application WARs carry none of it. Each one
references the library from its own `weblogic.xml`:

```xml
<wls:library-ref>
    <wls:library-name>blade-shared-3</wls:library-name>
    <wls:specification-version>3.1.0</wls:specification-version>
    <wls:exact-match>false</wls:exact-match>
</wls:library-ref>
```

Because the framework lives here, a framework fix reaches every application when a new
library version is deployed and the application next restarts or redeploys, without
rebuilding it. A security scan of the dependency tree has one place to look.

A JAR that only one application uses may ride in that application's own `WEB-INF/lib` instead,
by overriding `packagingExcludes` in its POM; it doesn't belong in a library every application
loads.

## Versioning

| Field | Value | Meaning |
|---|---|---|
| `Extension-Name` | `blade-shared-3` | The compatibility line. A change that breaks 3.x applications gets a new name, `blade-shared-4`, so no application binds to it by accident. |
| `Specification-Version` | `blade.shared.version`, e.g. `3.1.0` | The library's version. Applications state their floor against it. |
| `Implementation-Version` | `3.1.0.<UTC build time>`, e.g. `3.1.0.20261202125012` | Which build: every build is its own version. |

An application's `specification-version` is its floor: the oldest library it runs on. With
`exact-match` false, WebLogic binds it to the newest deployed version at or above the floor, and
refuses to deploy it when no deployed version qualifies. Raise an application's floor only when
it starts using something a newer framework added.

Versions are digits and dots only. WebLogic compares them number by number, and a version with
any other character (`3.1.0-b256`) can't be ranked, so "newest" stops resolving once two
versions are deployed.

### Every build is its own version

The `Specification-Version`, `blade.shared.version` in the parent POM, is **not** the project
revision. It is the floor applications state, and it changes only when applications need
something a newer framework added.

The `Implementation-Version` adds the UTC build time, `yyyymmddHHMMSS`. Every build therefore
has its own identity, so a library deploy never collides with one already deployed: it goes in
beside it, and each application binds to the newest version when it is next deployed. A
timestamp, not a build counter, because WebLogic ranks versions numerically: counters from two
build machines can't be compared, and a counter that restarts from a tag repeats.

The build also fingerprints the library's contents and writes the digest into the WAR as
`META-INF/blade-shared.digest`. The digest covers the name, CRC-32 and size of every entry in
every bundled JAR, and leaves out build dates and JAR file names, so two builds of the same code
agree. `deploy.sh` records it on each library it deploys and uses it two ways:

- **A rebuild of unchanged contents is skipped** (`LIBRARY_UNCHANGED`): the version already
  deployed serves, so redeploying a build adds nothing to the domain.
- **Old versions are pruned.** After a deploy it keeps the newest two versions for rollback and
  undeploys older ones no application references. WebLogic refuses to undeploy a version an
  application still references, so those stay until their applications move on.

## What's inside

The BLADE framework (`vorpal-blade-library-framework`) · Jackson (core, XML/YAML formats, JAX-RS
providers) · Swagger/OpenAPI (core, parser, JAX-RS integration) · JSON Schema (victools
generator, networknt validator) · JSONPath · SLF4J (api + simple) · Nimbus OAuth 2.0 / JWT ·
OkHttp · Apache Commons (email, collections4, lang3, io) · Jakarta EE APIs (mail, activation,
validation, JAXB) · Woodstox/StAX · JSP standard taglibs · smaller libraries (gson, ipaddress,
classgraph, snakeyaml).

One deliberate exclusion: **xalan is `provided`, never bundled.** The JDK and WebLogic supply it,
and bundling it breaks the WebLogic Admin Console with
`NoClassDefFoundError: OutputPropertiesFactory`.

## How the build works

- The `<prefer-application-packages>` block in `weblogic.xml` is **generated at build time** by
  scanning the bundled JARs. Never edit it by hand.
- A `<prefer-application-resources>` entry pins the SLF4J provider registration, because
  OCCAS 8.2/8.3 ship an incompatible `slf4j-nop` in `wlserver/modules/` that would otherwise
  pre-empt the bundled provider.
- Multi-release class files above the target Java version are stripped from the bundled JARs,
  preventing `UnsupportedClassVersionError` on older JDKs.
- The digest and version step above runs last.

## Deployment

Deployed to **both** the AdminServer and the engine cluster: WebLogic shared libraries are
scoped to deployment targets, and both tiers host referencing WARs. Whole-environment order is
shared → fsmar → admin → services (see [DEPLOYING.md](../../DEPLOYING.md)); undeploy is the
reverse, so the library goes last.

A new version deploys **beside** the old one. A running application keeps the version it bound
to until it restarts or redeploys, and WebLogic refuses to undeploy a version an application
still references. The older `blade-shared` library (third-party JARs only) stays deployed for
WARs built before the framework moved here, since they carry their own framework, until the last
of them is rebuilt.

Failure signatures worth knowing:

- An application refuses to deploy with an unresolved library reference: no deployed
  `blade-shared-3` is at or above its floor, or the library isn't targeted to that server.
- `NoClassDefFoundError` in an application: the library isn't deployed to that app's target.
- `ClassCastException: class X cannot be cast to class X`: a WAR is bundling a JAR that also
  lives in the library; restore the skinny-WAR packaging.

## Bundling into each WAR instead (`blade.libraries=war`)

A site that won't deploy a shared library can have every WAR carry the library's contents
itself. This is a build setting, not a source change:

| Setting | Where the framework and its JARs live | Ships `blade-shared-3.war` |
|---|---|---|
| `blade.libraries=shared` (default) | in this library, referenced from each WAR's `weblogic.xml` | yes |
| `blade.libraries=war` | inside every WAR in `dist/`, each WAR inside an EAR too | no |

Set it with `./build.sh --libraries=war` for one build, or `blade.libraries=war` in the
selection conf (`./build.conf`, or the file named by `--conf=`). A consumer repository
states it in its own checked-in config and passes it through.

The build still compiles skinny WARs. With `war`, after the Maven reactor finishes,
[`bundle.sh`](bundle.sh) rewrites each WAR copied to `dist/` whose `weblogic.xml` references
`blade-shared-*`:

- every JAR in this library's `WEB-INF/lib` goes into the WAR's `WEB-INF/lib` (a JAR of the
  same file name already there is kept);
- the `library-ref` comes out of its `weblogic.xml`, and this library's
  `prefer-application-packages` and `prefer-application-resources` go into its
  `container-descriptor`, so the bundled Jackson, slf4j and the rest still win over
  WebLogic's own copies. A WAR that sets `prefer-web-inf-classes` gets only the resources
  entry, since that switch already prefers its own classes.

So a bundled WAR runs on exactly what the library would have given it, from the same build:
the same JARs, multi-release classes already stripped, the same class-loading filter. WARs
that don't reference the library (the library itself, static-content WARs) are left alone,
and `target/` keeps the skinny WARs.

What it costs:

- Each bundled WAR grows by the library's size, about 20 MB; the admin EAR goes from about
  46 MB to about 350 MB, since each of its WARs carries its own copy.
- Each application loads its own copy of every class, as it already does from a web-app
  library reference, so memory per application is about the same; disk and deploy time grow.
- A framework fix reaches an application only when that application is rebuilt and
  redeployed.

There is no EAR-level variant (one copy in the EAR's `APP-INF/lib`): classes there load once
for the whole EAR, so every application in it would share the framework's static state,
`AsyncSipServlet.sipLogger` among it. Under the library and under `war`, each application
has its own.

## Related modules

- [Framework library](../framework/README.md): the framework this library carries
- [BLADE](../../README.md): project home

## Maven Coordinates

```xml
<groupId>org.vorpal.blade</groupId>
<artifactId>vorpal-blade-library-shared</artifactId>
```
