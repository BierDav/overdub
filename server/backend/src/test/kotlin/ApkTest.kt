package at.quickme.overdub.server

import at.quickme.overdub.apk.ApkRelease
import at.quickme.overdub.console.Plan
import at.quickme.overdub.console.Step
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

internal class ApkTest : TestServer() {
    @Test
    fun `APK rollout authenticates both files stages by group and counts adoption`() = test {
        connect(Plan(listOf(Step(null, groups = listOf("staff"), hours = 2), Step(100, hours = 1))))
        val apk = ByteArray(1_100_123) { it.toByte() }
        val release =
            ApkRelease(
                "org.test.dev",
                "staff",
                42,
                "2.0",
                26,
                apk.size.toLong(),
                MessageDigest.getInstance("SHA-256").digest(apk).toHexString(),
                "b".repeat(64),
                number,
            )
        val metadata = signed(BUILD, number, release.payload())
        val header = ByteBuffer.allocate(4).putInt(metadata.size).array() + metadata
        val auth = "Authorization" to "Bearer ${token()}"
        assertEquals(
            HttpStatusCode.BadRequest,
            post("/shop/apk", header + apk.copyOf(apk.size - 1), auth).status,
        )
        val published = post("/shop/apk", header + apk, auth)
        assertEquals(HttpStatusCode.OK, published.status, published.bodyAsText())
        val path = "/shop/${release.feed}"
        assertEquals("check-in 1", get("$path/latest").bodyAsText())
        assertEquals("", checkIn(1, build = release.feed))
        val name = checkIn(2, "group staff", build = release.feed)
        assertContentEquals(metadata, get("$path/$name").bodyAsBytes())
        assertContentEquals(apk, get("$path/${release.fileName}").bodyAsBytes())
        checkIn(2, "running $number worked", build = release.feed)
        assertEquals(1, rollout().worked)
        assertEquals(HttpStatusCode.BadRequest, post("/shop/apk", header + apk, auth).status)
    }
}
