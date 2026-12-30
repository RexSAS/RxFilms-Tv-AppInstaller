package org.jellyfin.androidtv.ui.startup

import android.Manifest
import android.app.SearchManager
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.add
import androidx.fragment.app.commit
import androidx.fragment.app.replace
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.flowWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import androidx.work.WorkManager
import androidx.work.await
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.auth.model.Server
import org.jellyfin.androidtv.auth.repository.ServerRepository
import org.jellyfin.androidtv.auth.repository.SessionRepository
import org.jellyfin.androidtv.auth.repository.SessionRepositoryState
import org.jellyfin.androidtv.auth.repository.UserRepository
import org.jellyfin.androidtv.data.eventhandling.SocketHandler
import org.jellyfin.androidtv.databinding.ActivityStartupBinding
import org.jellyfin.androidtv.integration.LeanbackChannelWorker
import org.jellyfin.androidtv.ui.background.AppBackground
import org.jellyfin.androidtv.ui.browsing.MainActivity
import org.jellyfin.androidtv.ui.home.showHomeSplash
import org.jellyfin.androidtv.ui.itemhandling.ItemLauncher
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.androidtv.ui.playback.MediaManager
import org.jellyfin.androidtv.ui.startup.fragment.ConnectionCheckFragment
import org.jellyfin.androidtv.ui.startup.fragment.SelectServerFragment
import org.jellyfin.androidtv.ui.startup.fragment.ServerFragment
import org.jellyfin.androidtv.ui.startup.fragment.SplashFragment
import org.jellyfin.androidtv.ui.startup.fragment.StartupToolbarFragment
import org.jellyfin.androidtv.ui.update.AppUpdater
import org.jellyfin.androidtv.util.WireGuardTunnel
import org.jellyfin.androidtv.util.applyTheme
import org.jellyfin.androidtv.util.createBundle
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

class StartupActivity : FragmentActivity() {
	companion object {
		const val EXTRA_ITEM_ID = "ItemId"
		const val EXTRA_ITEM_IS_USER_VIEW = "ItemIsUserView"
		const val EXTRA_HIDE_SPLASH = "HideSplash"

		private val PRESET_SERVER_TIMEOUT = 20.seconds
		private val UPDATE_CHECK_TIMEOUT = 5.seconds

		// Once per app run: restoring again after "switch user" would sign the last user straight back in
		private var sessionRestored = false
	}

	private val startupViewModel: StartupViewModel by viewModel()
	private val api: ApiClient by inject()
	private val mediaManager: MediaManager by inject()
	private val sessionRepository: SessionRepository by inject()
	private val userRepository: UserRepository by inject()
	private val navigationRepository: NavigationRepository by inject()
	private val itemLauncher: ItemLauncher by inject()
	private val workManager: WorkManager by inject()
	private val socketListener: SocketHandler by inject()

	private lateinit var binding: ActivityStartupBinding
	private lateinit var updateCheck: Deferred<Boolean>

	private val networkPermissionsRequester = registerForActivityResult(
		ActivityResultContracts.RequestMultiplePermissions()
	) { grants ->
		// The app works without tunnel control, only the network permissions are required
		val anyRejected = grants.any { !it.value && it.key != WireGuardTunnel.PERMISSION }

		if (anyRejected) {
			// Permission denied, exit the app.
			Toast.makeText(this, R.string.no_network_permissions, Toast.LENGTH_LONG).show()
			finish()
		} else {
			// The foreground event fired before this permission could be granted on first launch
			WireGuardTunnel.setEnabled(this, true)
			if (WireGuardTunnel.isInstalled(this)) showConnectionCheck()
			else openSession()
		}
	}

	override fun onCreate(savedInstanceState: Bundle?) {
		applyTheme()

		super.onCreate(savedInstanceState)
		// The launch theme's logo background is only for the starting window; the screens draw their own.
		window.setBackgroundDrawableResource(android.R.color.black)

		binding = ActivityStartupBinding.inflate(layoutInflater)
		binding.background.setContent { AppBackground() }
		binding.screensaver.isVisible = false
		setContentView(binding.root)

		if (!intent.getBooleanExtra(EXTRA_HIDE_SPLASH, false)) showSplash()

		updateCheck = lifecycleScope.async { AppUpdater.check(this@StartupActivity) }

		requestPermissions()
	}

	/** Every answer starts a new connection check, so "Try again" uses this too when tunnel control is missing. */
	fun requestPermissions() {
		// Ensure basic permissions
		val permissions = arrayOf(Manifest.permission.INTERNET, Manifest.permission.ACCESS_NETWORK_STATE)
		networkPermissionsRequester.launch(
			if (WireGuardTunnel.isInstalled(this)) permissions + WireGuardTunnel.PERMISSION else permissions
		)
	}

	override fun onResume() {
		super.onResume()

		AppUpdater.resume(this)

		applyTheme()
	}

	/** The connection check got an answer from the server. */
	fun onServerReached() {
		showSplash()
		lifecycleScope.launch {
			if (!sessionRestored) {
				sessionRestored = true
				withContext(Dispatchers.IO) { sessionRepository.restoreSession(destroyOnly = false) }
			}
			openSession()
		}
	}

