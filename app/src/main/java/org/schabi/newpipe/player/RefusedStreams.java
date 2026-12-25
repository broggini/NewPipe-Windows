package org.schabi.newpipe.player;

import androidx.annotation.NonNull;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Decides how to go on when a service refuses to deliver a stream (HTTP 403).
 *
 * <p>
 * YouTube often delivers only the beginning of the separate video and audio files, see
 * <a href="https://github.com/TeamNewPipe/NewPipe/issues/13824">NewPipe issue 13824</a>. The HLS
 * stream of the same video is a different way to get it, so it is used after a refusal. If that is
 * refused as well, the files are tried once more with new URLs.
 * </p>
 */
final class RefusedStreams {
    /** How often a stream is loaded again without any progress in between. */
    static final int MAX_ATTEMPTS = 2;
    /** How far playback has to get for a new refusal to count as a new problem. */
    static final long PROGRESS_MILLIS = 10_000;

    // Read by the threads which load streams
    private final Set<String> hlsStreams = ConcurrentHashMap.newKeySet();

    private String lastStream;
    private long lastPosition;
    private int attempts;

    /**
     * To be called when a stream was refused.
     *
     * @param serviceId      the service of the stream
     * @param url            the URL of the page of the stream
     * @param positionMillis the playback position
     * @param hlsFirst       whether HLS is to be tried before new URLs of the files. It should not
     *                       if only the audio is needed, because ExoPlayer always loads the video
     *                       of HLS streams, too.
     * @return whether to load the stream again; if not, the error has to be shown
     */
    boolean onRefused(final int serviceId,
                      @NonNull final String url,
                      final long positionMillis,
                      final boolean hlsFirst) {
        final String stream = keyOf(serviceId, url);
        if (!stream.equals(lastStream)
                || positionMillis - lastPosition >= PROGRESS_MILLIS) {
            attempts = 0;
        }
        lastStream = stream;
        lastPosition = positionMillis;

        if (attempts >= MAX_ATTEMPTS) {
            // The user may try again
            attempts = 0;
            return false;
        }

        ++attempts;
        if (hlsFirst == (attempts == 1)) {
            hlsStreams.add(stream);
        } else {
            hlsStreams.remove(stream);
        }
        return true;
    }

    /**
     * @param serviceId the service of the stream
     * @param url       the URL of the page of the stream
     * @return whether to play the HLS stream, if there is one, instead of the files
     */
    boolean isHlsPreferred(final int serviceId, @NonNull final String url) {
        return hlsStreams.contains(keyOf(serviceId, url));
    }

    private static String keyOf(final int serviceId, final String url) {
        return serviceId + ":" + url;
    }
}
