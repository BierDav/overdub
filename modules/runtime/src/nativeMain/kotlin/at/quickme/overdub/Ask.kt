@file:OptIn(ExperimentalNativeApi::class)

package at.quickme.overdub

import kotlin.concurrent.Volatile
import kotlin.experimental.ExperimentalNativeApi
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableData
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionTask
import platform.Foundation.appendData
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.setHTTPBody
import platform.Foundation.setHTTPMethod
import platform.Foundation.setValue
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.NSEC_PER_MSEC
import platform.darwin.NSObject
import platform.darwin.dispatch_after
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_time

internal actual fun ask(url: String, body: ByteArray?, tag: String?): Answer? {
    val address = NSURL.URLWithString(url) ?: return null
    // a cached answer would hide a new update
    val request = NSMutableURLRequest(address, NSURLRequestReloadIgnoringLocalCacheData, TIMEOUT)
    if (tag != null) request.setValue(tag, forHTTPHeaderField = "If-None-Match")
    if (body != null) {
        request.setHTTPMethod("POST")
        request.setHTTPBody(body.toNSData())
        request.setValue("text/plain; charset=utf-8", forHTTPHeaderField = "Content-Type")
    }
    val transfer = Transfer(followsRedirects = body == null)
    val session =
        NSURLSession.sessionWithConfiguration(
            NSURLSessionConfiguration.defaultSessionConfiguration,
            transfer,
            null,
        )
    session.dataTaskWithRequest(request).resume()
    // It keeps the transfer until then.
    session.finishTasksAndInvalidate()
    dispatch_semaphore_wait(transfer.done, DISPATCH_TIME_FOREVER)
    return transfer.answer
}

/** Receives one answer, but never more than [Answer.LIMIT]. */
private class Transfer(private val followsRedirects: Boolean) :
    NSObject(), NSURLSessionDataDelegateProtocol {
    val done = dispatch_semaphore_create(0)

    @Volatile
    var answer: Answer? = null
        private set

    private val content = NSMutableData()
    private var isTooLarge = false

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveData: NSData,
    ) {
        if (content.length + didReceiveData.length > Answer.LIMIT.toULong()) {
            isTooLarge = true
            dataTask.cancel()
        } else content.appendData(didReceiveData)
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didCompleteWithError: NSError?,
    ) {
        val response = task.response as? NSHTTPURLResponse
        if (isTooLarge) answer = Answer(Answer.TOO_LARGE, ByteArray(0))
        else if (response != null && didCompleteWithError == null)
            answer =
                Answer(
                    response.statusCode.toInt(),
                    content.toByteArray(),
                    response.allHeaderFields.entries
                        .firstOrNull { it.key.toString().equals("etag", ignoreCase = true) }
                        ?.value as? String,
                )
        dispatch_semaphore_signal(done)
    }

    /** Only the server that the app names may know what is in a check-in. */
    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        willPerformHTTPRedirection: NSHTTPURLResponse,
        newRequest: NSURLRequest,
        completionHandler: (NSURLRequest?) -> Unit,
    ) = completionHandler(newRequest.takeIf { followsRedirects })
}

private const val TIMEOUT = 60.0

internal actual fun inBackground(delayMillis: Int, work: () -> Unit) {
    val time = dispatch_time(DISPATCH_TIME_NOW, delayMillis * NSEC_PER_MSEC.toLong())
    dispatch_after(time, dispatch_get_global_queue(0, 0u), work)
}

internal actual fun onceStarted(work: () -> Unit) {
    if (Platform.osFamily == OsFamily.IOS) dispatch_async(dispatch_get_main_queue(), work)
}
