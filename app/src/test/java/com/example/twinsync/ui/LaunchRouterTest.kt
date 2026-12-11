package com.example.twinsync.ui

import com.example.twinsync.ui.model.DeviceRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchRouterTest {

    private class FakeIntentSource(
        private val booleans: Map<String, Boolean> = emptyMap(),
        private val strings: Map<String, String> = emptyMap(),
        private val ints: Map<String, Int> = emptyMap(),
        private val longs: Map<String, Long> = emptyMap()
    ) : LaunchIntentSource {
        override fun getBoolean(key: String, default: Boolean): Boolean = booleans[key] ?: default
        override fun getString(key: String): String? = strings[key]
        override fun getInt(key: String, default: Int): Int = ints[key] ?: default
        override fun getLong(key: String, default: Long): Long = longs[key] ?: default
        override fun hasExtra(key: String): Boolean =
            booleans.containsKey(key) || strings.containsKey(key) || ints.containsKey(key) || longs.containsKey(key)
    }

    @Test
    fun releaseModeIgnoresAllAutomationExtras() {
        val router = LaunchRouter(automationEnabled = false)
        val fullSource = FakeIntentSource(
            booleans = mapOf(
                LaunchRouter.EXTRA_SELF_TEST to true,
                LaunchRouter.EXTRA_SELF_TEST_2 to true,
                LaunchRouter.EXTRA_SELF_TEST_3 to true,
                LaunchRouter.EXTRA_SELF_TEST_4 to true,
                LaunchRouter.EXTRA_OPEN_PAIRING_MODE to true,
                LaunchRouter.EXTRA_CONFIRM_SAS to true,
                LaunchRouter.EXTRA_DISCONNECT to true,
                LaunchRouter.EXTRA_DEVICE_CHECK to true,
                LaunchRouter.EXTRA_OPEN_DIAGNOSTICS to true,
                LaunchRouter.EXTRA_OPEN_PAIRING to true,
                LaunchRouter.EXTRA_OPEN_MIRROR to true
            ),
            strings = mapOf(
                LaunchRouter.EXTRA_ROLE to "host",
                LaunchRouter.EXTRA_CONNECT_HOST to "192.168.1.100:45873",
                LaunchRouter.EXTRA_UDP_PEER_OVERRIDE to "10.0.2.2:45875"
            ),
            ints = mapOf(
                LaunchRouter.EXTRA_UDP_LOCAL_PORT to 45874
            ),
            longs = mapOf(
                LaunchRouter.EXTRA_SELF_TEST_2_KEEPALIVE_MS to 5000L
            )
        )

        val decisions = router.route(fullSource)
        assertTrue("In release mode (automationEnabled=false), route MUST return emptyList", decisions.isEmpty())
    }

    @Test
    fun nullIntentReturnsEmptyList() {
        val router = LaunchRouter(automationEnabled = true)
        val decisions = router.route(null as LaunchIntentSource?)
        assertTrue(decisions.isEmpty())
    }

    @Test
    fun debugModeParsesRoleDecisions() {
        val router = LaunchRouter(automationEnabled = true)

        val hostSource = FakeIntentSource(strings = mapOf(LaunchRouter.EXTRA_ROLE to "host"))
        val hostDecisions = router.route(hostSource)
        assertEquals(listOf(LaunchDecision.SetRole(DeviceRole.HOST_STANDBY)), hostDecisions)

        val ctrlSource = FakeIntentSource(strings = mapOf(LaunchRouter.EXTRA_ROLE to "controller"))
        val ctrlDecisions = router.route(ctrlSource)
        assertEquals(listOf(LaunchDecision.SetRole(DeviceRole.CONTROLLER)), ctrlDecisions)
    }

    @Test
    fun debugModeParsesPairingAndConnectionExtras() {
        val router = LaunchRouter(automationEnabled = true)

        val openPairingSource = FakeIntentSource(booleans = mapOf(LaunchRouter.EXTRA_OPEN_PAIRING_MODE to true))
        assertEquals(listOf(LaunchDecision.OpenPairingMode), router.route(openPairingSource))

        val connectSource = FakeIntentSource(
            strings = mapOf(LaunchRouter.EXTRA_CONNECT_HOST to "192.168.1.50:45873"),
            booleans = mapOf(LaunchRouter.EXTRA_FORCE_PAIRING to false)
        )
        assertEquals(
            listOf(LaunchDecision.ConnectHost("192.168.1.50", 45873, false)),
            router.route(connectSource)
        )

        val sasSource = FakeIntentSource(booleans = mapOf(LaunchRouter.EXTRA_CONFIRM_SAS to true))
        assertEquals(listOf(LaunchDecision.ConfirmSas(true)), router.route(sasSource) as List<LaunchDecision>)

        val disconnectSource = FakeIntentSource(booleans = mapOf(LaunchRouter.EXTRA_DISCONNECT to true))
        assertEquals(listOf(LaunchDecision.Disconnect), router.route(disconnectSource))
    }

    @Test
    fun debugModeParsesSelfTestsAndDialogDecisions() {
        val router = LaunchRouter(automationEnabled = true)

        val st1 = router.route(FakeIntentSource(booleans = mapOf(LaunchRouter.EXTRA_SELF_TEST to true)))
        assertEquals(listOf(LaunchDecision.RunSelfTest1()), st1)

        val st2 = router.route(FakeIntentSource(
            booleans = mapOf(LaunchRouter.EXTRA_SELF_TEST_2 to true),
            longs = mapOf(LaunchRouter.EXTRA_SELF_TEST_2_KEEPALIVE_MS to 12_000L)
        ))
        assertEquals(listOf(LaunchDecision.RunSelfTest2(12_000L)), st2)

        val st3 = router.route(FakeIntentSource(
            booleans = mapOf(LaunchRouter.EXTRA_SELF_TEST_3 to true),
            strings = mapOf(LaunchRouter.EXTRA_SELF_TEST_3_MODE to "ladder"),
            ints = mapOf(LaunchRouter.EXTRA_SELF_TEST_3_W to 720, LaunchRouter.EXTRA_SELF_TEST_3_H to 1600),
            longs = mapOf(LaunchRouter.EXTRA_SELF_TEST_3_DURATION_MS to 2500L)
        ))
        assertEquals(listOf(LaunchDecision.RunSelfTest3("ladder", 720, 1600, 2500L)), st3)

        val st4 = router.route(FakeIntentSource(
            booleans = mapOf(LaunchRouter.EXTRA_SELF_TEST_4 to true),
            strings = mapOf(LaunchRouter.EXTRA_SELF_TEST_4_MODE to "t2")
        ))
        assertEquals(listOf(LaunchDecision.RunSelfTest4("t2")), st4)

        val check = router.route(FakeIntentSource(booleans = mapOf(LaunchRouter.EXTRA_DEVICE_CHECK to true)))
        assertEquals(listOf(LaunchDecision.ShowDeviceCheck), check)

        val diag = router.route(FakeIntentSource(booleans = mapOf(LaunchRouter.EXTRA_OPEN_DIAGNOSTICS to true)))
        assertEquals(listOf(LaunchDecision.ShowDiagnostics), diag)

        val mirror = router.route(FakeIntentSource(
            booleans = mapOf(LaunchRouter.EXTRA_OPEN_MIRROR to true),
            ints = mapOf("content_width" to 1080, "content_height" to 2340)
        ))
        assertEquals(listOf(LaunchDecision.OpenMirror(1080, 2340)), mirror)
    }

    @Test
    fun debugModeParsesUdpBridgeConfiguration() {
        val router = LaunchRouter(automationEnabled = true)
        val source = FakeIntentSource(
            ints = mapOf(LaunchRouter.EXTRA_UDP_LOCAL_PORT to 45874),
            strings = mapOf(LaunchRouter.EXTRA_UDP_PEER_OVERRIDE to "10.0.2.2:45875")
        )
        val decisions = router.route(source)
        assertEquals(
            listOf(LaunchDecision.ConfigureUdpBridge(45874, "10.0.2.2", 45875)),
            decisions
        )
    }
}
