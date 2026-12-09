package org.vorpal.blade.framework.v3.misheard;

/// [MisheardSource] over `BLADE_MISHEARD`. An EJB is only discovered in a WAR's own
/// classes, so the application keeping the list declares a subclass:
///
/// ```java
/// @Stateless(name = MisheardSource.BEAN_NAME)
/// @Remote(MisheardSource.class)
/// public class RecordingsMisheardSource extends MisheardSourceBean {
/// }
/// ```
///
/// overriding [#dataSource] when the list is not in `jdbc/BladeAnalytics`.
public class MisheardSourceBean implements MisheardSource {

	/// The JNDI data source holding the list.
	protected String dataSource() {
		return "jdbc/BladeAnalytics";
	}

	@Override
	public String published() throws Exception {
		return MisheardFile.text(new MisheardStore(dataSource()).published());
	}
}
