package org.schabi.newpipe.player;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class RefusedStreamsTest {
    private static final String URL = "https://www.youtube.com/watch?v=Stk6Rzy-TgQ";
    private static final String OTHER = "https://www.youtube.com/watch?v=UIiznbzfzWk";

    private final RefusedStreams streams = new RefusedStreams();

    private boolean refused(final long position) {
        return streams.onRefused(0, URL, position, true);
    }

    private boolean isHls() {
        return streams.isHlsPreferred(0, URL);
    }

    @Test
    public void filesAreUsedUntilTheyAreRefused() {
        assertFalse(isHls());
    }

    @Test
    public void videoIsTriedWithHlsThenWithNewFilesThenFails() {
        assertTrue(refused(0));
        assertTrue(isHls());
        assertTrue(refused(0));
        assertFalse(isHls());
        assertFalse(refused(0));
    }

    @Test
    public void audioIsTriedWithNewFilesFirst() {
        assertTrue(streams.onRefused(0, URL, 0, false));
        assertFalse(isHls());
        assertTrue(streams.onRefused(0, URL, 0, false));
        assertTrue(isHls());
        assertFalse(streams.onRefused(0, URL, 0, false));
    }

    @Test
    public void progressAllowsNewAttempts() {
        long position = 0;
        for (int i = 0; i < 20; i++) {
            assertTrue(refused(position));
            assertTrue(isHls());
            position += RefusedStreams.PROGRESS_MILLIS;
        }
    }

    @Test
    public void smallProgressDoesNotAllowEndlessAttempts() {
        assertTrue(refused(0));
        assertTrue(refused(1000));
        assertFalse(refused(2000));
    }

    @Test
    public void userMayTryAgainAfterFailure() {
        assertTrue(refused(0));
        assertTrue(refused(0));
        assertFalse(refused(0));
        assertTrue(refused(0));
        assertTrue(isHls());
    }

    @Test
    public void streamsDoNotAffectEachOther() {
        assertTrue(refused(0));
        assertTrue(refused(0));
        assertTrue(streams.onRefused(0, OTHER, 0, true));
        assertTrue(streams.isHlsPreferred(0, OTHER));
        assertFalse(isHls());
        assertFalse(streams.isHlsPreferred(1, OTHER));
    }
}
