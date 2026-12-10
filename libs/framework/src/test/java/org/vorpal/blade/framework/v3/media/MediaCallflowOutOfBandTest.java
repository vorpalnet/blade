package org.vorpal.blade.framework.v3.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import javax.media.mscontrol.EventType;
import javax.media.mscontrol.MediaErr;
import javax.media.mscontrol.MediaEvent;
import javax.media.mscontrol.mediagroup.PlayerEvent;
import javax.media.mscontrol.mediagroup.RecorderEvent;
import javax.media.mscontrol.mediagroup.signals.SignalDetectorEvent;
import javax.media.mscontrol.resource.AllocationEvent;
import javax.media.mscontrol.resource.ResourceContainer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.Callback;
import org.vorpal.blade.framework.sip.DetachedApplicationSession;

/// The parts of [MediaCallflow] that reach a driver through nothing but JSR-309 and strings: a DTMF
/// collect completed from SIP INFO, media-server loss arriving as an [AllocationEvent], and the
/// dispatcher letting progress reports pass a continuation by.
class MediaCallflowOutOfBandTest {

	/// A collect's continuation key, as `arm` writes it for a `prompt` on this session.
	private static final String COLLECT_KEY = "org.vorpal.blade.v3.media.cb.media:session:x:COLLECT";

	@AfterEach
	void clearListener() {
		MediaCallflow.setMediaLostListener(null);
	}

	/// Queue a collect the way `prompt` does.
	private static void queueCollect(DetachedApplicationSession app, int digits, Callback<SignalDetectorEvent> onDigits) {
		List<MediaCallflow.Pending> queue = MediaCallflow.queue(app, COLLECT_KEY);
		queue.add(new MediaCallflow.Pending(onDigits, digits));
		app.setAttribute(COLLECT_KEY, queue);
	}

	private static DetachedApplicationSession pendingCollect(int digits, String[] got) {
		DetachedApplicationSession app = new DetachedApplicationSession("t");
		queueCollect(app, digits, event -> got[0] = event.getSignalString());
		return app;
	}

	@Test
	void infoDigitsCompleteTheCollectOnCount() {
		String[] got = new String[1];
		DetachedApplicationSession app = pendingCollect(4, got);

		assertTrue(MediaCallflow.deliverDtmf(app, "12"));
		assertNull(got[0], "not complete until the 4th digit");
		assertEquals("12", MediaCallflow.queue(app, COLLECT_KEY).get(0).heard,
				"the digits so far ride the app session");

		assertTrue(MediaCallflow.deliverDtmf(app, "34"));
		assertEquals("1234", got[0]);
		assertNull(app.getAttribute(COLLECT_KEY), "one-shot, like a response callback");

		assertFalse(MediaCallflow.deliverDtmf(app, "5"), "nothing collecting any more");
	}

	@Test
	void aPatternEndsTheCollectTheWayTheDriverWould() {
		String[] got = new String[1];
		int[] index = new int[1];
		DetachedApplicationSession app = new DetachedApplicationSession("t");
		List<MediaCallflow.Pending> queue = MediaCallflow.queue(app, COLLECT_KEY);
		MediaCallflow.Pending collect = new MediaCallflow.Pending((Callback<SignalDetectorEvent>) event -> {
			got[0] = event.getSignalString();
			index[0] = event.getPatternIndex();
		}, -1);
		collect.patterns = new java.util.TreeMap<>(java.util.Map.of(1, "#"));
		queue.add(collect);
		app.setAttribute(COLLECT_KEY, queue);

		MediaCallflow.deliverDtmf(app, "678#9");

		assertEquals("678#", got[0], "a pattern takes every digit, the pattern's included");
		assertEquals(1, index[0]);
	}

	@Test
	void aHashIsADigitWithoutAPattern() {
		String[] got = new String[1];
		DetachedApplicationSession app = pendingCollect(3, got);
		MediaCallflow.deliverDtmf(app, "1#2");
		assertEquals("1#2", got[0]);
	}

	@Test
	void digitsWithNoPromptAreDropped() {
		assertFalse(MediaCallflow.deliverDtmf(new DetachedApplicationSession("t"), "5"));
		assertFalse(MediaCallflow.deliverDtmf(null, "5"));
	}

	@Test
	void theCompletionLooksLikeTheDetectorsOwn() {
		SignalDetectorEvent[] got = new SignalDetectorEvent[1];
		DetachedApplicationSession app = new DetachedApplicationSession("t");
		queueCollect(app, 1, event -> got[0] = event);

		MediaCallflow.deliverDtmf(app, "7");

		assertEquals(SignalDetectorEvent.RECEIVE_SIGNALS_COMPLETED, got[0].getEventType());
		assertTrue(got[0].isSuccessful());
		assertEquals(MediaEvent.NO_ERROR, got[0].getError());
	}

	@Test
	void eachCollectTakesItsOwnDigitsInOrder() {
		List<String> got = new ArrayList<>();
		DetachedApplicationSession app = new DetachedApplicationSession("t");
		queueCollect(app, 2, event -> got.add("first " + event.getSignalString()));
		queueCollect(app, 1, event -> got.add("second " + event.getSignalString()));

		MediaCallflow.deliverDtmf(app, "12");
		assertEquals(List.of("first 12"), got, "the older collect completes first, and alone");
		MediaCallflow.deliverDtmf(app, "3");
		assertEquals(List.of("first 12", "second 3"), got);
		assertNull(app.getAttribute(COLLECT_KEY));
	}

