package net.tfour.jukebox;

import com.liskovsoft.smartyoutubetv2.common.R;
import net.tfour.jukebox.room.JukeboxProtocol;

import org.json.JSONObject;
import org.junit.runner.RunWith;
import org.junit.Test;
import org.robolectric.annotation.Config;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/**
 * The bridge token is never committed: the stjukebox flavor's resource stays empty —
 * only the release build overrides it (common/build.gradle) — so debug builds, unit
 * tests and a release build without JUKEBOX_BRIDGE_TOKEN send no token at all.
 * scripts/check-no-bridge-token.sh guards the committed value in git.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class BridgeTokenTest {
    @Test
    public void committedBridgeTokenIsEmptyAndReachesNoFrame() throws Exception {
        String token = RuntimeEnvironment.getApplication().getString(R.string.jukebox_bridge_token);

        assertEquals("", token);
        assertFalse(new JSONObject(JukeboxProtocol.bridgeHello(token)).has("token"));
        assertFalse(new JSONObject(JukeboxProtocol.skip(token)).has("token"));
    }
}
