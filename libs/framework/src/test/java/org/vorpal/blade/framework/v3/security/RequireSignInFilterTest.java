package org.vorpal.blade.framework.v3.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v2.config.RouterConfig;
import org.vorpal.blade.framework.v3.configuration.Configuration;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

/// Off, everything passes; on, an unsigned caller is asked to sign in, except a
/// preflight and the API's description. A router file gains the setting
/// unchanged.
class RequireSignInFilterTest {

	@AfterEach
	void off() {
		RequireSignInFilter.setRequired(false);
	}

	/// Runs one request; returns {passed on, asked to sign in}.
	private static boolean[] run(String method, String uri, boolean answerSignIn) throws Exception {
		AtomicBoolean asked = new AtomicBoolean(), passed = new AtomicBoolean();
		HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(RequireSignInFilterTest.class.getClassLoader(),
				new Class<?>[] { HttpServletRequest.class }, (p, m, a) -> {
					switch (m.getName()) {
					case "getMethod":
						return method;
					case "getRequestURI":
						return uri;
					case "authenticate":
						asked.set(true);
						return answerSignIn;
					default:
						return null;
					}
				});
		HttpServletResponse resp = (HttpServletResponse) Proxy.newProxyInstance(RequireSignInFilterTest.class.getClassLoader(),
				new Class<?>[] { HttpServletResponse.class }, (p, m, a) -> null);
		new RequireSignInFilter().doFilter(req, resp, (q, s) -> passed.set(true));
		return new boolean[] { passed.get(), asked.get() };
	}

	@Test
	void offPassesEverything() throws Exception {
		boolean[] r = run("POST", "/outbound/resources/api/call", false);
		assertTrue(r[0]);
		assertFalse(r[1]);
	}

	@Test
	void onAsksAndOnlyASignedInCallerPasses() throws Exception {
		RequireSignInFilter.setRequired(true);
		boolean[] refused = run("GET", "/outbound/resources/api/call", false);
		assertFalse(refused[0], "no sign-in, no API");
		assertTrue(refused[1]);
		assertTrue(run("GET", "/outbound/resources/api/call", true)[0], "signed in, through");
		assertTrue(run("OPTIONS", "/outbound/resources/api/call", false)[0], "a CORS preflight passes");
		assertTrue(run("GET", "/outbound/resources/openapi.json", false)[0], "the API's description passes");
	}

	@Test
	void aRouterFileGainsTheSettingUnchanged() throws Exception {
		ObjectMapper mapper = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
		RouterConfig r = mapper.readValue("{\"selectors\":[],\"maps\":[]}", RouterConfig.class);
		assertTrue(r instanceof Configuration);
		assertEquals(null, r.getRequireSignIn(), "absent stays absent: off");
		assertFalse(mapper.writeValueAsString(r).contains("requireSignIn"), "and is not written back");
		assertTrue(mapper.readValue("{\"requireSignIn\":true}", RouterConfig.class).getRequireSignIn());
	}
}
