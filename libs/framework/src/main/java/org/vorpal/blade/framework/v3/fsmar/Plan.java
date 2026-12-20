package org.vorpal.blade.framework.v3.fsmar;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/// A plan in the Flow editor: a name, such as "Gold", written on the transitions
/// where a kind of caller splits off. The plan is those transitions and
/// everything after them: a transition with no name of its own belongs to the
/// plans of the transitions that lead into its state, and a named transition
/// after another plan's reads as a plan inside it ("Gold › Spanish").
///
/// Pure presentation metadata in [Diagram#getPlans], keyed by the plan's name:
/// the AppRouter never reads it, and a config with its plans deleted routes
/// exactly as before. The editor uses plans to show one kind of caller's boxes
/// and arrows at a time.
///
/// A tagged transition is named by what it is, not by its position in the
/// trigger, so reordering a trigger by hand does not move a name onto another
/// transition. A transition edited by hand so it no longer matches simply loses
/// the name.
@JsonInclude(JsonInclude.Include.NON_EMPTY)
@JsonPropertyOrder({ "transitions" })
public class Plan implements Serializable {
	private static final long serialVersionUID = 1L;

	private List<TransitionRef> transitions = new ArrayList<>();

	/// The transitions this plan's name is written on.
	@JsonPropertyDescription("The transitions this plan's name is written on")
	public List<TransitionRef> getTransitions() {
		return transitions;
	}

	public void setTransitions(List<TransitionRef> transitions) {
		this.transitions = (transitions != null) ? transitions : new ArrayList<>();
	}

	public Plan addTransition(TransitionRef ref) {
		transitions.add(ref);
		return this;
	}

	/// One transition, by its state, SIP method, target and condition.
	@JsonInclude(JsonInclude.Include.NON_EMPTY)
	@JsonPropertyOrder({ "state", "method", "next", "when" })
	public static class TransitionRef implements Serializable {
		private static final long serialVersionUID = 1L;

		private String state;
		private String method;
		private String next;
		private String when;

		/// The state the transition leaves from.
		@JsonPropertyDescription("State id the transition leaves from")
		public String getState() {
			return state;
		}

		public TransitionRef setState(String state) {
			this.state = state;
			return this;
		}

		/// The trigger's SIP method.
		@JsonPropertyDescription("SIP method of the trigger the transition is in")
		public String getMethod() {
			return method;
		}

		public TransitionRef setMethod(String method) {
			this.method = method;
			return this;
		}

		/// The state the transition goes to, or for a transition that leaves
		/// OCCAS, the name of the exit in [Diagram#getEgresses].
		@JsonPropertyDescription("Target state id, or the egress name for a transition that leaves OCCAS")
		public String getNext() {
			return next;
		}

		public TransitionRef setNext(String next) {
			this.next = next;
			return this;
		}

		/// The transition's condition; absent when it has none.
		@JsonPropertyDescription("The transition's when condition; absent when it has none")
		public String getWhen() {
			return when;
		}

		public TransitionRef setWhen(String when) {
			this.when = when;
			return this;
		}
	}

}
