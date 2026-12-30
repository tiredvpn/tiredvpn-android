package com.tiredvpn.android.vpn

import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal object PoolResolver {
    // getAllByName can outlive cancellation. Bound the number of blocking calls
    // across attempts and never wait for a stuck system resolver on disconnect.
    private val workers = Executors.newFixedThreadPool(4)

    private suspend fun address(host: String): String? = suspendCancellableCoroutine { continuation ->
        val task = workers.submit {
            if (!continuation.isActive) return@submit
            val ip = try {
                val answers = InetAddress.getAllByName(host)
                (answers.find { it is Inet4Address } ?: answers.firstOrNull())?.hostAddress
            } catch (_: UnknownHostException) {
                null
            } catch (_: SecurityException) {
                null
            }
            continuation.resume(ip)
        }
        continuation.invokeOnCancellation { task.cancel(true) }
    }

    suspend fun resolve(
        pool: List<VpnConfig>,
        budgetMs: Long,
        lookup: suspend (String) -> String? = ::address
    ): List<Pair<VpnConfig, String>> = coroutineScope {
        val plans = pool.map { EndpointResolution.plan(it.serverEndpoint) }
        val hosts = plans.filterIsInstance<EndpointResolution.Plan.Resolve>().map { it.host }.distinct()
        val answers = hosts.map { host ->
            async { host to withTimeoutOrNull(budgetMs) { lookup(host) } }
        }.awaitAll().toMap()
        // Completion order is unrelated to the user's priority order.
        pool.mapIndexedNotNull { i, member ->
            when (val plan = plans[i]) {
                EndpointResolution.Plan.Malformed -> null
                is EndpointResolution.Plan.AlreadyLiteral -> member to plan.endpoint
                is EndpointResolution.Plan.Resolve -> answers[plan.host]?.let { ip ->
                    val host = if (':' in ip) "[$ip]" else ip
                    member to "$host:${plan.port}"
                }
            }
        }
    }
}
