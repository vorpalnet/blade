package org.vorpal.blade.framework.v3.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import javax.media.mscontrol.EventType;
import javax.media.mscontrol.MediaErr;
import javax.media.mscontrol.networkconnection.SdpPortManagerEvent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/// A leg's media failing reaches the application's [MediaCallflow.MediaStreamListener], and never
/// completes a pending SDP verb; a failed verb still does.
class MediaStreamWatcherTest {

	private static SdpPortManagerEvent event(EventType type, MediaErr err) {
		return (SdpPortManagerEvent) Proxy.newProxyInstance(SdpPortManagerEvent.class.getClassLoader(),
				new Class<?>[] { SdpPortManagerEvent.class }, (proxy, method, args) -> {
					switch (method.getName()) {
					case "getEventType":
						return type;
					case "getError":
						return err;
					case "getErrorText":
						return "why";
					case "isSuccessful":
						return false;
					default:
						return null;
					}
				});
	}

	@AfterEach
	void clear() {
		MediaCallflow.setMediaStreamListener(null);
	}

	@Test
	void noAudioAndAFailedIceReachTheListenerWithTheirLeg() {
		List<String> heard = new ArrayList<>();
		MediaCallflow.setMediaStreamListener((app, leg, err, why) -> heard.add(app + " " + leg + " " + err));
		MediaCallflow.MediaStreamWatcher watcher = new MediaCallflow.MediaStreamWatcher("app-1", "gryphon:nc:1");
		watcher.onEvent(event(SdpPortManagerEvent.NETWORK_STREAM_FAILURE, MediaErr.TIMEOUT));
		watcher.onEvent(event(SdpPortManagerEvent.NETWORK_STREAM_FAILURE, MediaErr.CALL_DROPPED));
		watcher.onEvent(event(SdpPortManagerEvent.NETWORK_STREAM_FAILURE, MediaErr.RESOURCE_UNAVAILABLE));
		watcher.onEvent(event(SdpPortManagerEvent.ANSWER_GENERATED, MediaErr.NO_ERROR));
		assertEquals(List.of("app-1 gryphon:nc:1 " + MediaErr.TIMEOUT, "app-1 gryphon:nc:1 " + MediaErr.CALL_DROPPED),
				heard);
	}

	@Test
	void aLegsMediaFailingDoesNotCompleteAVerbButAFailedVerbDoes() {
		assertTrue(MediaCallflow.isProgress(event(SdpPortManagerEvent.NETWORK_STREAM_FAILURE, MediaErr.TIMEOUT)));
		assertFalse(MediaCallflow.isProgress(
				event(SdpPortManagerEvent.NETWORK_STREAM_FAILURE, MediaErr.RESOURCE_UNAVAILABLE)));
	}

	@Test
	void oneWatcherPerAppAndLeg() {
		assertEquals(new MediaCallflow.MediaStreamWatcher("a", "l"), new MediaCallflow.MediaStreamWatcher("a", "l"));
		assertFalse(new MediaCallflow.MediaStreamWatcher("a", "l").equals(new MediaCallflow.MediaStreamWatcher("a", "m")));
	}
}
