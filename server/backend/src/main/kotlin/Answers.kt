package at.quickme.overdub.server

import io.ktor.server.application.ApplicationCall
import io.ktor.server.netty.NettyApplicationCall
import io.netty.channel.ChannelDuplexHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelPromise
import io.netty.handler.codec.http.HttpResponse
import io.netty.handler.codec.http.LastHttpContent
import java.util.Collections
import java.util.IdentityHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/**
 * Says when Netty has sent a whole answer. Ktor takes up to 1 MB of one at once, and only it knows
 * how much of that still waits for the device. Each connection has one of these, see [listen].
 */
internal class Answers : ChannelDuplexHandler() {
    /** By the object with which the answer begins. Two of them can be equal. */
    private val waiting =
        Collections.synchronizedMap(IdentityHashMap<Any, CompletableDeferred<Unit>>())
    private var passing: Any? = null

    /** One after the other passes here: its beginning, its content, its end. */
    override fun write(context: ChannelHandlerContext, message: Any, promise: ChannelPromise) {
        if (message is HttpResponse) passing = message
        if (message is LastHttpContent)
            waiting.remove(passing)?.let { sent -> promise.addListener { sent.complete(Unit) } }
        context.write(message, promise)
    }

    override fun channelInactive(context: ChannelHandlerContext) {
        synchronized(waiting) {
            waiting.values.forEach { it.complete(Unit) }
            waiting.clear()
        }
        context.fireChannelInactive()
    }

    companion object {
        /**
         * Ask while the answer is being written: before that it has no beginning, and after that
         * its end may have passed.
         *
         * @return ends when all of it is sent, or the device is gone. Null without Netty, as in
         *   some tests
         */
        fun sent(call: ApplicationCall): Deferred<Unit>? {
            val netty = call as? NettyApplicationCall ?: return null
            val answers = netty.context.pipeline().get(Answers::class.java) ?: return null
            val sent = CompletableDeferred<Unit>()
            answers.waiting[netty.response.responseMessage] = sent
            if (!netty.context.channel().isActive) sent.complete(Unit)
            return sent
        }
    }
}
