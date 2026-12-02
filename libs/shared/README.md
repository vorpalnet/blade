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
| `Implementation-Version` | the same, or `3.1.0.<build>` for a dev build | Which build of that version. |

An application's `specification-version` is its floor: the oldest library it runs on. With
`exact-match` false, WebLogic binds it to the newest deployed version at or above the floor, and
refuses to deploy it when no deployed version qualifies. Raise an application's floor only when
it starts using something a newer framework added.

Versions are digits and dots only. WebLogic compares them number by number, and a version with
any other character (`3.1.0-b256`) can't be ranked, so "newest" stops resolving once two
versions are deployed.

### The version is pegged

`blade.shared.version` in the parent POM is **not** the project revision. It changes only when
the framework or a bundled JAR changes. A BLADE release that touched neither keeps the library
version already deployed, so there is nothing new to deploy or restart.

To keep that honest, the build fingerprints the library's contents and writes the digest into
the WAR as `META-INF/blade-shared.digest`. The digest covers the name, CRC-32 and size of every
entry in every bundled JAR, and leaves out build dates and JAR file names, so two builds of the
same code agree. It is compared with `released.digest` in this directory, the version and digest
of the last release:

| Build | Contents match the release | Contents differ | Version not yet released |
|---|---|---|---|
| `--prod` | version as is | **fails:** bump `blade.shared.version` | writes `released.digest`; commit it with the release |
| dev | version as is | `<version>.<build>`, with a warning | `<version>.<build>` |

A dev build that differs from the release gets its own identity, so `deploy.sh` deploys it
beside the release instead of skipping it as already deployed, and removes older dev versions
that no application references. Released versions are never removed by the tooling, so a
rollback is always available.

### Releasing a library change

1. Bump `blade.shared.version` in the parent `pom.xml`.
2. `./build.sh --prod` records the new version in `released.digest`.
3. Commit `released.digest` with the release.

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

## Related modules

- [Framework library](../framework/README.md): the framework this library carries
- [BLADE](../../README.md): project home

## Maven Coordinates

```xml
<groupId>org.vorpal.blade</groupId>
<artifactId>vorpal-blade-library-shared</artifactId>
```
