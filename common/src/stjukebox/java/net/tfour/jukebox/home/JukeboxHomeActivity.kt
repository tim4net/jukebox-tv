package net.tfour.jukebox.home

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.WindowManager
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import com.liskovsoft.smartyoutubetv2.common.R
import com.liskovsoft.smartyoutubetv2.common.app.presenters.settings.GeneralSettingsPresenter
import com.liskovsoft.smartyoutubetv2.common.utils.JukeboxLaunch
import net.tfour.jukebox.room.JukeboxLog
import net.tfour.jukebox.room.JukeboxRoom
import net.tfour.jukebox.room.JukeboxRoomClient
import net.tfour.jukebox.room.PrefsStore

/**
 * TV home screen (home-menu PR 1 of 3, stjukebox flavor only): the launcher
 * entry, shown when no room is joined. Hosts the Compose home screen
 * ([JukeboxHomeScreen]) in a [ComposeView] — no activity-compose dependency,
 * [ComponentActivity] already provides the lifecycle owner Compose needs.
 *
 * The room is started here (like the join screen does) so joining has a
 * client; the lobby (JukeboxJoinActivity, app module, reached by class
 * name) stays where a live room is watched. While this screen is in front,
 * a room that becomes joined — or a song that starts — forwards to the
 * lobby: the lobby is where a live room lives. Returning from the lobby
 * (Back) does not re-forward: the forward only fires on the transition
 * into joined/playing, and the state at [onStart] seeds it.
 *
 * Joining reuses [JukeboxRoom.joinByCode] (no new networking); creating a
 * room is [JukeboxRoom.backToOwnRoom]; Settings opens the existing general
 * settings dialog (its own screen comes in PR 3).
 */
class JukeboxHomeActivity : ComponentActivity(), JukeboxRoom.Listener {

