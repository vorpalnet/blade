package org.vorpal.blade.applications.portal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SignOutSamlTest {

	@Test
	void aSignInOnASamlServerGoesToSingleLogout() {
		assertTrue(SignOut.samlSignIn(true, "CLIENT_CERT,FORM", true));
	}

	@Test
	void theFrameworksOwnIdentityDomainSignInSignsOutItsOwnWay() {
		assertFalse(SignOut.samlSignIn(true, "OIDC", true));
	}

	@Test
	void withoutAServiceProviderOrASignInThereIsNoSingleLogout() {
		assertFalse(SignOut.samlSignIn(true, "CLIENT_CERT,FORM", false));
		assertFalse(SignOut.samlSignIn(false, "CLIENT_CERT,FORM", true));
	}
}
