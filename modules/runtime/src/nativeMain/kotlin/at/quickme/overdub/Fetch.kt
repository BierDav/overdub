package at.quickme.overdub

import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLSession
import platform.Foundation.dataTaskWithRequest
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait

actual fun overdubFetch(url: String): ByteArray? {
    val address = NSURL.URLWithString(url) ?: return null
    // a cached answer would hide a new update
    val request = NSMutableURLRequest(address, NSURLRequestReloadIgnoringLocalCacheData, TIMEOUT)
    var body: ByteArray? = null
    val done = dispatch_semaphore_create(0)
    NSURLSession.sharedSession
        .dataTaskWithRequest(request) { data, response, _ ->
            if ((response as? NSHTTPURLResponse)?.statusCode == OK)
                body = data?.toByteArray() ?: ByteArray(0)
            dispatch_semaphore_signal(done)
        }
        .resume()
    dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER)
    return body
}

private const val TIMEOUT = 60.0
private const val OK = 200L