	/** "Change server" on the connection check. */
	fun changeServer() {
		sessionRestored = true
		sessionRepository.destroyCurrentSession()
		openSession(selectServer = true)
	}

	private fun openSession(selectServer: Boolean = false) = sessionRepository.state
		.flowWithLifecycle(lifecycle, Lifecycle.State.RESUMED)
		.filter { it == SessionRepositoryState.READY }
		.map { sessionRepository.currentSession.value }
		.distinctUntilChanged()
		.onEach { session ->
			if (session != null) {
				Timber.i("Found a session in the session repository, waiting for the currentUser in the application class.")

				showSplash()

				val currentUser = userRepository.currentUser.first { it != null }
				Timber.i("CurrentUser changed to ${currentUser?.id} while waiting for startup.")

				lifecycleScope.launch {
					openNextActivity()
				}
			} else {
				// Clear audio queue in case left over from last run
				mediaManager.clearAudioQueue()

				val server = if (selectServer) null else startupViewModel.getLastServer() ?: connectPresetServer()
				// Connecting takes a while, the app may have been left in the meantime
				lifecycle.withResumed {
					if (server != null) showServer(server.id)
					else showServerSelection()
				}
			}
		}.launchIn(lifecycleScope)

	private suspend fun connectPresetServer(): Server? {
		val connected = withTimeoutOrNull(PRESET_SERVER_TIMEOUT) { startupViewModel.connect(null) } == true
		if (!connected) {
			Toast.makeText(this, getString(R.string.connection_server_failed, ServerRepository.DEFAULT_SERVER), Toast.LENGTH_LONG).show()
		}
		return startupViewModel.getLastServer()
	}

	private suspend fun openNextActivity() {
		// Opening the home closes this screen and the update dialog with it. Without an answer the start goes on.
		if (withTimeoutOrNull(UPDATE_CHECK_TIMEOUT) { updateCheck.await() } == true) return

		val itemId = when {
			intent.action == Intent.ACTION_VIEW && intent.data != null -> intent.data.toString()
			else -> intent.getStringExtra(EXTRA_ITEM_ID)
		}?.toUUIDOrNull()
		val itemIsUserView = intent.getBooleanExtra(EXTRA_ITEM_IS_USER_VIEW, false)

		Timber.i("Determining next activity (action=${intent.action}, itemId=$itemId, itemIsUserView=$itemIsUserView)")

		// Update background worker
		with(ProcessLifecycleOwner.get().lifecycleScope) {
			launch {
				// Cancel all current workers
				workManager.cancelAllWork().await()

				// Recreate periodic workers
				LeanbackChannelWorker.enqueue(workManager)
			}

			// Update WebSockets
			launch { socketListener.updateSession() }
		}

		// Create destination
		val destination = when {
			// Search is requested
			intent.action == Intent.ACTION_SEARCH -> Destinations.search(
				query = intent.getStringExtra(SearchManager.QUERY)
			)
			// User view item is requested
			itemId != null && itemIsUserView -> runCatching {
				val item = withContext(Dispatchers.IO) {
					api.userLibraryApi.getItem(itemId = itemId).content
				}
				itemLauncher.getUserViewDestination(item)
			}.onFailure { throwable ->
				Timber.w(throwable, "Failed to retrieve item $itemId from server.")
			}.getOrNull()
			// Other item is requested
			itemId != null -> Destinations.itemDetails(itemId)
			// No destination requested, use default
			else -> null
		}

		navigationRepository.reset(destination, true)
		// Every launch to the home, including coming back from the TV's home, opens on the splash, not a half-loaded home.
		showHomeSplash = destination == null

		val intent = Intent(this, MainActivity::class.java)
		// Clear navigation history
		intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_TASK_ON_HOME)
		Timber.i("Opening next activity $intent")
		startActivity(intent)
		// Both screens show the same splash; no slide or flash between them.
		@Suppress("DEPRECATION")
		overridePendingTransition(0, 0)
		finishAfterTransition()
	}

	// Fragment switching
	private fun showSplash() {
		// Prevent progress bar flashing
		if (supportFragmentManager.findFragmentById(R.id.content_view) is SplashFragment) return

		supportFragmentManager.commit {
			replace<SplashFragment>(R.id.content_view)
		}
	}

	private fun showConnectionCheck() = supportFragmentManager.commit {
		replace<ConnectionCheckFragment>(R.id.content_view)
	}

	private fun showServer(id: UUID) = supportFragmentManager.commit {
		replace<StartupToolbarFragment>(R.id.content_view)
		add<ServerFragment>(
			R.id.content_view, null, createBundle {
				putString(ServerFragment.ARG_SERVER_ID, id.toString())
			}
		)
	}

	private fun showServerSelection() = supportFragmentManager.commit {
		replace<StartupToolbarFragment>(R.id.content_view)
		add<SelectServerFragment>(R.id.content_view)
	}

	override fun onNewIntent(intent: Intent) {
		super.onNewIntent(intent)
		setIntent(intent)
	}
}
