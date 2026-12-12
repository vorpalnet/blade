package org.vorpal.blade.services.player;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import javax.media.mscontrol.MsControlException;
import javax.media.mscontrol.Parameter;
import javax.media.mscontrol.Parameters;
import javax.media.mscontrol.mediagroup.MediaGroup;
import javax.media.mscontrol.mediagroup.signals.SignalDetector;
import javax.media.mscontrol.resource.RTC;
import javax.servlet.sip.SipServletRequest;

/// Collect up to four digits and say them back. The prompt plays while the detector
/// listens: a key pressed during it stops it and counts toward the entry. Pound ends the entry early
/// (`PATTERN[0]`), and the timeouts end it when the caller stops pressing.
public class CollectDigits extends Feature {
	private static final long serialVersionUID = 1L;

	public CollectDigits(PlayerSettings cfg) {
		super(cfg);
	}

	@Override
	protected void run(SipServletRequest invite, MediaGroup mg) throws MsControlException {
		step(invite, "listening");
		play(mg, new URI[] { prompt("digits") }, new RTC[] { MediaGroup.SIGDET_STOPPLAY },
				Parameters.NO_PARAMETER, played -> {
				});

		Parameters entry = mg.createParameters();
		entry.put(SignalDetector.PATTERN[0], "#");
		entry.put(SignalDetector.INITIAL_TIMEOUT, 20000);
		entry.put(SignalDetector.INTER_SIG_TIMEOUT, 5000);
		receiveSignals(mg, 4, new Parameter[] { SignalDetector.PATTERN[0] }, null, entry,
				entered -> then(invite, () -> readBack(invite, entered.getSignalString())));
	}

	/// One recorded word per digit, played as a single playlist.
	private void readBack(SipServletRequest invite, String keys) throws MsControlException {
		String digits = (keys == null) ? "" : keys.replaceAll("[^0-9]", "");
		step(invite, "heard", "digits", digits);
		List<URI> playlist = new ArrayList<>();
		if (digits.isEmpty()) {
			playlist.add(prompt("nothing"));
		} else {
			playlist.add(prompt("entered"));
			for (char d : digits.toCharArray()) {
				playlist.add(prompt("digit-" + d));
			}
		}
		play(group(invite), playlist.toArray(new URI[0]), played -> step(invite, "done"));
	}
}
