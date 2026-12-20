# Flow — FSMAR Callflow Editor

Javadocs: `/blade/javadoc/flow/` on the Admin Portal

A browser diagram editor for FSMAR application-router configurations, served at
`/blade/flow`. Design SIP callflows visually as state machines — trigger, task, and
transition nodes on an mxGraph canvas — and publish the result to the running cluster.
The diagram round-trips with the FSMAR JSON: import, edit, export, publish.

Flow and the [Configurator](../configurator/README.md) divide the work on `fsmar.json`:
Flow edits the topology (states, transitions, routes) visually; the Configurator's
schema-driven forms cover everything else.

## Opening and saving

The toolbar's Open button lists everything there is to open: the live `fsmar.json`, the
generated sample, and the saved flows under `config/custom/vorpal/_flows/`. Config is
edited on the admin server and pushed to the engines from there, so the domain file is the
live configuration; the rarer per-cluster and per-server overlays stay behind the
Configuration pull-down in the save dialog. A saved flow is an ordinary FSMAR 3 file under
a name of its own (`demo1.json`), kept so a staged routing change, or a demo, can be
reopened later. Nothing in `_flows/` is live: opening one fills the canvas and changes no
call.

Saving is the same list in reverse. Name the file and it lands in the library; name it
`fsmar.json` and it publishes to the selected target instead, through the same diff and
confirmation the Save to fsmar button uses. `FlowFiles` validates every name (letters,
digits, dot, dash and underscore, ending in `.json`), so a save cannot escape the library
directory, and saves go through `VersionedFileStore` like every other config write.

## Layout on open, and redrawing the arrows

Opening a config lays the diagram out: states ranked left to right, transitions routed, and
the whole thing scaled to fit the canvas. Every config therefore reads the same way,
however it was written, and it arrives whole rather than part-way off the edge.

The fit is to the part of the canvas nothing is floating over. The toolbar and the
inspector are drawn on top of the graph, not beside it, so fitting to the container's own
width would tuck states behind a panel. Resizing the window re-fits, and the magnifier
button does the same fit on demand. Nothing is magnified past 100%.

Because of that, a config no longer carries coordinates. The editor does not write
`diagram.states`, and saving a file that has them drops them: a stored grid that never
reaches the canvas is only something for a save to rewrite. Older files still open, their
positions ignored. What `diagram` does carry is topology the editor cannot infer, the
ingress and egress clouds, and that is written as before.

Arrows leaving or entering one side of a box spread down that side in the order they
travel, so fifteen arrows out of the default entry start from fifteen points, not one.
A state with more than three neighbours on one side grows taller to keep the ends apart.
Each arrow's label then slides along its arrow, or steps beside it, to the spot where it
covers no box and no other label. A box with no arrows at all goes in a column at the right
rather than under the diagram, so it never makes the page taller and the fit smaller.

The consequence worth knowing: boxes you move by hand last until the next open.

The toolbar's redraw button is the position-preserving alternative. It drops stale bend
points, any anchor pinned to a box face and any polyline override, lets the stylesheet's
router lay each edge out again from where the boxes actually are, and fans apart
transitions that share both ends. No box moves.

Neither pass chooses which face of a box an edge attaches to. Pinning that per edge reads
well on a sketch and badly on a real config: every arrow into a state converges on one
point, and a later auto-layout inherits the pins and draws a starburst. Auto-position
clears that routing before it runs, for the same reason.

## Groups

A group is a UML composite state: one box, marked with the two-linked-boxes
decomposition icon, that opens on a double-click into a page of its own. Groups nest, and
a breadcrumb trail above the canvas leads back up. Select some boxes and press Group to
make one, or press Group with nothing selected for an empty one to draw inside; name it
in the inspector. Drop a box onto a group's box to move it in, and right-click a box on
a group's page for "Move to the page above" to move it out. Ungroup puts the boxes back on
the page. Hovering a group's box lists what is inside.

A group's page shows everything that enters and leaves it. A state on another page that
shares an arrow with this one appears as a dashed stand-in box, arrows in on the left and
arrows out on the right; double-click it to go to the real box. Selecting a stand-in edits
the real state or transition in the inspector, and drawing an arrow to a stand-in draws it
to the real state. Stand-ins exist only while the page is open: they are never saved and
never count as an edit. The Route Simulator lights up a route through a closed group on
the group's box, and through another page on that page's stand-ins.

