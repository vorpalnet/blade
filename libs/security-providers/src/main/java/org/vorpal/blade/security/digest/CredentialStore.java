package org.vorpal.blade.security.digest;

/// Where the asserter reads a user's HA1.
///
/// A store holds HA1 = H(username:realm:password) for the configured algorithm, never the
/// password. HA1 is password-equivalent for its realm, so a store must be readable only by
/// the server.
public interface CredentialStore {

	/// @return the user's HA1 as hex, or null when this store does not know the user
	/// @throws Exception when the store cannot be read; the asserter refuses the request
	String ha1(String username) throws Exception;
}
