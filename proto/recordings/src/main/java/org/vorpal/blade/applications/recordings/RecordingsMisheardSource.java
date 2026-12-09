package org.vorpal.blade.applications.recordings;

import javax.ejb.Remote;
import javax.ejb.Stateless;

import org.vorpal.blade.framework.v3.misheard.MisheardSource;
import org.vorpal.blade.framework.v3.misheard.MisheardSourceBean;

/// Exposes the published misheard-word list to the media servers: each one's
/// Gryphon adapter calls it at start and once a day and writes the list for its
/// recognizer. An EJB is only discovered in a WAR's own classes, so this one-line
/// subclass lives here; everything it does is in [MisheardSourceBean].
@Stateless(name = MisheardSource.BEAN_NAME)
@Remote(MisheardSource.class)
public class RecordingsMisheardSource extends MisheardSourceBean {

	@Override
	protected String dataSource() {
		return RecordingsAPI.catalogDataSource();
	}
}