A state with transitions out and none in is entered only by requests its own application
sends: FSMAR starts that walk at the sender's state. Such a state gets the UML initial dot,
an arrow labelled `sent by tpcc`, on whichever page shows it or the group box holding it.
Like stand-ins, the dots are drawn only.

Arrows that run between the same two boxes in the same direction draw as one, labelled
with their methods (`INVITE ×3 · MESSAGE`); hovering lists each transition and its
condition. Click the arrow and it fans out into the separate transitions, each selectable
and editable; click elsewhere and it merges again. An arrow into a member of a group
counts as an arrow into the group's box, which is where a busy top page merges most. The
View panel's first checkbox turns merging off. Like groups, it changes only the drawing.

Groups are drawing only. The config stays one flat map of states, and `diagram.groups`
records which states and exits sit in which group, so the App Router routes a config the
same with or without its groups. An arrow into a group's box is a transition into one of
the states inside it. The default entry stays on the top page.

## Plans

A plan is a name for a kind of caller, written on the arrow where those callers split
off. Select the arrow from screening to premium, type `Gold` in its Plan box, and that
arrow and everything after it is the Gold plan. An arrow with no name of its own takes
the plans of the arrows leading into the box it leaves, so naming one arrow is usually
enough. The same name may go on several arrows. A named arrow inside another plan reads
as a plan inside it: `Spanish` after `Gold` is listed as `Gold › Spanish`.

The Plans panel is a list of choices: Everything, then each plan, with plans inside
plans indented under their parent. Pick a plan and Flow hides every box and arrow
outside it, keeping the shared arrows that lead into it, and zooms to fit; pick
Everything to put the diagram and the zoom back. Showing changes nothing in the config
and adds no undo step. A plan's ✎ (or a double-click on its name) renames it on every
arrow in one undo step; its ▶ runs a caller through the Route Simulator with the
variables pinned to values that pass each named arrow's condition.

Plans never change routing. Each arrow's `when` is still the condition, and
`diagram.plans` records only which transitions carry which name, by state, method,
target and condition. A config routes the same with or without them, and an arrow
edited by hand so it no longer matches simply loses its name.

Two helpers write conditions: **build the condition from tests…** under an arrow's
When box writes "any of these sets, each all of these tests" (equals, is set, matches,
in subnet, …) without hand-typed `${}` or `||`; **Branch on a value…** on a state adds
one arrow per value of a variable, each named as a plan, plus an optional default.

## Publishing

Publish writes `config/custom/vorpal/fsmar.json` in the domain root through the
framework's `VersionedFileStore` — prior content lands in `.versions/` and is restorable
from the Configurator's version history. The FSMAR App Router's own `SettingsManager`
picks the change up on the engine tier; no App Router restart. Flow writes only the
domain-level file; per-cluster and per-server overlays remain the Configurator's job.

## Also in the box

- **FSMAR 2 conversion** — the framework's `Fsmar2Converter` translates legacy FSMAR 2
  configs; anything untranslatable becomes a fail-closed `when: "false"` transition tagged
  with a `REVIEW:` warning rather than silently changing behavior.
- **Validation, diff, and simulation** endpoints, so a config can be checked and dry-run
  before publish.
- **Live metrics and trace capture** from the engine tier over JMX — per-transition hit
  counts, and on-demand capture of routing traces (armed per engine).
- **Round-trip honesty** — unmapped JSON fields ride along in an `extra` attribute and are
  written back untouched; transition order is preserved (first match wins).

In-app documentation lives at `webapp/docs/` — concepts, editor guide, tutorial,
troubleshooting — served with the app itself.

## Related modules

- [libs/fsmar](../../libs/fsmar/README.md) — the App Router runtime this app configures
- [Framework v3 API](../../libs/framework/src/main/java/org/vorpal/blade/framework/v3/README.md) — home of the FSMAR configuration model (`v3.fsmar`)
- [admin/configurator](../configurator/README.md) — the other editor of `fsmar.json`
- [BLADE](../../README.md) — project home

## Maven Coordinates

```xml
<groupId>org.vorpal.blade</groupId>
<artifactId>vorpal-blade-admin-flow</artifactId>
```
