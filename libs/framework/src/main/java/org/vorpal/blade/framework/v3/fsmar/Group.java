package org.vorpal.blade.framework.v3.fsmar;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/// A group of states in the Flow editor: a UML composite state that the editor
/// draws as one box and opens, on a double-click, into a page of its own.
/// Groups nest through [#getParent], so a page can hold groups that open into
/// further pages.
///
/// Pure presentation metadata in [Diagram#getGroups]: the AppRouter never reads
/// it. The state machine stays one flat map of state ids, so a transition into
/// a group is an ordinary transition into one of its member states, and a
/// config with its groups deleted routes exactly as before. To give a group its
/// own copy of an application, give the member state a distinct id and the
/// shared [State#getApp].
///
/// A name in [#getMembers] is a state id (an ingress is one) or an egress name.
/// The `"null"` state, the default entry, is never a member: it is where every
/// initial request starts, so it stays on the top page.
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({ "parent", "members" })
public class Group implements Serializable {
	private static final long serialVersionUID = 1L;

	private String parent;
	private List<String> members = new ArrayList<>();

	/// The enclosing group's name, or absent for a group on the top page.
	@JsonPropertyDescription("Enclosing group's name; absent for a group on the top page")
	public String getParent() {
		return parent;
	}

	public Group setParent(String parent) {
		this.parent = parent;
		return this;
	}

	/// The state ids and egress names drawn inside this group. Groups inside
	/// it are not listed here; each names this group as its [#getParent].
	@JsonPropertyDescription("State ids and egress names drawn inside this group")
	public List<String> getMembers() {
		return members;
	}

	public void setMembers(List<String> members) {
		this.members = (members != null) ? members : new ArrayList<>();
	}

	public Group addMember(String name) {
		members.add(name);
		return this;
	}

}
