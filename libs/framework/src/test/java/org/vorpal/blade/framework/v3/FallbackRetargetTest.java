package org.vorpal.blade.framework.v3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;

import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v2.logging.CapturingLogger;
import org.vorpal.blade.framework.sip.DetachedApplicationSession;
import org.vorpal.blade.framework.sip.DetachedRequest;
import org.vorpal.blade.framework.sip.DetachedResponse;
import org.vorpal.blade.framework.sip.DetachedSipFactory;
import org.vorpal.blade.framework.sip.DetachedSipSession;
import org.vorpal.blade.framework.sip.DetachedSipURI;

/// A destination that fails, then a fallback to a second destination: the
/// sequence of a hunt such as cloud-routing's destination, then default
/// destination. The fallback must be a new initial INVITE to the second URI,
/// not a request on the failed leg's dialog.
///
/// It is, because a B2BUA links the caller's session to the callee's only when
/// it relays a 2xx (`copyContent(SipServletMessage, SipServletResponse)`): a
/// relayed provisional and an unrelayed failure leave the caller unlinked, so
/// [Callflow#createRequest(javax.servlet.sip.URI,SipServletRequest)] goes to the
/// factory with the new URI.
class FallbackRetargetTest {

	private static final String LINKED_SESSION = "LINKED_SESSION";

	@BeforeAll
	static void installContainerStandIns() {
		org.vorpal.blade.framework.Callflow.setSipFactory(new DetachedSipFactory());
		org.vorpal.blade.framework.Callflow.setSipLogger(new CapturingLogger());
	}

	@AfterAll
	static void removeContainerStandIns() {
		org.vorpal.blade.framework.Callflow.setSipFactory(null);
		org.vorpal.blade.framework.Callflow.setSipLogger(null);
	}

	@Test
	void fallbackAfterAFailureGoesToTheNewDestination() throws Exception {
		DetachedApplicationSession appSession = new DetachedApplicationSession("test");
		DetachedSipSession callerSession = new DetachedSipSession(appSession);
		DetachedRequest callerInvite = new DetachedRequest(appSession, "INVITE");
		callerInvite.setSession(callerSession);
		callerInvite.setRequestURI(new DetachedSipURI("sip:8005550100@sbc.example.com"));

		// First destination.
		SipServletRequest first = Callflow.createRequest(new DetachedSipURI("sip:19933001@dest-a.example.com"),
				callerInvite);
		assertEquals("sip:19933001@dest-a.example.com", first.getRequestURI().toString());

		// It rings: the 180 is relayed to the caller.
		SipServletResponse ringing = new DetachedResponse(first, 180);
		Callflow.copyContentAndHeaders(ringing, callerInvite.createResponse(180));
		assertNull(callerSession.getAttribute(LINKED_SESSION), "a relayed 180 must not link the caller");

		// Then it fails; the failure is not relayed, the callflow falls back.
		SipServletRequest fallback = Callflow
				.createRequest(new DetachedSipURI("sip:19933002@dest-b.example.com"), callerInvite);

		assertNotSame(first.getSession(), fallback.getSession(), "the fallback must be a new dialog");
		assertEquals("sip:19933002@dest-b.example.com", fallback.getRequestURI().toString(),
				"the fallback must go to the new destination");
	}
}
