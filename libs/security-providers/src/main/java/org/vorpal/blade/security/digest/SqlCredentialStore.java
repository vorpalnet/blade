package org.vorpal.blade.security.digest;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

import javax.naming.InitialContext;
import javax.naming.NamingException;
import javax.sql.DataSource;

/// Reads HA1 with one query through a WebLogic data source. The table and columns are
/// configuration, not code: the query takes the username as its only `?` and returns HA1 in
/// its first column.
///
/// The data source is looked up on first use, not at construction, because security providers
/// start before the server deploys its JDBC data sources.
public final class SqlCredentialStore implements CredentialStore {

	private final String jndiName;
	private final String query;
	private volatile DataSource dataSource;

	public SqlCredentialStore(String jndiName, String query) {
		if (query == null || query.indexOf('?') < 0) {
			throw new IllegalArgumentException("the HA1 query needs a ? for the username");
		}
		this.jndiName = jndiName;
		this.query = query;
	}

	@Override
	public String ha1(String username) throws Exception {
		try (Connection c = dataSource().getConnection(); PreparedStatement s = c.prepareStatement(query)) {
			s.setString(1, username);
			try (ResultSet r = s.executeQuery()) {
				if (!r.next()) {
					return null;
				}
				String ha1 = r.getString(1);
				if (r.next()) {
					throw new IllegalStateException("more than one HA1 row for " + username);
				}
				return ha1;
			}
		}
	}

	private DataSource dataSource() throws NamingException {
		DataSource ds = dataSource;
		if (ds == null) {
			InitialContext ctx = new InitialContext();
			try {
				ds = (DataSource) ctx.lookup(jndiName);
			} finally {
				ctx.close();
			}
			dataSource = ds;
		}
		return ds;
	}
}
