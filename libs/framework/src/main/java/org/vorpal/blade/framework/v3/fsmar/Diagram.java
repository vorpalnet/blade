package org.vorpal.blade.framework.v3.fsmar;

import java.io.Serializable;
import java.util.HashMap;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/// Flow editor layout carried inside the FSMAR 3 config — geometry and the
/// ingress role only, never routing semantics. The AppRouter ignores it
/// entirely; deleting it costs nothing but the saved layout (the editor
/// auto-lays-out whatever has no stored placement).
///
/// - [#getStates]: position per vertex, keyed by state name. **Legacy.** The
///   editor lays a config out on open, so a stored grid never reaches the
///   canvas; it no longer writes this, and a save drops whatever an older file
///   carried. Still read, so those files open without complaint.
/// - [#getIngresses]: which states are ingress entry points and each one's
///   source-match. An ingress is a real FSMAR state (its own selectors and
///   transitions); the `"null"` state is the implicit default ingress
///   ("any source") and is not listed here. The editor renders listed states
///   as ingress clouds and recognizes the generated source-dispatch
///   transitions on `"null"` (those whose `next` is a listed ingress) as
///   classification plumbing rather than drawn arrows.
/// - [#getEgresses]: the exit points — where the call leaves OCCAS. The mirror
///   of ingresses: each carries the routes the editor bakes onto the terminal
///   transitions that target it (whose `next` becomes `null`); the exit kind
///   is derived from topology, and an egress with no routes is the downstream
///   exit (nothing pushed). The editor renders these as egress clouds.
/// - [#getGroups]: the composite states the editor draws as one box each and
///   opens into a page of their own. Membership only; see [Group].
/// - [#getPlans]: names written on transitions, so the editor can show one
///   kind of caller's boxes and arrows at a time; see [Plan].
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({ "states", "ingresses", "egresses", "groups", "plans" })
public class Diagram implements Serializable {
	private static final long serialVersionUID = 1L;

	private HashMap<String, Placement> states;
	private HashMap<String, Ingress> ingresses;
	private HashMap<String, Egress> egresses;
	private HashMap<String, Group> groups;
	private HashMap<String, Plan> plans;

	@JsonPropertyDescription("Legacy vertex positions, keyed by state name. The editor lays out on open and no longer writes these; a save drops them.")
	public HashMap<String, Placement> getStates() {
		return states;
	}

	public void setStates(HashMap<String, Placement> states) {
		this.states = states;
	}

	@JsonPropertyDescription("Ingress entry states (state name -> source-match); 'null' is the implicit default ingress and is not listed")
	public HashMap<String, Ingress> getIngresses() {
		return ingresses;
	}

	public void setIngresses(HashMap<String, Ingress> ingresses) {
		this.ingresses = ingresses;
	}

	@JsonPropertyDescription("Egress exit nodes (name -> routes + route-modifier); where the call leaves OCCAS")
	public HashMap<String, Egress> getEgresses() {
		return egresses;
	}

	public void setEgresses(HashMap<String, Egress> egresses) {
		this.egresses = egresses;
	}

	@JsonPropertyDescription("Groups (name -> parent group + members): composite states the Flow editor draws as one box and opens into a page")
	public HashMap<String, Group> getGroups() {
		return groups;
	}

	public void setGroups(HashMap<String, Group> groups) {
		this.groups = groups;
	}

	@JsonPropertyDescription("Plans (name -> the transitions it is written on): the Flow editor shows one kind of caller's boxes and arrows at a time")
	public HashMap<String, Plan> getPlans() {
		return plans;
	}

	public void setPlans(HashMap<String, Plan> plans) {
		this.plans = plans;
	}

}
