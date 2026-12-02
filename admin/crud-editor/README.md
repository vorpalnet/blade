# CRUD Editor

Javadocs: `/blade/javadoc/crud-editor/` on the Admin Portal

Author the CRUD rules in any v3 application's configuration through a purpose-built editor
at `/blade/crud-editor`, with a live preview that replays every unsaved change against a
sample SIP message: you see what a rule set will do before you save, and Save is separate
from Publish.

## The editor

Every v3 application runs CRUD rules from a `crud` section of its own configuration, on
each message it sends. The editor works on that section: `variables`, the enrichment
`pipeline` (connectors, selectors, translation tables), `defaultRuleSet` and `ruleSets`.
The *Rules for* picker lists every application whose generated schema carries the
section, which means any configuration on the v3 base that has started on a node; the
page opens the one last edited, else the first listed. Save splices the section into
`<app>.json` and writes the rest of the file back as it was; logging, session and every
other section stay in the Configurator (the page links there). Publish reloads that
application, via the framework's `ConfigPublisher` MBean path.

It edits all three of an application's files: the domain file and any cluster or server
file, listed beside the page in the order a server merges them. Variables, connectors and
rules are keyed by name, so a server file changes one value or one rule and inherits the
rest; *merged (read-only)* shows what a file runs and which file set each line, and the
toolbar says whether every running server holds what was saved. Each rule shows how many
messages it matched on the running servers. The page walks the three-step model
(pipeline selects, rule sets transform, preview proves) with an empty-pipeline starter
(sip and table connectors pre-shaped for dialed-number selection) and a built-in help
dialog explaining connectors, selectors, match strategies, rule filters, the `when`
grammar and the operation families. Every form is generated from the application's own
JSON Schema (`_schemas/<app>.jschema`), so new types and filters appear without editor
changes.

Save re-parses the section as the application would, so a section it couldn't load is
rejected. It also compiles every `when`, status range, regex, XPath and JsonPath, which on
a live call would only fail quietly, and lists what doesn't compile; each preview
refreshes that list. Save then encrypts `{CLEARTEXT}` credentials and writes through the
framework's `VersionedFileStore` (previous versions kept and restorable from the editor's
history panel).

A rule runs on every message the application sends. A rule whose `event` names `receive`
runs instead on each message as it arrives, before the application sees it. Narrow a rule
with `method`, `statusRange`, `leg` (`caller` or `callee`), `sdp` (`offer` or `answer`)
and `when`. The pipeline runs once, on a call's first incoming request; a call the
application starts itself takes the default rule set, where a `read` into a variable and a
`when` on later rules choose per message. The full filter and operation reference is the
`v3.crud` package javadoc.

An application named `crud` is never offered: that is a CRUD service (BLADE's retired one,
or a customer's own), whose rules are the whole of `crud.json` rather than a section.

## The preview

Two dry-runs, both against the unsaved draft, which the page sends whole with every
request; nothing is read from disk. **Selection** (`Auto-select from message`) runs the
enrichment pipeline against a pasted SIP request and reports which rule set it picks,
folding the extracted variables into the preview's *Inputs*. **Rule preview** replays a
sample SIP message through a chosen rule set and returns the transformed message, the ids
of the rules that fired, and the final session-variable snapshot. The preview engine is
the framework's `v3.crud` machinery, the same code every v3 application runs on the
messages it sends, so what you preview is what production does.

## Tests

*Save as test* keeps a preview's inputs and its result (refusal and output message) in
`config/custom/vorpal/_tests/<app>.json`. Saving the domain file runs the domain's tests
and refuses on a failure; a cluster or server file keeps its own. Back the `_tests`
directory up with the rest of `config/custom/vorpal`; engines never read it.

## Ask Claude

With the domain's AI assistant on, the top bar has an **Ask Claude** box. It opens one
conversation for the whole file: ask for a rule in plain words and Claude drafts it, or ask what
a rule does. It runs each candidate on the preview's sample message and against the saved tests
before proposing it. The proposal lands in its rule set as an ordinary unsaved edit, marked as an
AI draft; Save it, with all of Save's checks, or discard it. A follow-up ("make it 486 instead")
works on the rule the last answer drafted.

It is off until `blade-ai` is turned on and given an Anthropic API key, in the Configurator or by
`./install.sh <env> ai` (the same key serves the Configurator's own Use AI). A message sends the rule sets, the pipeline, the file's
variables, the sample message and your words to the model; secrets are never sent, and phone
numbers are masked unless `maskNumbers` is turned off.

## Roles

Unlike most admin apps (four roles), the CRUD Editor admits only **Admin** and
**Operator** — it exists to change routing data, so the read-mostly roles stay out.

## Related modules

- [retired/crud](../../retired/crud/README.md): the retired CRUD service these rules replaced
- [admin/configurator](../configurator/README.md) — publishes the config the preview reads
- [Framework v3 API](../../libs/framework/src/main/java/org/vorpal/blade/framework/v3/README.md) — home of the rule engine (`v3.crud`)
- [BLADE](../../README.md) — project home

## Maven Coordinates

```xml
<groupId>org.vorpal.blade</groupId>
<artifactId>vorpal-blade-admin-crud-editor</artifactId>
```
