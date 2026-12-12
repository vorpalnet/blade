package org.vorpal.blade.services.player;

import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;

import javax.media.mscontrol.MsControlException;
import javax.media.mscontrol.Parameters;
import javax.media.mscontrol.mediagroup.MediaGroup;
import javax.media.mscontrol.mediagroup.Recorder;
import javax.media.mscontrol.resource.RTC;
import javax.servlet.sip.SipApplicationSession;
import javax.servlet.sip.SipServletRequest;

/// Record the caller and play the recording back. The recording stops when the caller
/// presses a key (`SIGDET_STOPRECORD`) or after fifteen seconds (`Recorder.MAX_DURATION`). The
/// playback is two URIs in one playlist: an introduction, then the recording.
public class RecordVoice extends Feature {
	private static final long serialVersionUID = 1L;

	public RecordVoice(PlayerSettings cfg) {
		super(cfg);
	}

	@Override
	protected void run(SipServletRequest invite, MediaGroup mg) throws MsControlException {
		step(invite, "prompting");
		play(mg, prompt("record"), played -> then(invite, () -> {
			step(invite, "recording");
			Parameters limit = group(invite).createParameters();
			limit.put(Recorder.MAX_DURATION, 15000);
			record(group(invite), recording(invite), null, new RTC[] { MediaGroup.SIGDET_STOPRECORD }, limit,
					recorded -> then(invite, () -> {
						step(invite, "playing back");
						play(group(invite), new URI[] { prompt("playback"), recording(invite) },
								replayed -> step(invite, "done"));
					}));
		}));
	}

	/// Recordings reuse a small set of file names, so the media server holds at most [#SLOTS] of
	/// them per engine however many calls the demo takes. The name is kept on the call, so the
	/// playback finds it on whichever engine handles the call by then.
	private URI recording(SipServletRequest invite) {
		SipApplicationSession app = invite.getApplicationSession();
		String name = (String) app.getAttribute(SLOT);
		if (name == null) {
			String server = System.getProperty("weblogic.Name", "engine").replaceAll("[^A-Za-z0-9_-]", "_");
			name = "demo-" + server + "-" + Math.floorMod(NEXT.getAndIncrement(), SLOTS) + ".webm";
			app.setAttribute(SLOT, name);
		}
		String base = cfg.getDemoRecordings();
		return URI.create(base + (base.endsWith("/") ? "" : "/") + name);
	}

	private static final int SLOTS = 16;
	private static final AtomicInteger NEXT = new AtomicInteger();
	private static final String SLOT = "demo.recording";
}
