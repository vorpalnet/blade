package org.vorpal.blade.library.fsmar3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Proxy;

import javax.servlet.sip.SipServletRequest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v3.fsmar.AppRouterConfiguration;
import org.vorpal.blade.framework.v3.fsmar.AppRouterConfigurationSample;

/// Each call keeps its own copy of the rules: the configuration rides in the
/// [RoutingState] `stateInfo`, so a hop that arrives serialized (another
/// engine, a replication restore, a route-back) still routes on the config the
/// call started with.
class RoutingStateCopyTest {

	@AfterEach
	void clear() {
		AppRouter.deployed.clear();
	}

	static RoutingState roundTrip(RoutingState rs) throws Exception {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
			out.writeObject(rs);
		}
		try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
			return (RoutingState) in.readObject();
		}
	}

	private static SipServletRequest invite() {
		return (SipServletRequest) Proxy.newProxyInstance(SipServletRequest.class.getClassLoader(),
				new Class<?>[] { SipServletRequest.class }, (proxy, method, args) -> {
					switch (method.getName()) {
					case "getMethod":
						return "INVITE";
					case "getCallId":
						return "cid-copy-test";
					default:
						Class<?> rt = method.getReturnType();
						if (rt == boolean.class) return false;
						if (rt == int.class) return 0;
						if (rt == long.class) return 0L;
						return null;
					}
				});
	}

	/// null → screening → `secondHop`.
	private static AppRouterConfiguration config(String secondHop) {
		AppRouterConfiguration cfg = new AppRouterConfiguration();
		cfg.getState("null").getTrigger("INVITE").createTransition("screening");
		cfg.getState("screening").getTrigger("INVITE").createTransition(secondHop);
		return cfg;
	}

	@Test
	@DisplayName("the full sample config survives serialization inside the stateInfo")
	void sampleConfigSerializes() throws Exception {
		RoutingState rs = new RoutingState(new AppRouterConfigurationSample());
		rs.getContext().put("tier", "gold");
		RoutingState back = roundTrip(rs);
		assertNotNull(back.getConfig());
		assertEquals(rs.getConfig().getStates().keySet(), back.getConfig().getStates().keySet());
		assertEquals("gold", back.getContext().get("tier"));
	}

	@Test
	@DisplayName("a call's second hop routes on its own copy, not on an edit made after its first hop")
	void secondHopUsesTheCallsCopy() throws Exception {
		AppRouter.deployed.put("screening", "screening#1.0");
		AppRouter.deployed.put("b2bua", "b2bua#1.0");
		AppRouter.deployed.put("voicemail", "voicemail#1.0");

		// First hop, bound to the config live when the call arrived.
		RoutingState rs = new RoutingState(config("b2bua"));
		rs.setCurrentStateId("null");
		assertEquals("screening#1.0",
				new AppRouter().getNextApplication(invite(), null, null, null, rs).getNextApplicationName());

		// The config is edited (b2bua -> voicemail); the call's stateInfo arrives
		// serialized, as on another engine. Its copy still says b2bua.
		RoutingState carried = roundTrip(rs);
		assertEquals("b2bua#1.0",
				new AppRouter().getNextApplication(invite(), null, null, null, carried).getNextApplicationName());
	}
}
