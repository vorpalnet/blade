package org.vorpal.blade.services.player;

import java.net.URI;

import javax.media.mscontrol.MsControlException;
import javax.media.mscontrol.Parameters;
import javax.media.mscontrol.mediagroup.MediaGroup;
import javax.media.mscontrol.resource.RTC;
import javax.servlet.sip.SipServletRequest;

/// Play a prompt. Pressing a key stops it at once: barge-in, which JSR-309 calls a
/// runtime control (`SIGDET_STOPPLAY`). The prompt is any URI the media server can fetch; this one is
/// served over HTTP by the demo kit.
public class PlayPrompt extends Feature {
	private static final long serialVersionUID = 1L;

	public PlayPrompt(PlayerSettings cfg) {
		super(cfg);
	}

	@Override
	protected void run(SipServletRequest invite, MediaGroup mg) throws MsControlException {
		step(invite, "playing");
		play(mg, new URI[] { prompt("play") }, new RTC[] { MediaGroup.SIGDET_STOPPLAY }, Parameters.NO_PARAMETER,
				played -> step(invite, "played", "how", String.valueOf(played.getQualifier())));
	}
}
