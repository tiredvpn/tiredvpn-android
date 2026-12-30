package com.tiredvpn.android.vpn

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class PoolResolverTest {
    private fun server(host: String, port: Int = 995) = VpnConfig(
        id = "$host:$port", name = host, serverAddress = host, serverPort = port, secret = "test-$host"
    )

    @Test fun failedPrimaryKeepsBackupCredentials() = runBlocking {
        val backup = server("192.0.2.1")
        val result = PoolResolver.resolve(listOf(server("missing.invalid"), backup), 1000) { null }
        assertSame(backup, result.single().first)
        assertEquals("192.0.2.1:995", result.single().second)
    }

    @Test fun stalledPrimaryDoesNotBlockLiteral() = runBlocking {
        val backup = server("192.0.2.2")
        val result = withTimeout(2000) {
            PoolResolver.resolve(listOf(server("slow.test"), backup), 50) { awaitCancellation() }
        }
        assertSame(backup, result.single().first)
    }

    @Test fun parallelLookupsKeepPriorityAndReuseAnswers() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val pool = listOf(server("first.test"), server("next.test"), server("first.test", 443))
        var calls = 0
        val result = PoolResolver.resolve(pool, 1000) {
            calls++
            if (it == "first.test") { gate.await(); "192.0.2.1" }
            else { gate.complete(Unit); "2001:db8::1" }
        }
        assertEquals(2, calls)
        assertEquals(listOf("192.0.2.1:995", "[2001:db8::1]:995", "192.0.2.1:443"), result.map { it.second })
    }

    @Test fun allFailed() = runBlocking {
        assertTrue(PoolResolver.resolve(listOf(server("a.test"), server("b.test")), 1000) { null }.isEmpty())
    }

    @Test fun cancellationStopsAttempt() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val job = launch {
            PoolResolver.resolve(listOf(server("a.test")), 5000) { started.complete(Unit); awaitCancellation() }
            fail("cancelled attempt returned a pool")
        }
        withTimeout(2000) { started.await(); job.cancelAndJoin() }
        assertTrue(job.isCancelled)
    }
}