    private var status by mutableStateOf<String?>(null)
    private var rooms by mutableStateOf<List<RecentRoomsStore.Room>>(emptyList())
    private var navigatedToLobby = false
    /** Room live at onStart: the forward only fires on a transition into it. */
    private var wasRoomLive = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (maybeForwardToMain(intent)) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val composeView = ComposeView(this)
        composeView.setContent {
            JukeboxHomeScreen(
                rooms = rooms,
                status = status,
                onJoin = { showJoinCodeDialog() },
                onCreateRoom = { createRoom() },
                onRecent = { room -> joinRoomByCode(room.code) },
                onSettings = { GeneralSettingsPresenter.instance(this).show() }
            )
        }
        setContentView(composeView)
    }

    override fun onStart() {
        super.onStart()
        if (isFinishing) {
            return // forwarded launch: no UI was created and no room was started
        }
        val room = JukeboxRoom.instance(this)
        room.addListener(this)
        // Seed the forward from the state right now: returning from the lobby
        // (already joined/playing) must not bounce straight back to it.
        wasRoomLive = isRoomLive(room)
        refreshRooms()
        room.start()
    }

    override fun onStop() {
        super.onStop()
        JukeboxRoom.instance(this).removeListener(this)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (maybeForwardToMain(intent)) {
            finish()
            return
        }
        // Plain (re)launch of the home screen: a joined room or a playing song
        // belongs on the lobby, not the menu.
        if (isRoomLive(JukeboxRoom.instance(this))) {
            goToLobby()
        }
    }

    override fun onRoomUpdated() {
        refreshRooms()
        forwardIfRoomLive("onRoom")
    }

    override fun onStatusChanged(status: String?) {
        // Status shows on the lobby, not the menu.
    }

    override fun onStateChanged(nowPlaying: String?) {
        forwardIfRoomLive("onState")
    }

    /** Forwards to the lobby only on the transition into a live room. */
    private fun forwardIfRoomLive(via: String) {
        val live = isRoomLive(JukeboxRoom.instance(this))
        if (live && !wasRoomLive) {
            JukeboxLog.i("JukeboxHome", "room went live ($via): forwarding to the lobby")
            goToLobby()
        }
        wasRoomLive = live
    }

    /** True while the TV has joined a room or a room song is playing. */
    private fun isRoomLive(room: JukeboxRoom): Boolean {
        return room.isJoinedRoom() || room.currentVideoId != null
    }

    private fun refreshRooms() {
        rooms = RecentRoomsStore(PrefsStore(this)).rooms()
    }

    private fun goToLobby() {
        if (navigatedToLobby || isFinishing) {
            return
        }
        navigatedToLobby = true
        // JukeboxJoinActivity lives in the app module (common cannot reference
        // it at compile time); reach it by class name, as the join screen
        // reaches SplashActivity.
        val lobby = Intent().setClassName(packageName, "net.tfour.jukebox.JukeboxJoinActivity")
        startActivity(lobby)
    }

    /**
     * Forwards view intents (any action other than MAIN, or a data Uri) to
     * SplashActivity unchanged, mirroring JukeboxJoinActivity:
     * plain launcher launches stay on the home screen.
     */
    private fun maybeForwardToMain(intent: Intent?): Boolean {
        if (intent == null) {
            return false
        }
        val action = intent.action
        val plainLaunch = intent.data == null
            && (action == null || Intent.ACTION_MAIN == action)
        if (plainLaunch) {
            return false
        }
        JukeboxLaunch.noteIntent(this, "JukeboxHomeActivity.forward", intent)
        if (!JukeboxLaunch.checkLaunch(
                SPLASH_ACTIVITY_SIMPLE_NAME,
                "home screen forwarded non-launcher intent", this
            )
        ) {
            return false
        }
        val forwarded = Intent(intent)
        forwarded.setClassName(packageName, SPLASH_ACTIVITY_CLASS)
        startActivity(forwarded)
        return true
    }

    /**
     * Asks for a 6-char room code and joins that room. Same dialog shape as
     * the join screen's (issue #41): capped 6-char field, system keyboard.
     * Success goes to the lobby; failure names the problem in the status line.
     */
    private fun showJoinCodeDialog() {
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        input.filters = arrayOf<InputFilter>(InputFilter.LengthFilter(6))
        input.setHint(R.string.jukebox_home_join_code_hint)
        input.setSingleLine(true)
        AlertDialog.Builder(this)
            .setTitle(R.string.jukebox_home_join_code_title)
            .setView(input)
            .setPositiveButton(R.string.jukebox_home_join_button) { _, _ ->
                joinRoomByCode(input.text.toString())
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        input.requestFocus()
    }

    private fun joinRoomByCode(code: String) {
        status = getString(R.string.jukebox_home_joining)
        JukeboxRoom.instance(this).joinByCode(code, object : JukeboxRoom.JoinCallback {
            override fun onJoined() {
                goToLobby()
            }

            override fun onJoinFailed(error: JukeboxRoomClient.JoinError) {
                status = getString(joinErrorMessage(error))
            }
        })
    }

    /** Starts the TV's own room and shows it on the lobby (QR + code). */
    private fun createRoom() {
        JukeboxRoom.instance(this).backToOwnRoom()
        goToLobby()
    }

    /** Status string for a join failure. Pure, so tests can call it directly. */
    companion object {
        // SplashActivity lives in the app module (common cannot reference it
        // at compile time); reach it by class name, like JukeboxJoinActivity.
        private const val SPLASH_ACTIVITY_CLASS =
            "com.liskovsoft.smartyoutubetv2.tv.ui.main.SplashActivity"
        private const val SPLASH_ACTIVITY_SIMPLE_NAME = "SplashActivity"

        @JvmStatic
        fun joinErrorMessage(error: JukeboxRoomClient.JoinError): Int {
            return when (error) {
                JukeboxRoomClient.JoinError.NOT_FOUND -> R.string.jukebox_home_join_not_found
                JukeboxRoomClient.JoinError.RATE_LIMITED -> R.string.jukebox_home_join_too_many
                JukeboxRoomClient.JoinError.INVALID_CODE -> R.string.jukebox_home_join_invalid
                JukeboxRoomClient.JoinError.NETWORK -> R.string.jukebox_home_join_offline
            }
        }
    }
}
