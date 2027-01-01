package com.actionanand.ar.dropboxsync

import com.dropbox.core.DbxRequestConfig
import com.dropbox.core.http.StandardHttpRequestor
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class DropboxTransportResponseTest {
    @Test fun productionSdkUsesTheStreamingRequestorWithBoundedConnectAndRead() {
        assertIs<StandardHttpRequestor>(DbxRequestConfig("transport-test").httpRequestor)
        assertEquals(20_000L, StandardHttpRequestor.Config.DEFAULT_INSTANCE.connectTimeoutMillis)
        assertEquals(120_000L, StandardHttpRequestor.Config.DEFAULT_INSTANCE.readTimeoutMillis)
    }

    @Test fun stallsBeforeResponseHeadersTimeOut() = withStalledResponse("") { url ->
        assertFailsWith<SocketTimeoutException> { requestor.doGet(url, emptyList()) }
    }

    @Test fun aStalledResponseTimesOutMidDownload() =
        withStalledResponse("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nab") { url ->
            requestor.doGet(url, emptyList()).body.use { body ->
                assertEquals("ab", body.readNBytes(2).decodeToString())
                assertFailsWith<SocketTimeoutException> { body.read() }
            }
        }

    @Test fun allPayloadBytesCanArriveBeforeTheSdkFinishesReadingTheResponse() = withStalledResponse(
        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n4\r\ndata\r\n",
    ) { url ->
        requestor.doGet(url, emptyList()).body.use { body ->
            assertEquals("data", body.readNBytes(4).decodeToString())
            assertFailsWith<SocketTimeoutException> { body.read() }
        }
    }

    private val requestor = StandardHttpRequestor(StandardHttpRequestor.Config.DEFAULT_INSTANCE.copy()
        .withReadTimeout(1, TimeUnit.SECONDS).build())

    private fun withStalledResponse(response: String, test: (String) -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10_000
            val release = CountDownLatch(1)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val serving = executor.submit {
                    server.accept().use { socket ->
                        socket.soTimeout = 10_000
                        val request = socket.getInputStream().bufferedReader()
                        while (!request.readLine().isNullOrEmpty()) Unit
                        val output: OutputStream = socket.getOutputStream()
                        output.write(response.encodeToByteArray())
                        output.flush()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                }
                try {
                    test("http://127.0.0.1:${server.localPort}/backup")
                } finally {
                    release.countDown()
                }
                serving.get(10, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
            }
        }
    }
}
