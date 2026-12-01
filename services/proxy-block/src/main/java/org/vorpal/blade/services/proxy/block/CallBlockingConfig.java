package org.vorpal.blade.services.proxy.block;

import org.vorpal.blade.framework.v3.configuration.SchemaAbout;
import org.vorpal.blade.framework.v3.irouter.IRouterConfig;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/// An [IRouterConfig] with the call-blocking name on it. The Configurator and
/// Portal read the app's name from this class, and the pipeline and routing are
/// plain iRouter. Its one field of its own names the database the block-list
/// API ([BlockListRestAPI]) writes.
@SchemaAbout(
		name = "Call Blocking",
		tagline = "Screen Robocalls and Spoofed Caller ID",
		description = "Decides on the INVITE, before a call reaches the IVR or an agent. Allow and "
				+ "block lists, the caller spoofing your own numbers, malformed caller ID, call rate, "
				+ "and the carrier's STIR/SHAKEN verdict each pick an outcome: pass the call, tag it, "
				+ "send it to a challenge IVR, a review voicemail or a tarpit, or decline it.")
public class CallBlockingConfig extends IRouterConfig {
	private static final long serialVersionUID = 1L;

	private String blockListDataSource = "jdbc/BladeAnalytics";

	@JsonPropertyDescription("JNDI name of the data source holding the block list (spam_numbers and "
			+ "blocked_sources, part of the analytics schema), which the block-list REST API writes. Point "
			+ "the pipeline's spam and blocked-sources lookups at the same database.")
	public String getBlockListDataSource() {
		return blockListDataSource;
	}

	public void setBlockListDataSource(String blockListDataSource) {
		this.blockListDataSource = blockListDataSource;
	}
}
