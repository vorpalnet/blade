package org.vorpal.blade.framework.v3.misheard;

import javax.ejb.Remote;

/// Where a media server gets the misheard-word list: the published entries as
/// [MisheardFile] text. The application that keeps the list (the recordings
/// application) exposes it by packaging a one-line subclass of
/// [MisheardSourceBean]; the Gryphon adapter on each media server calls it through
/// a cluster-aware stub, so no media server reads the database.
@Remote
public interface MisheardSource {
	/// Bean name, and the last segment of the portable JNDI name
	/// `java:global/<app>/MisheardSource!org.vorpal.blade.framework.v3.misheard.MisheardSource`.
	String BEAN_NAME = "MisheardSource";

	/// The published entries as the media server's file.
	String published() throws Exception;
}
