package org.vorpal.blade.library.fsmar3;

import org.vorpal.blade.framework.v3.fsmar.AppRouterConfiguration;

import java.io.Serializable;
import java.util.HashMap;
import java.util.Map;

/// The state FSMAR carries across App Router invocations via the JSR-289
/// `stateInfo` (the `Serializable` round-tripped on every hop of an initial
/// request's routing chain, and replicated across the cluster).
///
/// Holds what rides the JSR-289 `stateInfo`:
/// - [#context] — the accumulating bag of values the states' selectors have
///   extracted so far. Because it rides the `stateInfo`, values captured in an
///   early state remain available to conditions and `${}` route templates in
///   later states (capture-and-carry down the call-path).
/// - [#currentStateId] — the FSM state the call last routed INTO. Carried here
///   (not re-derived from the SIP session's application name) so the engine can
///   resume at the exact state — which lets two states share one application
///   (same `app`, different ids) and still be told apart on the next hop.
/// - [#config] — the configuration this call routes on. Bound on the call's
///   first hop and carried with the `stateInfo`, so every later hop, on this
///   engine or another, routes on the same rules even if the config is
///   edited meanwhile. A saved edit reaches new calls only.
///
/// Cost: a ROUTE_BACK transition BASE64s the `stateInfo`, config included,
/// into the Route header it pushes, so a route-back call carries the whole
/// config on the wire.
public class RoutingState implements Serializable {
	private static final long serialVersionUID = 2L;

	private AppRouterConfiguration config;
	private final HashMap<String, String> context;
	private String currentStateId;

	public RoutingState(AppRouterConfiguration config) {
		this.config = config;
		this.context = new HashMap<>();
	}

	/// The configuration this call routes on. Null only before the first hop
	/// binds it (or in a `stateInfo` from an FSMAR that did not carry it).
	public AppRouterConfiguration getConfig() {
		return config;
	}

	/// Binds the configuration this call routes on; called once, on the first
	/// hop.
	public void bindConfig(AppRouterConfiguration config) {
		this.config = config;
	}

	/// The state id the call last routed into — the state to resume from on the
	/// next App Router invocation. Null before the first routing decision.
	public String getCurrentStateId() {
		return currentStateId;
	}

	public void setCurrentStateId(String currentStateId) {
		this.currentStateId = currentStateId;
	}

	/// The mutable, accumulating extraction context. Wrapped in a
	/// [org.vorpal.blade.framework.v3.configuration.MemoryContext] each hop.
	public Map<String, String> getContext() {
		return context;
	}
}
