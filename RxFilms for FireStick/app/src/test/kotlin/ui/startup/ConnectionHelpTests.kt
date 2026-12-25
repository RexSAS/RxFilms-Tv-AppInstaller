package org.jellyfin.androidtv.ui.startup.fragment

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.jellyfin.androidtv.R

class ConnectionHelpTests : FunSpec({
	test("the help names the part that is broken") {
		connectionHelp(canControl = false, vpnActive = false) shouldBe R.string.connection_help_permission
		connectionHelp(canControl = true, vpnActive = false) shouldBe R.string.connection_help_tunnel
		connectionHelp(canControl = true, vpnActive = true) shouldBe R.string.connection_help_server
		connectionHelp(canControl = false, vpnActive = true) shouldBe R.string.connection_help_server
	}
})
