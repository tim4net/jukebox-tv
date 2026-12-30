package net.tfour.jukebox;

import android.view.KeyEvent;

import androidx.leanback.media.PlaybackGlueHost;

import com.liskovsoft.smartyoutubetv2.common.app.models.playback.JukeboxMode;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;
import com.liskovsoft.smartyoutubetv2.tv.ui.playback.other.VideoPlayerGlue;

import java.lang.reflect.Field;

import org.junit.runner.RunWith;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.robolectric.annotation.Config;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import static org.junit.Assert.*;

/**
 * The remote's {@code KEYCODE_MEDIA_NEXT} key reaches the room listener exactly once per
 * press through the glue route. {@link VideoPlayerGlue#onKey} lets a single ACTION_DOWN
 * through and drops the key repeats Android sends while that key is held; the glue's
 * {@code next()} runs the real {@link PlaybackPresenter} chain into {@link JukeboxMode}.
 * Gamepad R1 goes through {@code PlaybackActivity.onKeyDown} instead and is tested there.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class VideoPlayerGlueRemoteNextKeyTest {
    int roomPresses;
    VideoPlayerGlue glue;

    @Before
    public void attachGlueToThePresenterChain() throws Exception {
        JukeboxMode.setNextPressListener(null);
        forgetSingleton(PlaybackPresenter.class);
        roomPresses = 0;
        JukeboxMode.setNextPressListener(() -> roomPresses++);

        PlaybackPresenter presenter = PlaybackPresenter.instance(RuntimeEnvironment.getApplication());
        glue = new VideoPlayerGlue(RuntimeEnvironment.getApplication(),
                new VideoPlayerGlueJukeboxSeekGateTest.RecordingAdapter(),
                new NextForwardingListener(presenter));
        glue.setHost(new PlaybackGlueHost() { });
    }

    @After
    public void detachGlue() throws Exception {
        JukeboxMode.setNextPressListener(null);
        forgetSingleton(PlaybackPresenter.class);
    }

    @Test
    public void nextKeyDownReachesTheRoomOncePerPress() {
        assertTrue(glue.onKey(null, KeyEvent.KEYCODE_MEDIA_NEXT, key(KeyEvent.ACTION_DOWN, 0)));
        assertEquals(1, roomPresses);

        assertFalse("a key repeat is not a new press",
                glue.onKey(null, KeyEvent.KEYCODE_MEDIA_NEXT, key(KeyEvent.ACTION_DOWN, 1)));
        assertEquals(1, roomPresses);

        glue.onKey(null, KeyEvent.KEYCODE_MEDIA_NEXT, key(KeyEvent.ACTION_UP, 0));
        assertEquals("the key up is not a press", 1, roomPresses);

        assertTrue(glue.onKey(null, KeyEvent.KEYCODE_MEDIA_NEXT, key(KeyEvent.ACTION_DOWN, 0)));
        assertEquals("a real second press skips again", 2, roomPresses);
    }

    private static KeyEvent key(int action, int repeatCount) {
        return new KeyEvent(0L, 0L, action, KeyEvent.KEYCODE_MEDIA_NEXT, repeatCount);
    }

    /** The two forwards PlaybackFragment's PlayerActionListener gives a NEXT key. */
    private static final class NextForwardingListener extends VideoPlayerGlueJukeboxSeekGateTest.NoOpListener {
        private final PlaybackPresenter mPresenter;

        NextForwardingListener(PlaybackPresenter presenter) {
            mPresenter = presenter;
        }

        @Override
        public void onNext() {
            mPresenter.onNextClicked();
        }

        @Override
        public boolean onKeyDown(int keyCode) {
            return mPresenter.onKeyDown(keyCode);
        }
    }

    private static <T> void forgetSingleton(Class<T> type) throws Exception {
        Field instance = type.getDeclaredField("sInstance");
        instance.setAccessible(true);
        instance.set(null, null);
    }
}
