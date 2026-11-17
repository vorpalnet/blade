package org.vorpal.blade.framework.cors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/// Origins match however the operator spelled them; only a real preflight is
/// answered here; every reply that depends on Origin says so.
class CorsFilterTest {

	/// What the filter did with one request.
	static final class Reply {
		final Map<String, List<String>> headers = new HashMap<>();
		int status = 200;
		boolean passedOn;

		String one(String name) {
			List<String> v = headers.get(name);
			return v == null ? null : String.join(", ", v);
		}
	}

	@AfterEach
	void clear() {
		System.clearProperty(CorsFilter.ALLOWED_ORIGINS_PROPERTY);
		CorsSettings.reset();
	}

	private static Reply run(String allowed, String method, Map<String, String> requestHeaders) throws Exception {
		System.setProperty(CorsFilter.ALLOWED_ORIGINS_PROPERTY, allowed);
		CorsSettings.reset();   // no blade-cors.json in the test's directory: the property applies
		CorsFilter f = new CorsFilter();
		f.init(null);
		Reply r = new Reply();
		HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(CorsFilterTest.class.getClassLoader(),
				new Class<?>[] { HttpServletRequest.class }, (p, m, a) -> {
					switch (m.getName()) {
					case "getMethod":
						return method;
					case "getHeader":
						return requestHeaders.get(a[0]);
					default:
						return null;
					}
				});
		HttpServletResponse resp = (HttpServletResponse) Proxy.newProxyInstance(CorsFilterTest.class.getClassLoader(),
				new Class<?>[] { HttpServletResponse.class }, (p, m, a) -> {
					switch (m.getName()) {
					case "setHeader":
						r.headers.put((String) a[0], new ArrayList<>(List.of((String) a[1])));
						return null;
					case "addHeader":
						r.headers.computeIfAbsent((String) a[0], k -> new ArrayList<>()).add((String) a[1]);
						return null;
					case "setStatus":
						r.status = (Integer) a[0];
						return null;
					default:
						return null;
					}
				});
		f.doFilter(req, resp, (q, s) -> r.passedOn = true);
		return r;
	}

	@Test
	void anOriginMatchesHoweverItWasSpelled() throws Exception {
		Reply r = run("https://Portal.Example.com:443/", "GET", Map.of("Origin", "https://portal.example.com"));
		assertEquals("https://portal.example.com", r.one("Access-Control-Allow-Origin"), "the browser's own spelling");
		assertEquals("true", r.one("Access-Control-Allow-Credentials"));
		assertTrue(r.passedOn);
		assertEquals("https://portal.example.com:8443", CorsFilter.normalize("HTTPS://portal.example.com:8443/x"));
		assertNull(CorsFilter.normalize("null"));
	}

	@Test
	void anotherOriginGetsNoGrantButStillVaries() throws Exception {
		Reply r = run("https://portal.example.com", "GET", Map.of("Origin", "https://evil.example.net"));
		assertNull(r.one("Access-Control-Allow-Origin"));
		assertEquals("Origin", r.one("Vary"));
		assertTrue(r.passedOn);
	}

	@Test
	void aPreflightIsAnsweredHere() throws Exception {
		Reply r = run("https://portal.example.com", "OPTIONS", Map.of("Origin", "https://portal.example.com",
				"Access-Control-Request-Method", "POST", "Access-Control-Request-Headers", "authorization, content-type",
				"Access-Control-Request-Private-Network", "true"));
		assertFalse(r.passedOn);
		assertEquals(204, r.status);
		assertEquals("POST", r.one("Access-Control-Allow-Methods"));
		assertEquals("authorization, content-type", r.one("Access-Control-Allow-Headers"));
		assertEquals("true", r.one("Access-Control-Allow-Private-Network"));
	}

	@Test
	void aPlainOptionsGoesToTheApplication() throws Exception {
		Reply r = run("https://portal.example.com", "OPTIONS", Map.of("Origin", "https://portal.example.com"));
		assertTrue(r.passedOn, "no Access-Control-Request-Method: not a preflight");
	}

	@Test
	void unsetIsANoOp() throws Exception {
		Reply r = run("", "GET", Map.of("Origin", "https://portal.example.com"));
		assertTrue(r.headers.isEmpty());
		assertTrue(r.passedOn);
	}
}
