package com.tiredvpn.android.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards properties of `TiredVpnService` and friends that a JVM unit test
 * cannot reach.
 *
 * Nothing here is a substitute for a real test; where the logic could be
 * lifted out it was, and it has its own file — ServiceLifecycleTest,
 * ControlChannelTest, ReconnectGuardsTest, NetworkEventGateTest,
 * ServerStoreIntegrityTest. What is left lives inside a VpnService, a
 * BroadcastReceiver and a WorkManager Worker, and several of the defects were
 * precisely of the kind that a test on the extracted function cannot see: the
 * function was right, the call site was not. Same trade as
 * ArgLoggingCallSiteTest: a rule that can be checked beats a rule written in a
 * comment above the line that broke.
 */
class VpnCoreCallSiteTest {

    private fun sourceRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "src/main/java").isDirectory) dir = dir.parentFile
        return File(requireNotNull(dir) { "cannot locate src/main/java from ${File("").absolutePath}" }, "src/main/java")
    }

    private fun rawSource(name: String): String =
        sourceRoot().walkTopDown().single { it.isFile && it.name == name }.readText()

    /**
     * The file with comments removed.
     *
     * Everything below asks about code, and several of these rules are stated
     * in a comment right next to the line they govern — "the `if (true)` this
     * replaces", "10.9.0.x is a placeholder". Scanning the raw text made those
     * comments fail their own assertions, which is the polite version of a
     * test that passes because it found the word rather than the behaviour.
     */
    private fun source(name: String): String = stripComments(rawSource(name))

    private fun sourceOrNull(name: String): String? =
        sourceRoot().walkTopDown().firstOrNull { it.isFile && it.name == name }?.readText()

    /**
     * Every Kotlin file in main, comments stripped, keyed by file name.
     *
     * For rules of the form "nothing anywhere calls this". Asking one file
     * answers a narrower question than the rule states — see rule 7 in
     * verification.md, where a guard placed in the common funnel missed the
     * one of eleven entry points that bypassed it.
     */
    private fun allSources(): Map<String, String> =
        sourceRoot().walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .associate { it.name to stripComments(it.readText()) }

    private fun stripComments(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                text.startsWith("\"\"\"", i) -> {
                    val end = text.indexOf("\"\"\"", i + 3)
                    val stop = if (end < 0) text.length else end + 3
                    out.append(text, i, stop)
                    i = stop
                }
                c == '"' || c == '\'' -> {
                    out.append(c)
                    i++
                    while (i < text.length) {
                        val d = text[i]
                        out.append(d)
                        i++
                        if (d == '\\' && i < text.length) {
                            out.append(text[i]); i++
                        } else if (d == c) break
                    }
                }
                text.startsWith("//", i) -> {
                    val nl = text.indexOf('\n', i)
                    i = if (nl < 0) text.length else nl
                }
                text.startsWith("/*", i) -> {
                    val end = text.indexOf("*/", i + 2)
                    i = if (end < 0) text.length else end + 2
                    out.append(' ')
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    /**
     * Comments gone and string contents blanked.
     *
     * For rules about call sites: a log line that mentions `disconnect()` in
     * its text is prose too, just prose the compiler keeps.
     */
    private fun callSites(name: String): String {
        val text = source(name)
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            when {
                text.startsWith("\"\"\"", i) -> {
                    val end = text.indexOf("\"\"\"", i + 3)
                    i = if (end < 0) text.length else end + 3
                    out.append("\"\"\"\"\"\"")
                }
                text[i] == '"' -> {
                    i++
                    while (i < text.length) {
                        val d = text[i]
                        i++
                        if (d == '\\' && i < text.length) i++ else if (d == '"') break
                    }
                    out.append("\"\"")
                }
                else -> { out.append(text[i]); i++ }
            }
        }
        return out.toString()
    }

    /** Everything from [header] up to the next member declaration. */
    private fun bodyAfter(code: String, header: String): String {
        val start = code.indexOf(header)
        assertTrue("header not found in source: $header", start >= 0)
        val rest = code.substring(start + header.length)
        val end = Regex("""\n {4}(private |internal |public )?(@Volatile )?(suspend )?(fun|val|var|class|object|companion|override|data) """)
            .find(rest)?.range?.first ?: rest.length
        return rest.substring(0, end)
    }

    private fun occurrences(text: String, needle: String): Int {
        var i = 0
        var n = 0
        while (true) {
            val at = text.indexOf(needle, i)
            if (at < 0) return n
            n++
            i = at + needle.length
        }
    }

    // --- positive control (rule 2) ------------------------------------------

    @Test
    fun `the scanner actually reads the sources it asserts about`() {
        val service = rawSource("TiredVpnService.kt")
        assertTrue("TiredVpnService.kt looks empty", service.length > 50_000)
        assertTrue(
            "the comment stripper must remove prose but keep code",
            stripComments("val a = 1 // disconnect()\n/* if (true) */ val b = 2")
                .let { !it.contains("disconnect()") && !it.contains("if (true)") && it.contains("val b = 2") }
        )
        assertTrue(
            "the stripper must not eat a // inside a string literal",
            stripComments("""val r = "0.0.0.0/0"""").contains("0.0.0.0/0")
        )
        assertTrue("scanner cannot see a known landmark", service.contains("class TiredVpnService : VpnService()"))
        assertTrue(source("ServerRepository.kt").contains("object ServerRepository"))
        assertTrue(source("VpnWatchdogWorker.kt").contains("class VpnWatchdogWorker"))
    }

    // --- the system's own start request ---------------------------------------

    /**
     * Reproduced on an emulator with the 1.11.0 release: switching always-on
     * on in Settings started the service with `android.net.VpnService` as the
     * action, onStartCommand logged it and did nothing, and the VPN stayed
     * down. With "Block connections without VPN" that is a device with no
     * network until the user opens the app.
     */
    @Test
    fun `an always-on start connects like a tap on Connect`() {
        val body = bodyAfter(
            callSites("TiredVpnService.kt"),
            "override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {"
        )
        val branch = Regex("""ACTION_CONNECT,\s*SERVICE_INTERFACE\s*->\s*\{""").find(body)
        assertTrue("SERVICE_INTERFACE must share the connect branch", branch != null)
        val rest = body.substring(branch!!.range.last)
        val connectAt = rest.indexOf("connect(config)")
        assertTrue("the shared branch must connect", connectAt >= 0)
        assertTrue(
            "and it must be the connect branch, not a later one",
            connectAt < rest.indexOf("ACTION_DISCONNECT ->")
        )
    }

    /**
     * The platform skips its start when our VPN is already established but not
     * while it is being set up (Vpn.startAlwaysOnVpn says as much), so the
     * request can land mid-connect. It must not run the clean slate a tap runs.
     */
    @Test
    fun `an always-on start leaves a live or coming tunnel alone`() {
        val body = bodyAfter(
            callSites("TiredVpnService.kt"),
            "override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {"
        )
        val guard = Regex("""if \(intent\.action == SERVICE_INTERFACE\) \{\s*if \(_state\.value is VpnState\.Connected \|\|""").find(body)
        assertTrue("the always-on start must check for an existing tunnel first", guard != null)
        val reset = body.indexOf("forceResetCore(")
        assertTrue("before the clean slate", guard!!.range.first < reset)
        assertTrue(
            "and return from inside the guard, without touching it",
            Regex("""VpnState\.Connecting && connectionJob\?\.isActive == true\)\s*\)\s*\{\s*FileLogger\.i\(TAG, ""\)\s*return START_STICKY\s*\}""")
                .containsMatchIn(body.substring(guard.range.first, reset))
        )
    }

    // --- 1.1 persistent flags belong to the user's intent --------------------

    @Test
    fun `the persistent stop flags are written from exactly one place`() {
        val service = source("TiredVpnService.kt")

        assertEquals(
            "BootReceiver.markVpnDisconnected must be reached only through applyStopIntent",
            1, occurrences(service, "BootReceiver.markVpnDisconnected(")
        )
        assertEquals(
            "VpnWatchdogWorker.cancel must be reached only through applyStopIntent",
            1, occurrences(service, "VpnWatchdogWorker.cancel(")
        )

        val gated = service.lines().filter {
            it.contains("BootReceiver.markVpnDisconnected(") ||
                it.contains("VpnWatchdogWorker.cancel(") ||
                it.contains("VpnWatchdogWorker.markUserDisconnect(")
        }
        assertEquals("expected three gated writes", 3, gated.size)
        for (line in gated) {
            assertTrue("unguarded persistent write: ${line.trim()}", line.contains("DisconnectPolicy."))
        }
    }

    @Test
    fun `every teardown names the intent it is acting on`() {
        val service = callSites("TiredVpnService.kt")
        val calls = Regex("""(?<![A-Za-z])disconnect\(([^)]*)\)""").findAll(service)
            .map { it.groupValues[1].trim() }
            .filter { !it.startsWith("intent: StopIntent") }
            .toList()

        assertTrue("no disconnect() call sites found - the scan is broken", calls.isNotEmpty())
        for (arg in calls) {
            assertTrue("disconnect() called without an intent: disconnect($arg)", arg.startsWith("StopIntent."))
        }
        // onRevoke is the one that must not be lumped in with the user, and
        // the one that must not be lumped in with a technical failure either.
        assertTrue(
            "onRevoke must tear down with StopIntent.REVOKED",
            Regex("""onRevoke\(\)[\s\S]{0,1600}?disconnect\(StopIntent\.REVOKED\)""").containsMatchIn(service)
        )
    }

    // --- 1.2 the null intent of a sticky restart -----------------------------

    @Test
    fun `a null start intent is handled and raises the notification first`() {
        val service = source("TiredVpnService.kt")
        assertTrue(
            "onStartCommand must handle intent == null",
            service.contains("if (intent == null) return handleStickyRestart()")
        )

        val body = bodyAfter(service, "private fun handleStickyRestart(): Int {")
        assertTrue("sticky restart must consult the persistent flags", body.contains("VpnWatchdogWorker.shouldVpnBeConnected("))
        assertTrue("sticky restart must go through StickyRestart.decide", body.contains("StickyRestart.decide("))
        assertTrue("sticky restart must be able to stop the service", body.contains("stopSelf()"))
        assertTrue(
            "startForeground must come before any slow work or stopSelf",
            body.indexOf("startForeground(") in 0 until body.indexOf("stopSelf()")
        )
    }

    // --- 1.3 a reconnect is not an error ------------------------------------

    @Test
    fun `reconnect stages are not published as errors`() {
        val service = source("TiredVpnService.kt")
        for (text in listOf("Reconnecting...", "Checking network...", "Waiting for network...")) {
            assertFalse(
                "\"$text\" must not be a VpnState.Error - MainActivity paints it as disconnected and " +
                    "both the watchdog and AirplaneModeReceiver kick the service on it",
                service.contains("""VpnState.Error("$text""")
            )
        }
        assertTrue(
            "the reconnect stages must go through enterReconnectingState",
            occurrences(service, "enterReconnectingState(") >= 4
        )
    }

    // --- 2.1 liveness -------------------------------------------------------

    @Test
    fun `the core liveness question is asked once, in one shape`() {
        val service = source("TiredVpnService.kt")
        val raw = Regex("""tiredvpnProcess\?\.isRunning""").findAll(service).count()
        assertEquals(
            "isRunning must be read only by the coreStarted property; the six ad-hoc readings " +
                "included three that were inverted (`== true != true`) and one with an unreachable elvis",
            1, raw
        )
        assertTrue(service.contains("private val coreStarted: Boolean get() = tiredvpnProcess?.isRunning == true"))
        assertFalse("`== true != true` is !isRunning written the long way", service.contains("== true != true"))
        assertFalse(service.contains("== true == true"))
        assertFalse(service.contains("isRunning == true ?:"))
    }

    @Test
    fun `an error from the core is terminal on the Kotlin side too`() {
        val jni = source("NativeProcessJNI.kt")
        assertTrue("both terminal states must go through markExited", jni.contains("private fun markExited(code: Int)"))
        val whenBody = jni.substringAfter("when (state) {")
        assertTrue(""""error" must clear isStarted""", Regex(""""error" ->[\s\S]{0,900}?markExited\(""").containsMatchIn(whenBody))
        assertTrue(""""disconnected" must clear isStarted""", Regex(""""disconnected" ->[\s\S]{0,200}?markExited\(""").containsMatchIn(whenBody))
    }

    @Test
    fun `the health check asks about the tunnel, not only about the process`() {
        val service = source("TiredVpnService.kt")
        val body = bodyAfter(service, "private fun startHealthCheck() {")
        assertTrue(
            "checkTunnelHealth was written and never called; the health check is its caller",
            body.contains("checkTunnelHealth()")
        )
        assertTrue("a silent tunnel must trigger the reconnect path", body.contains("handleControlSocketBroken()"))
        // Proxy mode has no control channel, so the keepalive clock never
        // advances there and must not be read as death.
        assertTrue(
            "checkTunnelHealth must opt out when there is no control channel",
            bodyAfter(service, "fun checkTunnelHealth(): Boolean {").contains("controlChannel == null")
        )
    }

    // --- 3 control socket ---------------------------------------------------

    @Test
    fun `the control socket is reached only through ControlChannel`() {
        val service = source("TiredVpnService.kt")
        assertFalse(
            "no raw LocalSocket field may survive - five writers and three readers over one is what this fixes",
            service.contains("controlSocket")
        )
        assertEquals(
            "setFileDescriptorsForSend belongs to the transport adapter alone",
            1, occurrences(service, "setFileDescriptorsForSend(")
        )
        assertTrue(
            "the adapter is the only place that touches the send attachment",
            service.substringAfter("private class LocalSocketTransport").substringBefore("private val exceptionHandler")
                .contains("setFileDescriptorsForSend(fds)")
        )
    }

    @Test
    fun `the attachment is cleared inside the same critical section`() {
        val channel = source("ControlChannel.kt")
        val send = bodyAfter(channel, "fun send(json: String, fd: FileDescriptor? = null) {")
        assertTrue("send must be synchronized", send.contains("synchronized(writeLock)"))
        assertTrue("the attachment must be cleared in a finally", Regex("""finally\s*\{[\s\S]{0,300}?attachFds\(null\)""").containsMatchIn(send))
    }

    @Test
    fun `only one reader is ever wrapped around the control stream`() {
        val service = source("TiredVpnService.kt")
        assertFalse(
            "a second BufferedReader loses whatever the first one buffered ahead",
            service.contains("inputStream.bufferedReader()")
        )
        assertEquals(1, occurrences(source("ControlChannel.kt"), "transport.input.bufferedReader()"))
    }

    @Test
    fun `no declared read timeout is enforced by cancelling a coroutine`() {
        val service = source("TiredVpnService.kt")
        assertFalse(
            "withTimeoutOrNull around a blocking readLine cancels a coroutine and leaves the socket reading",
            service.contains("withTimeoutOrNull(15000)")
        )
        // The number handed to readLine is the socket option, so it has to be
        // the real budget. Since ConnectDeadline landed it is no longer the
        // bare constant: it is what is left of the attempt, capped by the
        // socket's standing ceiling. Both halves are asserted, because either
        // one alone brings back a read nobody is measuring — an uncapped
        // remainder outlives the socket's contract, and the bare ceiling
        // outlives the attempt.
        val sendTunFd = bodyAfter(service, "private suspend fun sendTunFd(")
        assertTrue(
            "the set_fd read must be bounded by what is left of the attempt",
            sendTunFd.contains("budget.requireSocketTimeoutMs(")
        )
        assertTrue(
            "and by the socket's standing ceiling",
            sendTunFd.contains("SET_FD_READ_TIMEOUT.toLong()")
        )
        assertTrue(
            "the value computed from both is the one the read gets",
            sendTunFd.contains("channel.readLine(readMs)")
        )
        assertFalse(
            "an untimed readLine() here is the blocking read this rule exists to stop",
            Regex("""channel\.readLine\(\s*\)""").containsMatchIn(sendTunFd)
        )
        assertTrue(
            "the timed read must set the socket option, not just a coroutine deadline",
            source("ControlChannel.kt")
                .substringAfter("fun readLine(timeoutMs: Int): String?")
                .contains("transport.setReadTimeoutMs(timeoutMs)")
        )
    }

    // --- 4 cancellation that cancels -----------------------------------------

    @Test
    fun `the protect server closes its listening socket before cancelling the job`() {
        val service = source("TiredVpnService.kt")
        val body = bodyAfter(service, "private fun stopProtectServer() {")
        val closeAt = body.indexOf("socket?.close()")
        val cancelAt = body.indexOf("protectServerJob?.cancel()")
        assertTrue("the listening socket must be closed", closeAt >= 0)
        assertTrue("the job must still be cancelled", cancelAt >= 0)
        assertTrue(
            "closing has to come first: cancelling a Job does not interrupt a blocking Os.accept",
            closeAt < cancelAt
        )
        assertTrue("live sessions must be woken", body.contains("session.wake()"))
        assertFalse(
            "and not closed: a session closes its own descriptor, closing it here freed the number under a live handler",
            body.contains("Os.close(") || body.substringAfter("val sessions").contains(".close()")
        )
    }

    @Test
    fun `protect clients get a read deadline and a ceiling`() {
        val service = callSites("TiredVpnService.kt")
        val start = bodyAfter(service, "private fun startProtectServer(socketPath: String) {")
        assertTrue(
            "a silent client must not hold its thread forever: socket read timeout on every API level",
            start.contains("client.soTimeout = PROTECT_CLIENT_READ_TIMEOUT_MS.toInt()")
        )
        assertFalse(
            "no coroutine that closes the descriptor under the handler on a timer",
            start.contains("delay(PROTECT_CLIENT_READ_TIMEOUT_MS)")
        )
        assertTrue("the number of live handlers must be bounded", start.contains("MAX_PROTECT_CLIENTS"))
    }

    /**
     * Dispatchers.IO is shared with the whole service and has been exhausted
     * by wedged native calls. A protect handler queued behind them starts
     * after the core's 5-second wait, and protect() then marks whatever socket
     * has the number by then.
     */
    @Test
    fun `protect requests are served on their own threads`() {
        val service = callSites("TiredVpnService.kt")
        val start = bodyAfter(service, "private fun startProtectServer(socketPath: String) {")
        assertTrue("the server runs on its own dispatcher", start.contains("scope.launch(protectDispatcher)"))
        assertFalse("and nothing in it falls back to Dispatchers.IO", start.contains("Dispatchers.IO"))
        assertTrue(
            "a fixed pool of PROTECT_THREADS",
            service.contains("Executors.newFixedThreadPool(PROTECT_THREADS)") &&
                service.contains("val protectDispatcher = protectExecutor.asCoroutineDispatcher()")
        )
        val threads = Regex("""PROTECT_THREADS = (\d+)""").find(service)?.groupValues?.get(1)?.toInt()
        assertTrue("2 to 4 threads: one sits in accept()", threads != null && threads in 2..4)
        assertTrue("every request goes through a ProtectSession", start.contains("ProtectSession(LocalSocketProtectTransport(client))"))
        val destroy = bodyAfter(service, "override fun onDestroy() {")
        assertTrue("the pool is shut down with the service", destroy.contains("protectExecutor.shutdown()"))
    }

    /**
     * What makes the window between connect() and protect() harmless today:
     * the service's own uid is outside its tunnel. In exclude mode that is
     * addDisallowedApplication(packageName); in include mode the allow-list
     * must never contain this app.
     */
    @Test
    fun `the app's own traffic stays outside its tunnel in both split modes`() {
        val service = callSites("TiredVpnService.kt")
        assertEquals(
            "both builders (tun and proxy) exclude this app when no allow-list is used",
            2, Regex("""if \(!usesAllowedApps\) \{\s*builder\.addDisallowedApplication\(packageName\)""").findAll(service).count()
        )
        val apply = bodyAfter(service, "private fun applySplitTunneling(builder: Builder, profileId: String?): Boolean {")
        val include = apply.substring(apply.indexOf("SplitTunnelSettings.includeList(").coerceAtLeast(0))
        assertTrue(
            "the include branch builds its list through includeList with this app's package",
            apply.contains("SplitTunnelSettings.includeList(selectedApps, packageName, GOOGLE_COMPANION_PACKAGES)")
        )
        assertTrue(
            "an allow-list emptied by the filter falls back to the exclude path",
            Regex("""if \(appsToAllow\.isEmpty\(\)\) \{[\s\S]*?return false""").containsMatchIn(include)
        )
        assertFalse("no allow-list is built by hand any more", apply.contains("LinkedHashSet(selectedApps)"))
    }

    @Test
    fun `the reconnect lock is never released without its token`() {
        val service = source("TiredVpnService.kt")
        assertFalse("the bare Mutex allowed an ownerless unlock()", service.contains("reconnectMutex"))
        assertEquals(
            "every release must name a token",
            0, Regex("""reconnectLock\.release\(\s*\)""").findAll(service).count()
        )
        assertTrue(service.contains("reconnectLock.forceRelease()"))
        assertTrue(service.contains("reconnectLock.tryAcquire()"))
    }

    @Test
    fun `cleanup is gated on the connection generation`() {
        val service = source("TiredVpnService.kt")
        assertTrue("connect() must open a generation", service.contains("connectGeneration.begin()"))
        assertTrue(
            "one helper asks the question, so the answer cannot drift between teardowns",
            service.contains("private fun stillOurs(generation: Int, step: String): Boolean")
        )
        assertTrue(
            "cleanupFailedConnection must refuse to run for a superseded attempt",
            bodyAfter(service, "private fun cleanupFailedConnection(generation: Int) {")
                .contains("stillOurs(generation,")
        )
        // Which steps are gated, and the ownership snapshots, are checked in
        // `cleaning up a failed connect is gated at every step, not only on
        // entry` and `every destructive step of a reconnect is gated on its
        // generation`.
    }

    @Test
    fun `the reconnect sequence does not schedule a retry while holding the lock`() {
        val service = source("TiredVpnService.kt")
        val sequence = bodyAfter(service, "private suspend fun executeReconnectSequence(generation: Int): Boolean {")
        assertFalse(
            "scheduleAutoReconnect needs the same lock, so calling it here always lost the retry",
            sequence.contains("scheduleAutoReconnect(")
        )
        assertTrue(
            "the caller retries after releasing the lock",
            Regex("""reconnectLock\.release\(token\)[\s\S]{0,800}?scheduleAutoReconnect\(config\)""").containsMatchIn(service)
        )
    }

    @Test
    fun `network change events pass through one gate`() {
        val service = source("TiredVpnService.kt")
        assertFalse("the non-atomic debounce field is gone", service.contains("lastNetworkChangeTime"))
        assertTrue(service.contains("networkChangeGate.tryEnter("))
        assertTrue("the work itself is serialized too", service.contains("networkChangeMutex.withLock"))
    }

    // --- the exit of a core we already replaced -------------------------------

    /**
     * Reproduced on a phone with the 1.11.0 release, 10 wifi/mobile switches:
     * every new attempt's start() stopped the core of the attempt before it,
     * that core's exit was taken for the current one dying during Connecting,
     * and the fast reconnect it scheduled stopped the new core in turn. 13-15
     * such exits per run, attempt counter past 20, tunnel dead, UI Connected.
     */
    @Test
    fun `only the current core's exit is acted on`() {
        val service = callSites("TiredVpnService.kt")
        val body = bodyAfter(service, "private fun launchCore(args: List<String>, label: String) {")
        val publish = body.indexOf("tiredvpnProcess = core")
        val start = body.indexOf("core.start()")
        assertTrue("the core must be published", publish >= 0)
        assertTrue("before start(), which is where the previous core's exit arrives", publish in 0 until start)
        assertTrue(
            "an exit counts only from the core in the field",
            Regex("""onExit = \{ code ->\s*if \(tiredvpnProcess === core\) \{\s*handleCoreExit\(code, label\)""").containsMatchIn(body)
        )
        assertEquals("every core goes through launchCore", 1, occurrences(service, "NativeProcessJNI("))
        assertEquals("both modes use it", 2, occurrences(service, "launchCore(args.drop(1), "))
    }

    // --- one TUN descriptor per live interface --------------------------------

    /**
     * Every path that makes an interface current must close the ones before
     * it. Only forceResetCore() emptied the ledger, so successful reconnects
     * and network switches each left a descriptor (and a dead tunN) behind.
     */
    @Test
    fun `every interface that becomes current closes the ones before it`() {
        val service = callSites("TiredVpnService.kt")
        val adopt = bodyAfter(service, "private fun adoptVpnInterface(vpnFd: ParcelFileDescriptor, step: String) {")
        assertTrue("adoption goes through the ledger", adopt.contains("tunHandles.handOver(vpnFd)"))
        assertTrue("and publishes the interface", adopt.contains("vpnInterface = vpnFd"))

        val connect = bodyAfter(service, "private suspend fun connectTunMode(config: VpnConfig, generation: Int, deadline: ConnectDeadline) {")
        val adoptAt = connect.indexOf("adoptVpnInterface(it, step = \"\")")
        assertTrue("a tun-mode connect adopts its interface", adoptAt >= 0)
        assertTrue("before Connected is published", adoptAt < connect.indexOf("_state.value = VpnState.Connected("))

        val proxy = bodyAfter(service, "private suspend fun connectProxyMode(config: VpnConfig, generation: Int) {")
        assertTrue("a proxy-mode connect adopts its interface", proxy.contains("adoptVpnInterface(vpnFd, step = \"\")"))

        val swap = bodyAfter(service, "private fun sendNetworkChangedCommand(")
        val sent = swap.indexOf("sendNetworkChangedWithFd(newVpnFd.fd, reason)")
        val adopted = swap.indexOf("adoptVpnInterface(newVpnFd, step = \"\")")
        assertTrue("a network switch adopts the new interface", adopted >= 0)
        assertTrue("after the core has been told about it", sent in 0 until adopted)
        assertFalse("and closes nothing by hand", swap.contains("oldVpn.close()"))
    }

    // --- 5 the core surviving cleanup ---------------------------------------

    @Test
    fun `every path that ends a connection attempt also cleans up the core`() {
        val service = source("TiredVpnService.kt")
        for (fn in listOf(
            "private fun cleanupFailedConnection(generation: Int) {",
            "private fun forceResetCore(reason: String, keepInterface: Boolean = false) {",
        )) {
            val body = bodyAfter(service, fn)
            assertTrue("$fn must call TiredVpnNative.cleanup()", body.contains("TiredVpnNative.cleanup()"))
        }
        assertTrue(
            "the reconnect teardown must clean up the core as well",
            bodyAfter(service, "private suspend fun executeReconnectSequence(generation: Int): Boolean {")
                .contains("TiredVpnNative.cleanup()")
        )
    }

    @Test
    fun `the JNI boundary degrades instead of killing the process`() {
        val jni = source("NativeProcessJNI.kt")
        for (entry in listOf("override fun start() {", "override fun stop() {")) {
            assertTrue(
                "$entry must catch LinkageError - UnsatisfiedLinkError is an Error and " +
                    "catch (e: Exception) lets it take the process down",
                bodyAfter(jni, entry).contains("catch (e: LinkageError)")
            )
        }
        assertTrue("the availability flag must be read before any external call", jni.contains("TiredVpnNative.isAvailable"))
        assertTrue(jni.contains("EXIT_NO_NATIVE_LIBRARY"))

        val service = source("TiredVpnService.kt")
        assertTrue(
            "a missing core must not be retried forever",
            service.contains("NativeProcessJNI.EXIT_NO_NATIVE_LIBRARY")
        )
    }

    @Test
    fun `a superseded core is drained before a new one registers its callback`() {
        assertTrue(
            "startClient cancels the old client without waiting for it, so its terminal " +
                "callback would land on the new instance",
            source("NativeProcessJNI.kt").contains("TiredVpnNative.reset()")
        )
        assertTrue(source("TiredVpnNative.kt").contains("fun reset()"))
    }

    // --- 7 the rest ---------------------------------------------------------

    @Test
    fun `a lost background network does not start the recovery machinery`() {
        val service = source("TiredVpnService.kt")
        assertTrue(
            "onLost fires for every validated non-VPN network, including the one we are not using",
            service.contains("NetworkLossPolicy.isRelevant(")
        )
    }

    @Test
    fun `a network change rebuilds the tunnel from what was negotiated`() {
        val service = source("TiredVpnService.kt")
        assertTrue("the handshake result must be remembered", service.contains("activeTunnelConfig = tunConfig"))
        assertTrue(
            "the rebuild must start from the remembered config, not from the fallback",
            service.contains("(activeTunnelConfig ?: TunnelConfig.androidDefault())")
        )
        assertTrue(service.contains(".forNetworkChange("))
        val changed = service.substringAfter("private fun sendNetworkChangedCommand(")
            .substringBefore("private suspend fun sendNetworkChangedWithFd")

        assertFalse("a user-configured resolver must survive a Wi-Fi/LTE switch", changed.contains("\"8.8.8.8\""))
        assertFalse(changed.contains("mtu = 1280"))
        assertFalse(changed.contains("\"10.9.0.1\""))
    }

    @Test
    fun `one tunnel address is used for every fallback`() {
        val service = source("TiredVpnService.kt")
        assertFalse(
            "10.9.0.x is the core's pre-handshake placeholder, never a real tunnel address",
            service.contains("10.9.0.")
        )
        assertTrue(service.contains("""const val DEFAULT_TUN_IP = "10.8.0.2""""))
    }

    // The wake lock's own rule moved to `the wake lock is held for the tunnel,
    // not only for the connect` below, when bounding it turned out to cost the
    // session rather than save battery.

    @Test
    fun `the notification hides addresses on the lock screen`() {
        val service = source("TiredVpnService.kt")
        assertTrue(service.contains("NotificationCompat.VISIBILITY_PRIVATE"))
        assertTrue(service.contains(".setPublicVersion(publicVersion)"))
        // The update agent owns its own requestCode; this one stays 0.
        assertTrue(service.contains("private const val NOTIFICATION_REQUEST_CODE = 0"))
    }

    @Test
    fun `the protect socket is not world readable`() {
        val service = source("TiredVpnService.kt")
        assertFalse(service.contains("setReadable(true, false)"))
        assertFalse(service.contains("setWritable(true, false)"))
    }

    @Test
    fun `a killed process's command line is redacted`() {
        val native = source("NativeProcess.kt")
        val body = native.substringAfter("fun killAllTiredVpnProcesses() {").substringBefore("\n    }")
        assertTrue("argv holds -secret and goes into a log the user shares", body.contains("NativeArgs.redact("))
        assertFalse("the raw command line must not reach the log", body.contains("cmd=\$cmdline"))
        assertFalse(
            "matching on \"tiredvpn\" alone also matches our own package name",
            body.contains("""cmdline.contains("tiredvpn")""")
        )

        val service = source("TiredVpnService.kt")
        assertEquals(
            "a /proc walk that kills nothing in JNI mode belongs on one path, not five",
            1, occurrences(service, "killAllTiredVpnProcesses(")
        )
    }

    @Test
    fun `the tcp probe closes its socket on every path`() {
        val body = bodyAfter(
            source("TiredVpnService.kt"),
            "private suspend fun checkTcpConnectivity(host: String, port: Int): Boolean {"
        )
        assertTrue("a refused connect threw straight past the close()", body.contains("java.net.Socket().use"))
    }

    @Test
    fun `the airplane mode receiver keeps the process alive across its delay`() {
        val receiver = source("AirplaneModeReceiver.kt")
        assertTrue("without goAsync nothing holds the process during delay(3000)", receiver.contains("goAsync()"))
        assertTrue("and it must always be finished", Regex("""finally\s*\{[\s\S]{0,200}?onDone\(\)""").containsMatchIn(receiver))
        assertTrue(
            "the Android 12+ refusal must be told apart from a real failure",
            receiver.contains("ForegroundServiceStartNotAllowedException")
        )
    }

    @Test
    fun `direct boot does not start a service it cannot configure`() {
        val receiver = source("BootReceiver.kt")
        assertFalse(
            "the profile lives in credential-protected storage behind a Keystore key that does not " +
                "exist before unlock, so starting here always looked like a bad configuration",
            receiver.contains("isDirectBoot = true")
        )
        assertTrue(
            "LOCKED_BOOT_COMPLETED must still be handled, just not by starting",
            receiver.contains("ACTION_LOCKED_BOOT_COMPLETED")
        )
    }

    /**
     * A refused start still has to be legible — the original defect was that
     * `restartVpn` swallowed the exception and the watchdog looked healthy in
     * every log while never once restarting the tunnel. It is the *result* that
     * may not carry the bad news, because on a periodic worker the only results
     * that differ from success change the schedule; see `the periodic watchdog
     * never trades its period for a backoff`.
     */
    @Test
    fun `a refused restart is visible in the log`() {
        val worker = source("VpnWatchdogWorker.kt")
        assertTrue(worker.contains("private fun restartVpn(): Boolean"))
        assertTrue(worker.contains("ForegroundServiceStartNotAllowedException"))
        assertTrue(
            "the refusal must reach the log at error level",
            Regex("""if \(!restartVpn\(\)\) \{[\s\S]{0,300}?FileLogger\.e\(""").containsMatchIn(worker)
        )
    }

    // --- 7.12 / 7.13 dead code ----------------------------------------------

    @Test
    fun `the unregistered duplicate service is gone`() {
        assertEquals(
            "TiredVpnServiceJNI was not in the manifest and had already drifted from the live service",
            null, sourceOrNull("TiredVpnServiceJNI.kt")
        )
    }

    @Test
    fun `no unreachable branch hides behind a constant condition`() {
        val service = source("TiredVpnService.kt")
        assertFalse(
            "`if (true) { ... } else { ... }` carried a second, drifting copy of the exit state machine",
            Regex("""if\s*\(true\)""").containsMatchIn(service)
        )
        assertFalse("lastReconnectTime was written and never read", service.contains("lastReconnectTime"))

        val native = source("TiredVpnNative.kt")
        assertFalse("getTunFd had no caller", native.contains("getTunFd"))
        assertFalse("sendCommand had no caller, and the Go side answers it with a TODO", native.contains("sendCommand"))
        assertTrue("isLibraryLoaded is read now, through isAvailable", native.contains("val isAvailable: Boolean"))
    }

    /**
     * The core can hop by itself, and the app must not ask it to.
     *
     * `cmd/tiredvpn` takes `-port-hop`, `-port-hop-start`, `-port-hop-end`,
     * `-port-hop-strategy` and `-port-hop-seed`, and `client.Config` drives
     * `StartPortHopChecker` from them. The client side of the feature is gone —
     * see PortHoppingRemovedTest — so a flag here would turn half of it back
     * on: the core would rotate the port and nothing in the app would know.
     *
     * Asserted as "absent" deliberately. The day a flag is added, this test
     * fails and whoever adds it has to bring back the UI and the config field
     * in the same change, rather than shipping a hop the user cannot see.
     */
    @Test
    fun `the core is not told to hop either`() {
        val sources = allSources()

        // Positive control (rule 2): the scan must cover the two files that
        // build the core's argv, or "no flag anywhere" is a statement about
        // files it never opened.
        assertTrue(
            "positive control: TiredVpnService must still assemble the argv",
            sources.getValue("TiredVpnService.kt").contains("""args.add("-android")""")
        )
        assertTrue(
            "positive control: ServerPoolConfig must still assemble the endpoint flags",
            sources.getValue("ServerPoolConfig.kt").contains("""mutableListOf("-server", endpoint)""")
        )

        val passers = sources.filterValues { it.contains("-port-hop") }.keys
        assertEquals(
            "a port-hopping flag reaches the core from $passers; the client side of this " +
                "feature was removed, so a flag here would turn half of it back on",
            emptySet<String>(),
            passers
        )
    }

    // --- 8 the gap against core 1.10 ----------------------------------------

    @Test
    fun `both channels that report a renegotiated IPv6 pair are consumed`() {
        val service = source("TiredVpnService.kt")

        // The event. Dormant on Android today - it is emitted from
        // doAutoReconnect and the control-socket path sets autoReconnect=false -
        // but it is one of the five events the core can send and was the only
        // one nobody read.
        assertTrue(
            "ipv6_changed must have a branch in the event when()",
            Regex(""""ipv6_changed" ->""").containsMatchIn(service)
        )

        // The channel that actually fires on Android: the response to
        // network_changed carries ip6 / server_ip6 / ipv6_removed.
        assertTrue("the reconnect response must be read for ip6", service.contains("""json.has("ip6")"""))
        assertTrue("and for the explicit teardown flag", service.contains("""json.optBoolean("ipv6_removed", false)"""))

        assertEquals(
            "both channels must go through one decision (two calls plus the declaration)",
            3, occurrences(service, "applyRenegotiatedIpv6(")
        )
        assertEquals(1, occurrences(service, "private fun applyRenegotiatedIpv6("))
        assertTrue(
            "the decision itself belongs to Ipv6Renegotiation, where it is tested",
            bodyAfter(service, "private fun applyRenegotiatedIpv6(").contains("Ipv6Renegotiation.apply(")
        )
    }

    @Test
    fun `adopting a new IPv6 pair also moves the remembered handshake config`() {
        val body = bodyAfter(source("TiredVpnService.kt"), "private fun applyRenegotiatedIpv6(")
        assertTrue("currentVpnIp6 must follow", body.contains("currentVpnIp6 = outcome.ip6"))
        assertTrue(
            "activeTunnelConfig must follow too, or forNetworkChange reads the old pair straight back",
            body.contains("activeTunnelConfig = activeTunnelConfig?.copy(")
        )
        // scheduleInterfaceRebuild sends the network_changed; pinned in
        // `a rebuild does not keep the interface it is meant to replace`.
        assertTrue("and the interface has to be rebuilt", body.contains("scheduleInterfaceRebuild(\"IPv6\")"))
    }

    @Test
    fun `the reconnect response is read only once the state says Connected`() {
        val service = source("TiredVpnService.kt")

        // Matched on tokens rather than on an exact 40-space indent: the rule
        // is about the order of two statements, and a reformat that moves them
        // both is not a regression. The old literal encoded the indentation,
        // so `./gradlew ktlintFormat` would have failed this test while the
        // property it guards still held.
        val connectedAssignment = Regex(
            """_state\.value\s*=\s*VpnState\.Connected\(\s*strategy\s*=\s*connectedStrategy"""
        ).find(service)?.range?.first ?: -1
        val applyCall = service.indexOf("source = \"network_changed response\"")

        assertTrue(
            "landmark not found: the Connected assignment fed by connectedStrategy",
            connectedAssignment >= 0
        )
        assertTrue("landmark not found: the network_changed response apply", applyCall >= 0)
        assertTrue(
            "the rebuild path refuses to run outside Connected, so reading the pair before " +
                "the state is set drops the change silently",
            connectedAssignment < applyCall
        )
    }

    @Test
    fun `a network change names the transport transition`() {
        val service = source("TiredVpnService.kt")
        assertTrue(
            "the monitor already had both transport names and threw the pair away",
            service.contains("NetworkTransition.reason(lastNetworkType, currentNetworkType)")
        )
        assertTrue(service.contains("sendNetworkChangedCommand(isCritical = true, reason = reason, target = currentNetwork)"))
        assertTrue(service.contains("sendNetworkChangedCommand(isCritical = true, reason = reason, target = networksUp.inUse)"))
        // ControlSocketProtocol.command leaves a null field out; the
        // ControlSocketProtocolTest pins that half.
        assertTrue(
            "the reason has to reach the wire, and an unnamed transition must be omitted, not sent blank",
            bodyAfter(service, "private suspend fun sendNetworkChangedWithFd(fd: Int, reason: String = \"\") {")
                .contains(""""reason" to reason.ifEmpty { null }""")
        )
    }

    @Test
    fun `the endpoint selection policy comes from the profile and is clamped`() {
        val pool = source("ServerPoolConfig.kt")
        assertFalse("the hardcoded policy is gone", pool.contains("private const val POLICY ="))
        assertTrue(pool.contains("fun policyFor(active: VpnConfig): String"))
        assertTrue(
            "the generated file must use the clamped value",
            pool.contains("""sb.append("policy = ").append(quote(policyFor(active)))""")
        )
        assertTrue(source("VpnConfig.kt").contains("val serverSelectionPolicy: String"))
    }

    // --- 6 server storage ----------------------------------------------------

    @Test
    fun `server storage serializes its writes and can update one latency`() {
        val repo = source("ServerRepository.kt")
        assertTrue("read-modify-write on SharedPreferences needs a monitor", repo.contains("synchronized(lock)"))
        assertTrue(
            "the ping wave must stop rewriting the whole list for one number",
            repo.contains("fun updateLatency(context: Context, id: String, latencyMs: Long): Boolean")
        )
        assertTrue(
            "the decision must go through LatencyUpdate, which is where the " +
                "deleted-server rule is actually tested",
            repo.substringAfter("fun updateLatency(").substringBefore("fun deleteServer(")
                .contains("LatencyUpdate.apply(")
        )
    }

    @Test
    fun `a silent fallback to plaintext is no longer silent`() {
        val repo = source("ServerRepository.kt")
        assertTrue("the degradation must be observable by the UI", repo.contains("var isStorageDegraded: Boolean"))
        assertTrue(repo.contains("var storageDegradationReason: String?"))
        assertTrue(
            "androidx.security is alpha and fails with Errors, not only Exceptions",
            repo.substringAfter("private fun encryptedPrefsOrNull(").substringBefore("private fun plainPrefs(")
                .contains("catch (e: Throwable)")
        )
        assertTrue(
            "the built instance has to be cached - getActiveServer built it three times per call",
            repo.contains("cachedEncrypted")
        )
    }

    @Test
    fun `a damaged list is neither reported as empty nor destroyed`() {
        val repo = source("ServerRepository.kt")
        assertTrue(repo.contains("ServerStoreIntegrity.classify("))
        assertTrue(
            "one bad entry must cost one entry, not the rest of the list",
            repo.contains("skipped++")
        )
        assertFalse("printStackTrace is not diagnostics", repo.contains("printStackTrace()"))
    }

    /**
     * The fold is a decision plus an act, and the act has rules of its own that
     * [StoreReconciliationTest] and [ServerStoreMigrationTest] can only cover if
     * the repository still routes through them.
     */
    @Test
    fun `the plaintext fold goes through the planner and confirms before it destroys`() {
        val repo = source("ServerRepository.kt")
        val fold = bodyAfter(repo, "internal fun migratePlaintextToEncryptedLocked(")

        assertTrue("the decision belongs to StoreReconciliation", fold.contains("StoreReconciliation.plan("))
        assertFalse(
            "putString(KEY_ACTIVE_SERVER_ID, <nullable>) removes the key; that is how the " +
                "active server disappeared during the migration",
            fold.contains("putString(KEY_ACTIVE_SERVER_ID, plain.getString(")
        )
        assertTrue(
            "the write has to be visible to the read-back, so commit and not apply",
            fold.contains("editor.commit()")
        )
        assertTrue(
            "the source may only be cleared once the copy is confirmed present",
            Regex("""StoreReconciliation\.containsAll\([\s\S]{0,400}?plain\.edit\(\)\.clear\(\)""").containsMatchIn(fold)
        )
    }

    /**
     * The reconcile used to hang off the two read paths only, so a write that
     * happened to be the first call in a healed window read the encrypted store
     * while the plaintext copy still held records, and wrote back a list they
     * were missing from.
     */
    @Test
    fun `every public entry point reconciles the two stores first`() {
        val repo = source("ServerRepository.kt")
        val entryPoints = listOf(
            "fun getServers(context: Context): List<VpnConfig> = synchronized(lock) {",
            "fun getActiveServer(context: Context): VpnConfig? = synchronized(lock) {",
            "fun saveServer(context: Context, config: VpnConfig): Boolean = synchronized(lock) {",
            "fun deleteServer(context: Context, id: String): Boolean = synchronized(lock) {",
            "fun updateLatency(context: Context, id: String, latencyMs: Long): Boolean = synchronized(lock) {",
            "fun setActiveServerId(context: Context, id: String): Boolean = synchronized(lock) {",
        )
        for (header in entryPoints) {
            assertTrue(
                "unreconciled entry point: ${header.substringBefore('(')}",
                bodyAfter(repo, header).contains("reconcileStoresLocked(context)")
            )
        }
    }

    // --- 7 the wake lock and the clock the health check runs on --------------

    /**
     * Letting the CPU sleep with the tunnel up does not save battery, it ends
     * the session: the keepalive frames are generated on this side by a 10s
     * ticker that does not run while the process is suspended, and the server's
     * read deadline is 30s. Every sleep longer than that came back to a full
     * reconnect with a fresh strategy scan.
     */
    @Test
    fun `the wake lock is held for the tunnel, not only for the connect`() {
        val service = source("TiredVpnService.kt")

        assertTrue(
            "a timeout on the acquire is a promise that the tunnel outlives the lock",
            bodyAfter(service, "private fun acquireWakeLock() {").contains("it.acquire()")
        )
        assertFalse(service.contains("CONNECT_WAKELOCK_TIMEOUT_MS"))

        val releaseSites = service.lines().withIndex()
            .filter { (_, line) -> line.contains("releaseWakeLock()") && !line.contains("private fun") }
            .map { (i, _) -> i }
        assertEquals("exactly two releases: the failed connect and the teardown", 2, releaseSites.size)

        // Both of them must sit in the two functions that end a tunnel, and
        // neither may sit in a connect that succeeded.
        for (name in listOf("private fun cleanupFailedConnection(generation: Int) {", "private fun disconnect(intent: StopIntent) {")) {
            assertTrue(
                "no releaseWakeLock in $name",
                bodyAfter(service, name).contains("releaseWakeLock()")
            )
        }
        // Matched on the name alone: the rule is about what these two functions
        // do, and it must not lapse quietly the next time one of them takes
        // another parameter. bodyAfter still fails loudly if either is gone.
        for (name in listOf("private suspend fun connectTunMode(",
            "private suspend fun connectProxyMode(")) {
            assertFalse(
                "$name must not hand the CPU back while its tunnel is up",
                bodyAfter(service, name).contains("releaseWakeLock()")
            )
        }
    }

    @Test
    fun `the silence the health check measures is measured on a clock that stops with the device`() {
        val service = source("TiredVpnService.kt")

        val writes = Regex("""lastKeepaliveTime\s*=\s*([A-Za-z.]+)\(""").findAll(service)
            .map { it.groupValues[1] }.toList()
        assertTrue("no assignments found - the scan is broken", writes.isNotEmpty())
        for (clock in writes) {
            assertEquals(
                "System.currentTimeMillis advances through suspend and the core does not; " +
                    "every wake then looked like a dead tunnel",
                "SystemClock.uptimeMillis", clock
            )
        }
        assertTrue(
            "and the reader has to agree with the writers",
            bodyAfter(service, "fun checkTunnelHealth(): Boolean {")
                .contains("SystemClock.uptimeMillis() - lastKeepaliveTime")
        )
    }

    // --- 8 the watchdog is the only thing that brings the tunnel back --------

    /**
     * WorkSpec.calculateNextRunTime checks isBackedOff() before isPeriodic(),
     * so Result.retry() on a periodic worker replaces the period with the
     * backoff policy — exponential from 30s up to a five-hour cap, reset only
     * on success. Result.failure() is worse: it is terminal, and the periodic
     * work is never rescheduled at all.
     */
    @Test
    fun `the periodic watchdog never trades its period for a backoff`() {
        val watchdog = callSites("VpnWatchdogWorker.kt")
        assertTrue("scanner cannot see the worker", watchdog.contains("override fun doWork(): Result"))
        assertFalse(
            "Result.retry() on PeriodicWorkRequest means 30s doubling to 5 hours, not 'next period'",
            watchdog.contains("Result.retry()")
        )
        assertFalse(
            "Result.failure() on PeriodicWorkRequest is terminal - one exception and the " +
                "watchdog never runs again",
            watchdog.contains("Result.failure()")
        )
        assertTrue(
            "a refused start still has to be readable in the log",
            watchdog.contains("if (!restartVpn())")
        )
    }

    // --- 9 the protect socket ------------------------------------------------

    /**
     * One fixed path, several generations. The superseded job's `finally` ran
     * after the new server had bound, deleted `protect.sock` by name, and the
     * core's InitAndroidProtector then got ENOENT — every socket it opened
     * afterwards went unprotected, straight back into our own tunnel.
     *
     * "Does the file exist" is the wrong question — it does exist, it is just
     * not ours by then. The name is claimed before the unlink in
     * startProtectServer, so a predecessor woken by that same call cannot pass
     * the check in its own teardown.
     */
    @Test
    fun `the protect socket is unlinked by its owner and nobody else`() {
        val service = source("TiredVpnService.kt")
        val body = bodyAfter(service, "private fun startProtectServer(socketPath: String) {")
        assertTrue("scanner cannot see the protect server", body.contains("LocalSocketAddress.Namespace.FILESYSTEM"))

        val head = body.substringBefore("protectServerJob = scope.launch")
        assertTrue("the successor must claim the name before it unlinks it", head.contains("protectGeneration.begin()"))
        assertTrue(
            "and the claim has to come first, or the predecessor still looks current",
            head.indexOf("protectGeneration.begin()") in 0 until head.indexOf("File(socketPath).delete()")
        )

        val finallyBlock = body.substringAfterLast("} finally {")
        assertTrue("the teardown still unlinks when it is entitled to", finallyBlock.contains("File(socketPath).delete()"))
        assertTrue(
            "but only behind an ownership check, not an existence check",
            Regex("""protectGeneration\.isCurrent\(generation\)[\s\S]{0,120}?File\(socketPath\)\.delete\(\)""")
                .containsMatchIn(finallyBlock)
        )
        assertFalse(
            "File.exists() answers the wrong question here",
            finallyBlock.contains("File(socketPath).exists()")
        )
    }

    /**
     * The generation used to be checked on entry and once more before the TUN
     * descriptor. Everything between — the connect job, the monitors, the
     * control channel, the core itself, `control.sock` — was torn out from
     * under whatever had started meanwhile, and step 3 alone parks here for up
     * to five seconds.
     */
    @Test
    fun `every destructive step of a reconnect is gated on its generation`() {
        val service = source("TiredVpnService.kt")
        val body = bodyAfter(service, "private suspend fun executeReconnectSequence(generation: Int): Boolean {")
        assertTrue("scanner cannot see the sequence", body.contains("NonCancellable"))

        // 3b and 4 moved inside the ownership block: the JNI bridge and
        // control.sock are process-wide, so they belong to whoever owns the
        // core rather than to whoever passed a check a moment ago.
        val steps = listOf("step 0", "step 1", "step 2", "step 3", "step 5")
        for (step in steps) {
            assertTrue(
                "$step is not gated",
                body.contains("""if (!stillOurs(generation, "$step")) return@withContext""")
            )
        }
        assertEquals(
            "every gate must belong to a named step, and every step must have one",
            steps.size, occurrences(body, "if (!stillOurs(")
        )

        // The two long-lived objects are taken once and acted on by identity:
        // re-reading the fields after the wait can hand back a newer core.
        assertTrue(body.contains("val ownedProcess = tiredvpnProcess"))
        assertTrue(body.contains("val ownedChannel = controlChannel"))
        assertTrue("the core stopped must be the one we came in with", body.contains("ownedProcess?.stopAndWait()"))
        assertFalse(
            "stopping whatever the field holds is the bug, not the fix",
            body.contains("tiredvpnProcess?.stopAndWait()")
        )
        assertTrue(
            "and the field is only cleared when it still holds that core",
            body.contains("if (tiredvpnProcess === ownedProcess) tiredvpnProcess = null")
        )
        val owned = body.substringAfter("withOwnedCore(generation,").substringBefore("if (!stoppedTheCore)")
        for (global in listOf("TiredVpnNative.cleanup()", "control.sock")) {
            assertTrue("$global must sit inside the ownership block", owned.contains(global))
        }
        assertTrue(
            "and a teardown that does not own the core must stop there",
            body.contains("if (!stoppedTheCore) return@withContext")
        )
        assertFalse(
            "closeControlChannel() acts on the field, which by then may be a newer channel",
            body.contains("closeControlChannel()")
        )
    }

    /**
     * A reconnect decides to connect, then waits seconds for connectivity and a
     * backoff — inside its caller's NonCancellable block, so cancelling it does
     * nothing and the waits run to completion. A connect the user started
     * meanwhile would be cancelled and replaced by the sequence's stale config:
     * the user picks a different server, taps, and lands back on the old one.
     *
     * The guarantee is the atomic claim, not the re-checks; the re-checks only
     * stop the sequence earlier and keep the log readable.
     */
    @Test
    fun `work that waited before connecting claims the generation instead of taking it`() {
        val service = source("TiredVpnService.kt")

        assertTrue(
            "connect must be able to decline",
            service.contains("private fun connect(config: VpnConfig, supersedes: Int? = null): Boolean")
        )
        assertTrue(
            "and the claim must be a compare-and-set, not a check followed by a bump",
            bodyAfter(service, "private fun connect(config: VpnConfig, supersedes: Int? = null): Boolean {")
                .contains("connectGeneration.beginIfCurrent(supersedes)")
        )

        val sequence = bodyAfter(service, "private suspend fun executeReconnectSequence(generation: Int): Boolean {")
        assertTrue(
            "the reconnect sequence must claim, not assume",
            sequence.contains("connect(config, supersedes = generation)")
        )
        for (wait in listOf("delay(waitMs)", "delay(backoffMs)")) {
            assertTrue(
                "no generation re-check after $wait",
                Regex("""${Regex.escape(wait)}[\s\S]{0,400}?connectGeneration\.isCurrent\(generation\)""")
                    .containsMatchIn(sequence)
            )
        }

        val scheduled = bodyAfter(service, "private fun scheduleAutoReconnect(config: VpnConfig) {")
        assertTrue(
            "the backoff path connects inside NonCancellable too and needs the same claim",
            scheduled.contains("connect(config, supersedes = scheduledFrom)")
        )
        assertTrue(
            "the generation it claims against must be read before the coroutine is launched, " +
                "not inside it - read after the wait it names whatever superseded us",
            scheduled.indexOf("val scheduledFrom = connectGeneration.current") in
                0 until scheduled.indexOf("pendingReconnectJob = scope.launch")
        )
    }

    /**
     * Same shape as the reconnect sequence: this runs from the catch blocks of
     * a connect coroutine that has already been cancelled, so a fresh connect
     * can be building its core, channel and interface while these lines run.
     * One check at the top is a window, not a guard.
     */
    @Test
    fun `cleaning up a failed connect is gated at every step, not only on entry`() {
        val service = source("TiredVpnService.kt")
        val body = bodyAfter(service, "private fun cleanupFailedConnection(generation: Int) {")
        assertTrue("scanner cannot see the cleanup", body.contains("tunHandles.releaseAllExcept(vpnInterface)"))

        // What the attempt made for itself is gated on the generation.
        for (step in listOf("cleanupFailedConnection", "TUN ledger", "endpoint pool", "wake lock")) {
            assertTrue("$step is not gated", body.contains("""if (!stillOurs(generation, "$step")) return"""))
        }

        // What the process shares is taken, not checked: the core, the JNI
        // bridge, the protect server and control.sock all live in one
        // ownership block.
        val owned = body.substringAfter("withOwnedCore(generation,").substringBefore("// Close the channel")
        for (global in listOf("ownedProcess?.stop()", "TiredVpnNative.cleanup()", "stopProtectServer()", "control.sock")) {
            assertTrue("$global must sit inside the ownership block", owned.contains(global))
        }
        assertTrue(body.contains("if (tiredvpnProcess === ownedProcess) tiredvpnProcess = null"))
        assertFalse(
            "closeControlChannel() acts on the field, which may hold a newer channel",
            body.contains("closeControlChannel()")
        )
        assertFalse(
            "unlinking protect.sock belongs to the generation that owns the name",
            body.contains("protect.sock")
        )
    }

    // --- the VPN interface outlives a reconnect --------------------------------

    /**
     * Measured on an emulator, 20 Wi-Fi/mobile switches with four pings per
     * 200 ms from the shell uid: 9 echo requests left over wlan0/eth0 instead
     * of the tunnel, each at a moment the VPN network was moved to a new tun.
     * The platform repoints the per-uid rules before it adds the new routes,
     * so every interface replacement is a window. These rules keep the
     * interface across everything that is not a stop.
     */
    @Test
    fun `a network switch hands the core the interface it already has`() {
        val service = callSites("TiredVpnService.kt")
        val body = bodyAfter(service, "private fun sendNetworkChangedCommand(")
        val keep = Regex("""if \(currentVpnFd != null && !interfaceAddressesStale && isVpnInterfaceValid\(currentVpnFd\)\) \{[\s\S]*?sendNetworkChangedWithFd\(currentVpnFd\.fd, reason\)\s*return@withLock""").find(body)
        assertTrue("a valid interface must be sent again, not replaced", keep != null)
        assertTrue("and that check comes before any new interface is built", keep!!.range.first < body.indexOf("establishVpn("))
    }

    @Test
    fun `a reconnect reuses the interface when the tunnel comes back the same`() {
        val service = callSites("TiredVpnService.kt")
        val connect = bodyAfter(service, "private suspend fun connectTunMode(config: VpnConfig, generation: Int, deadline: ConnectDeadline) {")
        val reuse = connect.indexOf("reusableInterface(config, tunConfig)")
        val build = connect.indexOf("establishVpn(config, tunConfig)")
        assertTrue("connect must ask for a reusable interface", reuse >= 0)
        assertTrue("before it builds one", reuse < build)
        assertTrue("a built interface records what it was built for", connect.contains("interfaceBuiltFor = config to tunConfig"))
        val adopt = connect.indexOf("adoptVpnInterface(vpnFd, step = \"\")")
        assertTrue("whichever it is becomes current, closing the stale ones", adopt > build)
        val helper = bodyAfter(service, "private fun reusableInterface(config: VpnConfig, tunConfig: TunnelConfig): ParcelFileDescriptor? {")
        assertTrue("same profile and same tunnel only", helper.contains("interfaceBuiltFor != (config to tunConfig)"))
        assertTrue("and only while it is still open", helper.contains("isVpnInterfaceValid("))
    }

    @Test
    fun `only a stop closes the current interface`() {
        val service = callSites("TiredVpnService.kt")
        for (header in listOf(
            "private fun cleanupFailedConnection(generation: Int) {",
            "private suspend fun executeReconnectSequence(generation: Int): Boolean {",
        )) {
            val body = bodyAfter(service, header)
            assertTrue("$header must keep the current interface", body.contains("tunHandles.releaseAllExcept(vpnInterface)"))
            assertFalse("$header must not close it", body.contains("tunHandles.releaseAll()"))
            assertFalse("$header must not drop it", body.contains("vpnInterface = null"))
        }
        val disconnect = bodyAfter(service, "private fun disconnect(intent: StopIntent) {")
        assertTrue("disconnect still closes everything", disconnect.contains("vpnInterface = null") && disconnect.contains("tunHandles.releaseAll()"))
        val reset = bodyAfter(service, "private fun forceResetCore(reason: String, keepInterface: Boolean = false) {")
        assertTrue("so does the clean slate", reset.contains("vpnInterface = null") && reset.contains("forceCloseTunFds()"))
    }

    /**
     * There is one core in the process. `NativeProcessJNI.stop()` ends in
     * `stopClient()` on a Go package-level variable, so stopping "the object
     * this attempt made" stops whatever core is running — including one a
     * newer attempt started a moment ago. A generation check before the call
     * does not help: check and call are still two steps over shared state.
     *
     * So every path that touches the process-wide core does it inside an
     * ownership block, and every path that creates one waits for the handover
     * first.
     */
    @Test
    fun `the one core in the process is stopped by its owner, never by a checker`() {
        val service = source("TiredVpnService.kt")

        // No path may reach the core outside an ownership block.
        val guarded = listOf(
            "private fun cleanupFailedConnection(generation: Int) {" to "withOwnedCore(generation,",
            "private suspend fun executeReconnectSequence(generation: Int): Boolean {" to "withOwnedCore(generation,",
            "private fun forceResetCore(reason: String, keepInterface: Boolean = false) {" to "withCoreReset {",
            "private fun disconnect(intent: StopIntent) {" to "withCoreReset {",
        )
        for ((header, expected) in guarded) {
            val body = bodyAfter(service, header)
            assertTrue("${header.substringBefore('(')} stops the core outside an ownership block", body.contains(expected))
        }

        // And the JNI stop/cleanup pair may not appear anywhere else.
        for (call in listOf("TiredVpnNative.cleanup()", "stopAndWait()")) {
            val loose = service.lines().count { it.contains(call) }
            assertTrue("$call appears $loose times; every one must sit inside an ownership block", loose <= 4)
        }

        // Both connect paths take ownership before creating anything global.
        // Matched on the name, not the full signature - see the wake-lock rule.
        for (header in listOf(
            "private suspend fun connectTunMode(",
            "private suspend fun connectProxyMode(",
        )) {
            val body = bodyAfter(service, header)
            val handover = body.indexOf("awaitCoreHandover(generation)")
            assertTrue("${header.substringBefore('(')} starts the core without waiting for the handover", handover >= 0)
            val starts = listOf("startProtectServer(", "startTiredVpnProcess(", "startTiredVpnProxyProcess(")
                .map { body.indexOf(it) }.filter { it >= 0 }
            assertTrue("nothing global is started here - the scan is broken", starts.isNotEmpty())
            for (start in starts) {
                assertTrue("something global is created before the handover", handover < start)
            }
        }
    }

    /** The deadlock argument, stated where it can be checked. */
    @Test
    fun `the ownership lock is never held across a blocking call`() {
        val guards = source("ReconnectGuards.kt")
        val owned = guards.substringAfter("internal class CoreOwnership")
        for (forbidden in listOf("TiredVpnNative", "stopAndWait", "Thread.sleep", "File(")) {
            assertFalse(
                "CoreOwnership must hold nothing but field assignments inside its lock, found $forbidden",
                owned.contains(forbidden)
            )
        }
        assertTrue(
            "the only wait must be bounded",
            owned.contains("fun awaitHandover(timeoutMs: Long): Boolean") && owned.contains("awaitNanos(remaining)")
        )
    }

    /**
     * "Authoritative" is about generations, not about other teardowns.
     *
     * Once somebody has called `takeForTeardown`, `owner` is NOBODY because
     * *they* took it — and a forced reset that reads that emptiness as "free"
     * runs the global `stop()` and `cleanup()` alongside the teardown already
     * doing exactly that. [CoreOwnership.takeForReset] answers null for it, and
     * null has to mean stop, not "default to NOBODY and carry on".
     */
    @Test
    fun `a reset stands aside when another teardown owns the core`() {
        val body = bodyAfter(source("TiredVpnService.kt"), "private inline fun withCoreReset(teardown: () -> Unit) {")

        assertTrue("scanner cannot see the helper", body.contains("coreOwnership.takeForReset()"))
        assertFalse(
            "an elvis here turns 'somebody else owns it' back into 'nobody owns it'",
            Regex("""takeForReset\(\)\s*\?:""").containsMatchIn(body)
        )
        val bail = body.indexOf("return")
        val run = body.indexOf("teardown()")
        assertTrue("there is no early return at all", bail >= 0)
        assertTrue("the null case must stop before the teardown runs", bail < run)
        assertTrue("and the null case is what it checks", body.contains("if (taken == null)"))
    }

    /**
     * What happens when the wait expires, which is the part that was wrong.
     *
     * A timeout does not cancel the wedged teardown, it only stops waiting for
     * it — so starting a core anyway hands the same one to two owners, and the
     * old teardown comes back to run `cleanup()`, `stopProtectServer()` and the
     * `control.sock` unlink over the new attempt's resources. `stopClient()`
     * has a five-second ceiling of its own, so a teardown still inside it after
     * seven is a native thread the JVM cannot reclaim: the same fault
     * [armConnectWatchdog] already answers by ending the process.
     */
    @Test
    fun `a handover that times out ends the process instead of starting a second core`() {
        val body = bodyAfter(source("TiredVpnService.kt"), "private fun awaitCoreHandover(generation: Int) {")
        val onTimeout = body.substringAfter("if (!coreOwnership.awaitHandover(coreHandoverTimeoutMs)) {")
            .substringBefore("coreOwnership.claim(generation)")

        assertTrue("the process must end", onTimeout.contains("android.os.Process.killProcess(android.os.Process.myPid())"))
        assertTrue("the user must be told", onTimeout.contains("VpnState.Error("))
        assertFalse(
            "claiming ownership on the way out is starting anyway by another name",
            onTimeout.contains("coreOwnership.claim(")
        )
        assertTrue(
            "the claim must be reachable only when the handover succeeded",
            body.indexOf("coreOwnership.claim(generation)") > body.indexOf("killProcess")
        )
    }

    @Test
    fun `stopping the protect server wakes the accept before closing it`() {
        val body = bodyAfter(source("TiredVpnService.kt"), "private fun stopProtectServer() {")
        assertTrue(
            "close() does not wake a thread already blocked in accept(); shutdown() does",
            body.contains("Os.shutdown(")
        )
        assertTrue(
            "shutdown has to come first or it is shutting down a closed descriptor",
            body.indexOf("Os.shutdown(") in 0 until body.indexOf("socket?.close()")
        )
    }

    /**
     * Every other `start*` in the service cancels its predecessor first;
     * `startStatusMonitoring` relied on its callers having done it. Two event
     * listeners over one channel means `connection_dead` and `ipv6_changed`
     * handled twice.
     */
    @Test
    fun `every monitor cancels its predecessor rather than trusting its caller`() {
        val service = source("TiredVpnService.kt")
        val starters = mapOf(
            "private fun startStatusMonitoring() {" to "statusMonitorJob?.cancel()",
            "private fun startHealthCheck() {" to "stopHealthCheck()",
            "private fun startProcessWatchdog() {" to "processWatchdogJob?.cancel()",
            "private fun startProtectServer(socketPath: String) {" to "stopProtectServer()",
        )
        for ((header, cancel) in starters) {
            assertTrue(
                "${header.substringBefore('(')} must start by cancelling the previous one",
                bodyAfter(service, header).substringBefore("scope.launch").contains(cancel)
            )
        }
    }

    // --- the kill switch holds the interface until Disconnect ------------------

    /**
     * The toggle used to set Builder.setBlocking(true): the descriptor's
     * blocking mode, no traffic blocked. What it means now is that the paths
     * which still let go of the interface while the process lives do not.
     */
    @Test
    fun `the kill switch is not setBlocking any more`() {
        val service = source("TiredVpnService.kt")
        assertFalse("setBlocking is gone", service.contains("setBlocking("))
        assertFalse("and its helper with it", service.contains("applyKillSwitch"))
        assertTrue(
            "the service reads the toggle's key",
            service.contains("getSharedPreferences(\"tiredvpn_settings\", MODE_PRIVATE).getBoolean(KillSwitch.PREF, false)"),
        )
        val settings = source("SettingsActivity.kt")
        assertTrue("the toggle writes that key", settings.contains(".putBoolean(KillSwitch.PREF, isChecked)"))
    }

    @Test
    fun `with the kill switch on the retry loop does not give up`() {
        val service = source("TiredVpnService.kt")
        val body = bodyAfter(service, "private fun scheduleAutoReconnect(config: VpnConfig) {")
        assertTrue("the toggle is read for the decision", body.contains("val holding = killSwitchOn()"))
        val giveUp = body.indexOf("if (KillSwitch.givesUp(reconnectAttempts, holding)) {")
        assertTrue("giving up goes through the kill switch", giveUp >= 0)
        assertTrue("and it is the branch that tears down", giveUp < body.indexOf("disconnect(StopIntent.TECHNICAL)"))
        assertEquals("nothing else asks the bare ceiling", 0, occurrences(service, "ReconnectBackoff.exhausted("))
    }

    @Test
    fun `a Connect keeps the interface only when the kill switch is on`() {
        val service = source("TiredVpnService.kt")
        assertTrue(
            "the clean slate on Connect is told the toggle",
            service.contains("forceResetCore(\"connect\", keepInterface = killSwitchOn())"),
        )
        for (other in listOf("forceResetCore(\"sticky restart\")", "forceResetCore(\"user force reset\")")) {
            assertTrue("$other still drops everything", service.contains(other))
        }
        val reset = bodyAfter(service, "private fun forceResetCore(reason: String, keepInterface: Boolean = false) {")
        assertTrue(
            "the interface is dropped only when not kept",
            Regex("""if \(!keepInterface\) \{\s*vpnInterface = null\s*interfaceBuiltFor = null\s*\}""").containsMatchIn(reset),
        )
        assertEquals("and nowhere else in the reset", 1, occurrences(reset, "vpnInterface = null"))
        assertTrue("the sweep spares the current one", reset.contains("forceCloseTunFds()"))
        assertTrue(bodyAfter(service, "private fun forceCloseTunFds() {").contains("tunHandles.releaseAllExcept(vpnInterface)"))
    }

    @Test
    fun `a failed attempt under the kill switch reads as reconnecting`() {
        val service = source("TiredVpnService.kt")
        val connect = stopBody("connect")
        for (header in listOf(
            "catch (e: TimeoutCancellationException) {",
            "catch (e: ConnectDeadlineExceeded) {",
            "catch (e: Exception) {",
        )) {
            val start = connect.indexOf(header)
            val next = connect.indexOf("} catch", start + header.length).let { if (it < 0) connect.length else it }
            val block = connect.substring(start, next)
            assertTrue("$header reports through the kill switch", block.contains("reportFailedAttempt("))
            assertFalse("$header publishes no bare Error", block.contains("VpnState.Error("))
        }
        val report = bodyAfter(service, "private fun reportFailedAttempt(message: String) {")
        assertTrue(
            "the state comes from the policy, with the interface the attempt left",
            report.contains("KillSwitch.stateAfterFailedAttempt(message, holding = killSwitchOn(), interfaceHeld = vpnInterface != null)"),
        )
        assertTrue("and is published", report.contains("_state.value = state"))
    }

    /**
     * The settings row for the system's "Block connections without VPN" shows
     * what the service last read, because only the service can ask. A start
     * that skips the reading, or a row that swaps the two flags, tells the
     * user the wrong thing about the one protection that survives process
     * death.
     */
    @Test
    fun `the lockdown row shows what every service start read`() {
        val service = source("TiredVpnService.kt")
        val start = bodyAfter(service, "override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {")
        val read = start.indexOf("recordSystemVpnMode()")
        assertTrue("every start reads the system setting", read >= 0)
        assertTrue("including the sticky restart", read < start.indexOf("if (intent == null) return handleStickyRestart()"))
        val record = bodyAfter(service, "private fun recordSystemVpnMode() {")
        assertTrue(
            "each flag goes into its own slot",
            record.contains("alwaysOn = isAlwaysOn, lockdown = isLockdownEnabled,"),
        )

        val settings = source("SettingsActivity.kt")
        val load = bodyAfter(settings, "private fun loadSettings() {")
        assertTrue("the row is filled on every load", load.contains("binding.blockWithoutVpnStatus.text = blockWithoutVpnStatus(prefs)"))
        val status = bodyAfter(settings, "private fun blockWithoutVpnStatus(prefs: android.content.SharedPreferences): String {")
        assertTrue("from the service's last reading", status.contains("SystemVpnMode.last(prefs) ?: return getString(R.string.block_without_vpn_unknown)"))
        assertTrue(
            "always-on first, lockdown second, as the string reads them",
            status.contains("getString(R.string.block_without_vpn_status, onOff(reading.alwaysOn), onOff(reading.lockdown))"),
        )
    }

    // --- 10 comments that describe the core ----------------------------------

    /**
     * cleanupNative is DeleteGlobalRef plus two method-id assignments
     * (cmd/tiredvpn/jni_android.go, jni_cleanup). Four comments claimed it
     * killed goroutines and closed the dup'd TUN descriptor; a reader who
     * believes that stops looking for the descriptor that is still open.
     */
    @Test
    fun `no comment claims the native cleanup kills goroutines`() {
        val service = rawSource("TiredVpnService.kt")
        val claims = service.lines().filter { line ->
            val text = line.trim()
            text.startsWith("//") &&
                (text.contains("orphan goroutine", ignoreCase = true) ||
                    text.contains("Kill orphan", ignoreCase = true) ||
                    text.contains("goroutines killed", ignoreCase = true))
        }
        assertEquals(
            "cleanupNative cancels nothing and waits for nothing: $claims",
            emptyList<String>(), claims
        )
    }

    // --- 11 the ping wave ----------------------------------------------------

    @Test
    fun `the ping wave writes through the primitive written for it`() {
        val list = source("ServerListActivity.kt")
        val body = bodyAfter(list, "private fun pingServers(servers: List<VpnConfig>) {")
        assertTrue("scanner cannot see the wave", body.contains("latencyProbe(server)"))
        assertTrue(
            "getServer + saveServer is two acquisitions of the repository lock, " +
                "and the delete that updateLatency exists to survive fits between them",
            body.contains("ServerRepository.updateLatency(")
        )
        assertFalse("no read-then-write pair here", body.contains("ServerRepository.saveServer("))
    }

    // --- 12 what FileProvider is allowed to hand out -------------------------

    @Test
    fun `everything shared through FileProvider is written where the grant reaches`() {
        for (name in listOf("SettingsActivity.kt", "LogViewerActivity.kt")) {
            val text = source(name)
            assertTrue("$name no longer shares anything", text.contains("FileProvider.getUriForFile("))
            assertTrue(
                "$name must build its shared file through SharedFiles, which is the only " +
                    "place that knows what file_paths.xml grants",
                text.contains("SharedFiles.file(")
            )
            assertFalse(
                "$name: the root of cacheDir is outside both declared roots and " +
                    "getUriForFile answers that with IllegalArgumentException",
                Regex("""File\(\s*cacheDir\s*,""").containsMatchIn(text)
            )
        }
    }

    /**
     * No user-facing text is written in a language the app does not otherwise
     * speak.
     *
     * The whole update flow — the download notification, its channel, the
     * "update available" notification and the dialog behind it — was Russian
     * string literals in a codebase whose only `values/strings.xml` is English.
     * Nothing about that was deliberate: there is no `values-ru`, so those
     * users saw Russian in exactly eleven places and English everywhere else.
     *
     * Stated as "no Cyrillic in a string literal" rather than as a list of the
     * eleven, because a list only guards the eleven. Comments are stripped
     * first: prose about the code is not UI, and there is Russian in a comment
     * or two that has every right to be there.
     */
    @Test
    fun `no user-facing string is written in Cyrillic`() {
        val cyrillic = Regex("""[Ѐ-ӿ]""")
        val offenders = mutableListOf<String>()

        for (file in sourceRoot().walkTopDown()) {
            if (!file.isFile || file.extension != "kt") continue
            for ((n, line) in stripComments(file.readText()).lines().withIndex()) {
                if (cyrillic.containsMatchIn(line)) offenders += "${file.name}:${n + 1}: ${line.trim()}"
            }
        }

        assertEquals(
            "user-facing text belongs in strings.xml, in the language the rest of the app is in",
            emptyList<String>(), offenders
        )
    }

    /** The resources the update flow now depends on exist and are wired up. */
    @Test
    fun `the update notifications take their text from resources`() {
        val keys = listOf(
            "update_download_title", "update_download_channel", "update_download_channel_desc",
            "update_available_title", "update_available_text", "update_available_message",
            "update_available_channel", "update_available_channel_desc",
            "update_action_install", "update_action_later", "update_action_exit",
            "update_download_failed",
        )
        val users = source("UpdateWorker.kt") + source("MainActivity.kt")
        val strings = File(sourceRoot().parentFile, "res/values/strings.xml").readText()

        for (key in keys) {
            assertTrue("$key is declared but nothing uses it", users.contains("R.string.$key"))
            assertTrue("$key is referenced but not declared", strings.contains("""<string name="$key">"""))
        }
        assertTrue(
            "the version has to reach the title, and a format arg is how",
            strings.contains("""<string name="update_available_title">Update available: %1${'$'}s</string>""")
        )
    }

    @Test
    fun `everything shared through FileProvider is written where the grant reaches - resources`() {
        val paths = File(sourceRoot().parentFile, "res/xml/file_paths.xml").readText()
        assertTrue(
            "the directory SharedFiles writes to must be the one file_paths.xml grants",
            paths.contains("""path="share/"""")
        )
        assertTrue(source("SharedFiles.kt").contains("""const val DIR_NAME = "share""""))
    }

    // --- a stop is final until somebody starts the tunnel again ---------------

    private val stopHeaders = mapOf(
        "disconnect" to "private fun disconnect(intent: StopIntent) {",
        "connect" to "private fun connect(config: VpnConfig, supersedes: Int? = null): Boolean {",
        "establishVpn" to "private fun establishVpn(config: VpnConfig, tunConfig: TunnelConfig): ParcelFileDescriptor? {",
        "scheduleAutoReconnect" to "private fun scheduleAutoReconnect(config: VpnConfig) {",
        "handleControlSocketBroken" to "private fun handleControlSocketBroken() {",
        "abandon" to "private fun abandonStoppedAttempt(generation: Int): Boolean {",
    )

    private fun stopBody(key: String): String =
        bodyAfter(callSites("TiredVpnService.kt"), stopHeaders.getValue(key))

    @Test
    fun `disconnect latches before it publishes Disconnected or sweeps the ledger`() {
        val body = stopBody("disconnect")
        val latch = body.indexOf("stopLatch.latch()")
        assertTrue("disconnect() must latch the stop", latch >= 0)
        assertTrue(
            "latched after Disconnected is published, a racing reconnect reads the state and wins",
            latch < body.indexOf("_state.value = VpnState.Disconnected")
        )
        assertTrue(
            "latched after the sweep, an interface established in between is never closed",
            latch < body.indexOf("tunHandles.releaseAll()")
        )
    }

    @Test
    fun `only an explicit start lifts the stop latch`() {
        val lifts = allSources().entries.sumOf { (_, code) -> occurrences(code, "stopLatch.lift()") }
        assertEquals("ACTION_CONNECT and the sticky restart, nothing that heals itself", 2, lifts)
        val service = callSites("TiredVpnService.kt")
        assertTrue(
            "ACTION_CONNECT lifts it before the clean slate and the connect",
            // The label may list more actions than ACTION_CONNECT (the
            // always-on start shares the branch); what matters is the order
            // inside it.
            Regex("""ACTION_CONNECT\b[^\n]*->\s*\{[\s\S]*?stopLatch\.lift\(\)\s*forceResetCore\(""").containsMatchIn(service)
        )
        assertTrue(
            "the sticky restart of a wanted tunnel lifts it",
            Regex("""Decision\.RECONNECT -> \{\s*stopLatch\.lift\(\)""").containsMatchIn(service)
        )
        assertTrue(
            "ACTION_FORCE_RESET is a stop too",
            Regex("""ACTION_FORCE_RESET -> \{[\s\S]{0,200}?stopLatch\.latch\(\)""").containsMatchIn(service)
        )
    }

    @Test
    fun `no TUN interface comes into existence past a stop`() {
        val body = stopBody("establishVpn")
        assertTrue(
            "establishVpn must go through the gated establish, which re-checks after the interface exists",
            Regex("""tunHandles\.establishUnless\(refused = \{ stopLatch\.isLatched \}\)""").containsMatchIn(body)
        )
        assertTrue("the gated establish wraps the real one", body.contains("establishVpnInterface(config, tunConfig)"))
        val service = callSites("TiredVpnService.kt")
        assertEquals(
            "establishVpnInterface is reached only through establishVpn",
            2, occurrences(service, "establishVpnInterface(")
        )
        assertTrue(
            "the proxy-mode interface goes through the same gate",
            Regex("""tunHandles\.establishUnless\(refused = \{ stopLatch\.isLatched \}\) \{ establishProxyVpn\(config\) \}""")
                .containsMatchIn(service)
        )
        assertEquals("establishProxyVpn is reached only through the gate", 2, occurrences(service, "establishProxyVpn("))
        assertFalse("nothing tracks a handle around the gate", service.contains("tunHandles.track("))
    }

    @Test
    fun `nothing that heals itself starts a stopped tunnel`() {
        val connect = stopBody("connect")
        val check = connect.indexOf("if (stopLatch.isLatched)")
        assertTrue("connect() must decline after a stop", check >= 0)
        assertTrue(
            "declining has to leave no trace: before the generation and the watchdog",
            check < connect.indexOf("connectGeneration.") && check < connect.indexOf("armConnectWatchdog(")
        )
        for (key in listOf("scheduleAutoReconnect", "handleControlSocketBroken")) {
            val body = stopBody(key)
            val at = body.indexOf("stopLatch.isLatched")
            assertTrue("$key must check the stop", at >= 0)
            assertTrue("$key checks before taking the reconnect lock", at < body.indexOf("reconnectLock.tryAcquire()"))
        }
    }

    /**
     * Reproduced on the 1.11.0 release: Disconnect tapped while the core was
     * still answering `connect`. The socket closed under the read, the attempt
     * logged "Connection failed", published Error over Disconnected and
     * scheduled a reconnect in 10s. Only the service dying saved it; with an
     * interface up, the system keeps the service bound and the reconnect runs.
     */
    @Test
    fun `a failed attempt that a stop overtook is not reported as a failure`() {
        val connect = stopBody("connect")
        for (header in listOf(
            "catch (e: TimeoutCancellationException) {",
            "catch (e: ConnectDeadlineExceeded) {",
            "catch (e: Exception) {",
        )) {
            val start = connect.indexOf(header)
            assertTrue("$header not found in connect()", start >= 0)
            val next = connect.indexOf("} catch", start + header.length).let { if (it < 0) connect.length else it }
            val block = connect.substring(start, next)
            val abandon = block.indexOf("if (abandonStoppedAttempt(generation)) return@launch")
            assertTrue("$header must ask whether a stop overtook the attempt", abandon >= 0)
            assertTrue("$header asks before reporting the failure", abandon < block.indexOf("reportFailedAttempt("))
            assertTrue("$header asks before scheduling a reconnect", abandon < block.indexOf("scheduleAutoReconnect("))
        }
        val cancelled = connect.substring(connect.indexOf("catch (e: CancellationException) {"))
        assertTrue(
            "a cancelled attempt still closes what it made after the stop swept",
            cancelled.substring(0, cancelled.indexOf("return@launch")).contains("abandonStoppedAttempt(generation)")
        )
        val abandon = stopBody("abandon")
        assertTrue("the helper answers from the latch", abandon.contains("stopLatch.isLatched"))
        assertTrue("and still runs the generation-gated cleanup", abandon.contains("cleanupFailedConnection(generation)"))
        val published = Regex("""if \(stopLatch\.isLatched\) throw CancellationException\([^)]*\)\s*clearPhase\(\)\s*_state\.value = VpnState\.Connected\(""")
            .findAll(callSites("TiredVpnService.kt")).count()
        assertEquals("a dead tunnel is never painted live after a stop, in tun and proxy mode", 2, published)
    }

    // --- core 1.11.9 contract: network_id and the awaited stop --------------
    //
    // UnderlyingNetworkTest, ControlSocketProtocolTest and ControlChannelTest
    // cover the functions; these pin the places that have to call them.

    @Test
    fun `connect and network_changed name the network they are made on`() {
        val service = source("TiredVpnService.kt")

        val connect = bodyAfter(service, "private suspend fun connectToControlSocket(")
        val id = connect.indexOf("val networkId = awaitUnderlyingNetworkId(")
        val cmd = connect.indexOf("val connectCmd = ControlSocketProtocol.command(\"connect\", \"network_id\" to networkId)")
        assertTrue("connect looks the network up", id >= 0)
        assertTrue("and the command it sends carries it", cmd > id)
        assertTrue("that command is the one sent", connect.indexOf("channel.send(connectCmd)") > cmd)

        val changed = bodyAfter(service, "private suspend fun sendNetworkChangedWithFd(")
        val changedId = changed.indexOf("val networkId = underlyingNetworkId()")
        val changedCmd = changed.indexOf("val cmd = ControlSocketProtocol.command(")
        assertTrue("network_changed looks the network up", changedId >= 0)
        assertTrue("and names it", changed.indexOf("\"network_id\" to networkId", changedCmd) > changedCmd)
        assertTrue("on the command that carries the new fd", changed.indexOf("channel.send(cmd, fileDescriptor)") > changedCmd)
    }

    /**
     * A core restarted while the network is still gone must not send a
     * connect that names none: the core then takes any carry, made on any
     * network. Seen on the Pixel: every mobile-data drop sent network_id
     * (none).
     */
    @Test
    fun `connect waits for a network to name, within a bound`() {
        val service = source("TiredVpnService.kt")
        val wait = bodyAfter(service, "private suspend fun awaitUnderlyingNetworkId(maxWaitMs: Long): String? {")
        assertTrue("answers at once when there is a network", wait.indexOf("underlyingNetworkId()?.let { return it }") >= 0)
        assertTrue("polls while there is none", wait.contains("while (SystemClock.uptimeMillis() - started < maxWaitMs)"))
        assertTrue("and gives up to send none", wait.contains("return null"))
        val connect = bodyAfter(service, "private suspend fun connectToControlSocket(")
        assertTrue(
            "bounded by the attempt's budget",
            connect.contains("budget.budgetMs(System.currentTimeMillis(), CONNECT_NETWORK_WAIT_MS)")
        )
    }

    @Test
    fun `the network named is the underlying one, never the VPN`() {
        val service = source("TiredVpnService.kt")
        val lookup = bodyAfter(service, "private fun physicalNetwork(): UnderlyingNetwork.Candidate<Network>? = try {")
        assertTrue(lookup.contains("UnderlyingNetwork.choose(trackedUnderlyingNetwork, cm.activeNetwork, all)"))
        assertTrue("a VPN is marked as one", lookup.contains("caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)"))
        assertTrue(lookup.contains("!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)"))
        assertTrue("none is left out, not sent as 0", service.contains("underlyingNetworkId(): String? = UnderlyingNetwork.wireId(physicalNetwork()?.handle)"))
        assertTrue(bodyAfter(service, "private fun startActiveNetworkMonitor() {").contains("val physical = physicalNetwork()"))
    }

    /** Every change to the callback's ranking reaches what network_changed names. */
    @Test
    fun `every move the network callback sees is published`() {
        val service = source("TiredVpnService.kt")
        val monitor = bodyAfter(service, "private fun startNetworkMonitoring() {")
        val changes = occurrences(monitor, "networksUp.available(") + occurrences(monitor, "networksUp.lost(")
        val published = occurrences(monitor, "trackedUnderlyingNetwork = ")
        assertEquals(3, changes)
        assertEquals("one publication per ranking change", changes, published)
        assertTrue(
            "a stopped callback publishes nothing",
            bodyAfter(service, "private fun stopNetworkMonitoring() {").contains("trackedUnderlyingNetwork = null")
        )
    }

    @Test
    fun `a stop waits until the core has read disconnect`() {
        val service = source("TiredVpnService.kt")
        val tell = bodyAfter(service, "private fun sendDisconnectCommand() {")
        assertTrue("over the open channel", tell.contains("awaitStopAnswer(channel, "))
        assertTrue("or, with none, over a connection of its own", tell.contains("awaitStopAnswer(own, "))
        assertFalse("never fire-and-forget", tell.contains(".send("))

        val await = bodyAfter(service, "private fun awaitStopAnswer(")
        assertTrue(await.contains("channel.request(cmd, DISCONNECT_ANSWER_TIMEOUT_MS, ControlSocketProtocol::isStopAnswer)"))

        val disconnect = bodyAfter(service, "private fun disconnect(intent: StopIntent) {")
        val told = disconnect.indexOf("sendDisconnectCommand()")
        assertTrue("disconnect tells the core", told >= 0)
        assertTrue("before the channel closes", told < disconnect.indexOf("closeControlChannel()"))
        assertTrue("before the core stops", told < disconnect.indexOf("tiredvpnProcess?.stop()"))
    }

    @Test
    fun `a force reset is a stop the core is told of, a connect's reset is not`() {
        val service = source("TiredVpnService.kt")
        assertTrue(
            "ACTION_FORCE_RESET tells the core before resetting it",
            Regex("""ACTION_FORCE_RESET -> \{[^}]*?sendDisconnectCommand\(\)[^}]*?forceResetCore\("user force reset"\)""")
                .containsMatchIn(service)
        )
        // The reset a Connect tap does is no stop: it must not wipe what the
        // previous core learned.
        val connectBranch = service.substringAfter("ACTION_CONNECT, SERVICE_INTERFACE -> {").substringBefore("ACTION_DISCONNECT -> {")
        assertFalse(connectBranch.contains("sendDisconnectCommand()"))
        assertFalse(bodyAfter(service, "private fun forceResetCore(reason: String, keepInterface: Boolean = false) {").contains("sendDisconnectCommand()"))
    }

    // --- a renegotiated address rebuilds the interface ----------------------

    @Test
    fun `a reconnect's new IPv4 address is followed`() {
        val service = source("TiredVpnService.kt")
        val connectedAt = service.indexOf("_state.value = VpnState.Connected(", service.indexOf("\"connected\" -> {\n                                    // Response to network_changed or reconnect"))
        val v4 = service.indexOf("applyRenegotiatedIpv4(json.optString(\"ip\", \"\"), source = \"network_changed response\")")
        assertTrue("the network_changed answer is checked for a new address", v4 >= 0)
        assertTrue("after Connected is published: the rebuild runs only then", connectedAt in 0 until v4)

        val apply = bodyAfter(service, "private fun applyRenegotiatedIpv4(reportedIp: String, source: String) {")
        assertTrue(apply.contains("if (!TunnelAddresses.ipv4Changed(currentVpnIp, reportedIp)) return"))
        assertTrue("the rebuild reads the new address", apply.contains("currentVpnIp = reportedIp"))
        assertTrue(apply.contains("activeTunnelConfig = activeTunnelConfig?.copy(ip = reportedIp)"))
        assertTrue(apply.contains("scheduleInterfaceRebuild(\"IPv4\")"))
        assertTrue(bodyAfter(service, "private fun applyRenegotiatedIpv6(").contains("scheduleInterfaceRebuild(\"IPv6\")"))
    }

    /**
     * The rebuild goes through the network-change path, which keeps a valid
     * interface. Without the stale mark it kept the one with the old address,
     * for IPv4 and for IPv6 alike.
     */
    @Test
    fun `a rebuild does not keep the interface it is meant to replace`() {
        val service = source("TiredVpnService.kt")
        val schedule = bodyAfter(service, "private fun scheduleInterfaceRebuild(family: String) {")
        assertTrue(schedule.contains("interfaceAddressesStale = true"))
        assertTrue(schedule.contains("if (interfaceAddressesStale) sendNetworkChangedCommand(forceReconnect = true, addressRepair = true)"))
        val repair = bodyAfter(service, "private fun sendNetworkChangedCommand(")
        assertTrue(repair.contains("if (addressRepair && !interfaceAddressesStale) return@withLock"))
        assertTrue(repair.contains("channel.send(\"\"\"{\"command\":\"set_fd\"}\"\"\", newVpnFd.fileDescriptor)"))

        val change = bodyAfter(service, "private fun sendNetworkChangedCommand(")
        assertTrue(
            "a stale interface is not kept",
            change.contains("if (currentVpnFd != null && !interfaceAddressesStale && isVpnInterfaceValid(currentVpnFd)) {")
        )
        val swapped = change.indexOf("vpnInterface = newVpnFd")
        val cleared = change.indexOf("interfaceAddressesStale = false")
        assertTrue("cleared once the new interface is in place", swapped in 0 until cleared)
        assertTrue("and before the core is handed it", cleared < change.indexOf("sendNetworkChangedWithFd(newVpnFd.fd, reason)"))
    }

    // --- the reconnect pre-check asks the pool, not only the active server --

    @Test
    fun `the reconnect pre-check is not held by a dead first server`() {
        val service = source("TiredVpnService.kt")
        val start = service.indexOf("val skipConnectivityCheck = isNetworkLost")
        assertTrue("landmark not found: the pre-check", start >= 0)
        val reconnect = service.substring(start).substringBefore("Reconnect: Step 7")
        assertTrue("the pool is what is checked", reconnect.contains("ServerPoolConfig.selectPool(ServerRepository.getServers(this@TiredVpnService), config)"))
        assertTrue("through the memory of dead servers", reconnect.contains("while (!precheckPool(precheckTargets) && connectivityAttempts < maxConnectivityAttempts) {"))
        assertFalse("not the active server alone", reconnect.contains("checkTcpConnectivity(config.serverAddress, config.serverPort)"))

        val probe = bodyAfter(service, "private suspend fun precheckPool(targets: List<Pair<String, Pair<String, Int>>>): Boolean {")
        assertTrue(probe.contains("precheckMemory.pick("))
        assertTrue("a failure is remembered", probe.contains("precheckMemory.failed(key, SystemClock.elapsedRealtime())"))
        assertTrue("and an answer forgets it", probe.contains("precheckMemory.answered(key)"))
    }
}
