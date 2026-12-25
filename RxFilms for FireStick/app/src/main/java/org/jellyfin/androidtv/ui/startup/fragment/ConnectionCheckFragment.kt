package org.jellyfin.androidtv.ui.startup.fragment

import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.Fragment
import androidx.fragment.compose.content
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.auth.repository.ServerRepository
import org.jellyfin.androidtv.ui.base.CircularProgressIndicator
import org.jellyfin.androidtv.ui.base.JellyfinTheme
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.button.Button
import org.jellyfin.androidtv.ui.startup.StartupActivity
import org.jellyfin.androidtv.ui.startup.StartupViewModel
import org.jellyfin.androidtv.util.WireGuardTunnel
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import kotlin.time.Duration.Companion.seconds

private val FAILED_AFTER = 15.seconds
private val POLL_INTERVAL = 1.seconds

/** First page on TVs with WireGuard: opens the app once the server answers, or says what is wrong and keeps trying. */
class ConnectionCheckFragment : Fragment() {
	private val startupViewModel: StartupViewModel by activityViewModel()

	override fun onCreateView(
		inflater: LayoutInflater,
		container: ViewGroup?,
		savedInstanceState: Bundle?
	) = content {
		val activity = requireActivity() as StartupActivity
		JellyfinTheme {
			ConnectionCheck(
				startupViewModel = startupViewModel,
				onConnected = activity::onServerReached,
				onRequestControl = activity::requestPermissions,
				onChangeServer = activity::changeServer,
			)
		}
	}
}

@Composable
private fun ConnectionCheck(
	startupViewModel: StartupViewModel,
	onConnected: () -> Unit,
	onRequestControl: () -> Unit,
	onChangeServer: () -> Unit,
) {
	val context = LocalContext.current
	val lifecycle = LocalLifecycleOwner.current.lifecycle
	val tryAgainFocus = remember { FocusRequester() }
	var attempt by remember { mutableIntStateOf(0) }
	var failed by remember { mutableStateOf(false) }
	var vpnActive by remember { mutableStateOf(WireGuardTunnel.isVpnActive(context)) }
	var address by remember { mutableStateOf(ServerRepository.DEFAULT_SERVER) }

	LaunchedEffect(attempt) {
		failed = false
		launch {
			delay(FAILED_AFTER)
			failed = true
		}
		launch {
			while (true) {
				vpnActive = WireGuardTunnel.isVpnActive(context)
				delay(POLL_INTERVAL)
			}
		}

		if (attempt > 0) WireGuardTunnel.restart(context)
		val server = startupViewModel.getStartupServer()
		if (server != null) address = server.address
		// The server's answer decides, not the VPN: at home it is reachable without the tunnel
		while (!startupViewModel.connect(server)) delay(POLL_INTERVAL)
		lifecycle.withResumed { onConnected() }
	}

	LaunchedEffect(failed) {
		if (failed) tryAgainFocus.requestFocus()
	}

	Column(
		modifier = Modifier
			.fillMaxSize()
			.background(Color.Black),
		horizontalAlignment = Alignment.CenterHorizontally,
		verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
	) {
		Image(
			painter = painterResource(R.drawable.app_logo),
			contentDescription = stringResource(R.string.app_name),
			modifier = Modifier.size(420.dp, 120.dp),
		)
		Text(
			text = stringResource(
				when {
					vpnActive -> R.string.connection_wireguard_connected
					failed -> R.string.connection_wireguard_failed
					else -> R.string.connection_wireguard_connecting
				}
			),
			color = Color.White,
			fontSize = 18.sp,
		)
		Text(
			text = stringResource(if (failed) R.string.connection_server_failed else R.string.connection_server_connecting, address),
			color = Color.White,
			fontSize = 18.sp,
		)

		if (failed) {
			Text(
				text = stringResource(connectionHelp(WireGuardTunnel.canControl(context), vpnActive)) +
					"\n" + stringResource(R.string.connection_waiting),
				modifier = Modifier.widthIn(max = 560.dp),
				color = Color.LightGray,
				fontSize = 14.sp,
				textAlign = TextAlign.Center,
			)
			Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
				Button(
					onClick = { if (WireGuardTunnel.canControl(context)) attempt++ else onRequestControl() },
					modifier = Modifier.focusRequester(tryAgainFocus),
				) { Text(stringResource(R.string.connection_try_again)) }
				Button(
					onClick = {
						if (!WireGuardTunnel.openApp(context)) {
							Toast.makeText(context, R.string.connection_wireguard_failed, Toast.LENGTH_LONG).show()
						}
					},
				) { Text(stringResource(R.string.connection_open_wireguard)) }
				Button(onClick = onChangeServer) { Text(stringResource(R.string.connection_change_server)) }
			}
		} else {
			CircularProgressIndicator(color = Color.White, modifier = Modifier.size(40.dp))
		}
	}
}

/** What to do about an unreachable server. An active VPN comes first: then WireGuard control isn't the problem. */
@StringRes
internal fun connectionHelp(canControl: Boolean, vpnActive: Boolean): Int = when {
	vpnActive -> R.string.connection_help_server
	!canControl -> R.string.connection_help_permission
	else -> R.string.connection_help_tunnel
}
