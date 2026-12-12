package com.pynapli.server.safety

import io.ktor.server.application.ApplicationCall
import io.ktor.server.netty.NettyApplicationRequest
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.RoutingPipelineCall
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * The socket peer's raw address under Netty, or null on another engine (the in-process test engine).
 *
 * Never use `request.local.remoteAddress` / `request.origin.remoteHost` where an IP is needed: they are
 * `InetSocketAddress.hostString`, which turns into a host NAME once anything has reverse-resolved the
 * peer ("kubernetes.docker.internal" for 127.0.0.1 on a machine with Docker Desktop's hosts entry, and
 * whatever a remote attacker's own PTR record says for theirs). SEC-4 found it for the loopback check;
 * SEC-6 applies the same rule to the client IP every rate limit is keyed by.
 */
internal fun ApplicationCall.socketPeerInetAddress(): InetAddress? =
    nettyRequestOrNull()?.let { netty -> netty.context.channel().remoteAddress() as? InetSocketAddress }?.address

/** Whether this call is served by Netty, where [socketPeerInetAddress] can read the socket. */
internal fun ApplicationCall.isNettyCall(): Boolean = nettyRequestOrNull() != null

private fun ApplicationCall.nettyRequestOrNull(): NettyApplicationRequest? {
    val engineRequest =
        when (this) {
            is RoutingCall -> pipelineCall.engineCall.request
            is RoutingPipelineCall -> engineCall.request
            else -> request
        }
    return engineRequest as? NettyApplicationRequest
}

/**
 * The socket peer as an IP literal: the raw address bytes under Netty (an IPv6 zone such as "%eth0" is
 * dropped), the engine's own value elsewhere. Never a reverse-resolved name.
 */
internal fun ApplicationCall.socketPeerIp(): String =
    socketPeerInetAddress()?.hostAddress?.substringBefore('%') ?: request.local.remoteAddress
