package at.quickme.overdub

import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLSessionTaskDelegateProtocol
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.setHTTPBody
import platform.Foundation.setHTTPMethod
import platform.Foundation.setValue
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.NSObject
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait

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
    var answer: Answer? = null
    val done = dispatch_semaphore_create(0)
    val session = if (body == null) NSURLSession.sharedSession else direct
    session
        .dataTaskWithRequest(request) { data, response, _ ->
            if (response is NSHTTPURLResponse)
                answer =
                    Answer(
                        response.statusCode.toInt(),
                        data?.toByteArray() ?: ByteArray(0),
                        response.allHeaderFields.entries
                            .firstOrNull { it.key.toString().equals("etag", ignoreCase = true) }
                            ?.value as? String,
                    )
            dispatch_semaphore_signal(done)
        }
        .resume()
    dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER)
    return answer
}

/** Only the server that the app names may know what is in a check-in. */
private val direct by lazy {
    NSURLSession.sessionWithConfiguration(
        NSURLSessionConfiguration.defaultSessionConfiguration,
        NoRedirects(),
        null,
    )
}

private class NoRedirects : NSObject(), NSURLSessionTaskDelegateProtocol {
    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        willPerformHTTPRedirection: NSHTTPURLResponse,
        newRequest: NSURLRequest,
        completionHandler: (NSURLRequest?) -> Unit,
    ) = completionHandler(null)
}

private const val TIMEOUT = 60.0

internal actual fun inBackground(work: () -> Unit) {
    platform.darwin.dispatch_async(platform.darwin.dispatch_get_global_queue(0, 0u), work)
}
