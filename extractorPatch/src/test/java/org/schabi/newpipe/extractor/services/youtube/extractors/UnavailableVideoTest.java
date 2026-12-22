/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.extractor.services.youtube.extractors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.grack.nanojson.JsonObject;
import com.grack.nanojson.JsonParser;

import org.junit.Test;
import org.schabi.newpipe.extractor.exceptions.ParsingException;

/** Playlist items as YouTube sent them in December 2026, shortened. */
public class UnavailableVideoTest {

    private static YoutubeStreamInfoItemLockupExtractor item(final String title,
                                                             final String channelId)
            throws Exception {
        final String titleJson = title == null ? "" : "\"title\": {\"content\": \"" + title + "\"},";
        final JsonObject lockup = JsonParser.object().from("{"
            + "\"contentId\": \"UIiznbzfzWk\","
            + "\"contentType\": \"LOCKUP_CONTENT_TYPE_VIDEO\","
            + "\"metadata\": {\"lockupMetadataViewModel\": {" + titleJson
            + "  \"image\": {\"decoratedAvatarViewModel\": {\"rendererContext\": {"
            + "    \"commandContext\": {\"onTap\": {\"innertubeCommand\": {"
            + "      \"browseEndpoint\": {\"browseId\": \"" + channelId + "\"}}}}}}},"
            + "  \"metadata\": {\"contentMetadataViewModel\": {\"metadataRows\": ["
            + "    {\"metadataParts\": [{\"text\": {\"content\": \"No views\"}}]}]}}"
            + "}}}");
        return new YoutubeStreamInfoItemLockupExtractor(lockup, null);
    }

    @Test
    public void deletedOrPrivateVideoIsSkipped() throws Exception {
        assertTrue(item(null, "UC").isAd());
    }

    @Test
    public void normalVideoIsKept() throws Exception {
        final YoutubeStreamInfoItemLockupExtractor video = item("Tote Liebe", "UCVOR_9aDtrYOGUK5Kr6kPug");
        assertFalse(video.isAd());
        assertEquals("Tote Liebe", video.getName());
    }

    @Test
    public void oldStyleDeletedVideoIsStillSkipped() throws Exception {
        assertTrue(item("[Deleted video]", "UC").isAd());
    }

    @Test
    public void missingTitleOfAnotherVideoIsStillAnError() throws Exception {
        final YoutubeStreamInfoItemLockupExtractor video = item(null, "UCVOR_9aDtrYOGUK5Kr6kPug");
        assertThrows(ParsingException.class, video::isAd);
    }
}