	@Test
	void pendingContinuationsLeaveOldestFirst() {
		DetachedApplicationSession app = new DetachedApplicationSession("t");
		String key = "org.vorpal.blade.v3.media.cb.media:session:x:PLAY";
		Callback<Object> first = event -> { };
		Callback<Object> second = event -> { };
		List<MediaCallflow.Pending> queue = MediaCallflow.queue(app, key);
		queue.add(new MediaCallflow.Pending(first, 0));
		queue.add(new MediaCallflow.Pending(second, 0));
		app.setAttribute(key, queue);

		assertTrue(MediaCallflow.dequeue(app, key).callback == first, "the old play's end is the old play's");
		assertTrue(MediaCallflow.dequeue(app, key).callback == second);
		assertNull(MediaCallflow.dequeue(app, key));
		assertNull(app.getAttribute(key), "an empty queue leaves nothing on the session");
	}

	@Test
	void aContinuationStoredBeforeTheQueueStillRuns() {
		DetachedApplicationSession app = new DetachedApplicationSession("t");
		Callback<Object> stored = event -> { };
		app.setAttribute(COLLECT_KEY, stored); // what a node on the old framework replicated

		assertTrue(MediaCallflow.dequeue(app, COLLECT_KEY).callback == stored);
	}

	@Test
	void anIrrecoverableFailureReachesTheApplicationOnce() {
		List<String> lost = new ArrayList<>();
		MediaCallflow.setMediaLostListener((appId, msUri) -> lost.add(appId + " " + msUri));
		MediaCallflow.MediaLossListener listener = new MediaCallflow.MediaLossListener("app-1", "media:session:x");

		listener.onEvent(allocation(AllocationEvent.ALLOCATION_CONFIRMED));
		assertTrue(lost.isEmpty(), "a confirmed allocation is not a loss");

		listener.onEvent(allocation(AllocationEvent.IRRECOVERABLE_FAILURE));
		assertEquals(List.of("app-1 media:session:x"), lost);
	}

	@Test
	void lossListenersAreEqualPerSession() {
		assertEquals(new MediaCallflow.MediaLossListener("app-1", "media:session:x"),
				new MediaCallflow.MediaLossListener("app-1", "media:session:x"),
				"a driver that keeps listeners as a set holds one per container");
		assertEquals(new MediaCallflow.MediaLossListener("app-1", "media:session:x").hashCode(),
				new MediaCallflow.MediaLossListener("app-1", "media:session:x").hashCode());
		assertNotEquals(new MediaCallflow.MediaLossListener("app-1", "media:session:x"),
				new MediaCallflow.MediaLossListener("app-1", "media:session:y"));
	}

	@Test
	void progressReportsPassAContinuationBy() {
		assertTrue(MediaCallflow.isProgress(event(RecorderEvent.PAUSED)));
		assertTrue(MediaCallflow.isProgress(event(RecorderEvent.RESUMED)));
		assertTrue(MediaCallflow.isProgress(event(SignalDetectorEvent.SIGNAL_DETECTED)));
		assertTrue(MediaCallflow.isProgress(event(PlayerEvent.PAUSED)));
		assertTrue(MediaCallflow.isProgress(event(PlayerEvent.RESUMED)));
		assertTrue(MediaCallflow.isProgress(event(PlayerEvent.SPEED_CHANGED)));
		assertTrue(MediaCallflow.isProgress(event(PlayerEvent.VOLUME_CHANGED)));
		assertTrue(MediaCallflow.isProgress(event(SignalDetectorEvent.FLUSH_BUFFER_COMPLETED)),
				"a flush is not the end of the collect");
		assertTrue(MediaCallflow.isProgress(event(SignalDetectorEvent.OVERFLOWED)));
		assertTrue(MediaCallflow.isProgress(event(SignalDetectorEvent.PATTERN_MATCHED[3])));
		assertFalse(MediaCallflow.isProgress(event(PlayerEvent.PLAY_COMPLETED)));
		assertFalse(MediaCallflow.isProgress(event(RecorderEvent.RECORD_COMPLETED)));
		assertFalse(MediaCallflow.isProgress(event(SignalDetectorEvent.RECEIVE_SIGNALS_COMPLETED)));
	}

	private static MediaEvent<Object> event(EventType type) {
		return new MediaEvent<Object>() {
			@Override
			public Object getSource() {
				return null;
			}

			@Override
			public EventType getEventType() {
				return type;
			}

			@Override
			public boolean isSuccessful() {
				return true;
			}

			@Override
			public MediaErr getError() {
				return MediaEvent.NO_ERROR;
			}

			@Override
			public String getErrorText() {
				return null;
			}
		};
	}

	private static AllocationEvent allocation(EventType type) {
		return new AllocationEvent() {
			@Override
			public ResourceContainer getSource() {
				return null;
			}

			@Override
			public EventType getEventType() {
				return type;
			}

			@Override
			public boolean isSuccessful() {
				return false;
			}

			@Override
			public MediaErr getError() {
				return MediaErr.UNKNOWN_ERROR;
			}

			@Override
			public String getErrorText() {
				return "media server connection lost";
			}
		};
	}
}
