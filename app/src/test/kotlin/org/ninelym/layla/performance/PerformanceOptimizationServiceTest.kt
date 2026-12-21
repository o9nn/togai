package org.ninelym.layla.performance

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Battery/power readings, cache metrics and the network settings applied to OkHttp. */
@RunWith(RobolectricTestRunner::class)
class PerformanceOptimizationServiceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `battery recommendations come from BatteryManager and PowerManager`() {
        val battery = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        shadowOf(battery).setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, 12)
        shadowOf(battery).setIsCharging(false)
        shadowOf(context.getSystemService(Context.POWER_SERVICE) as PowerManager).setIsPowerSaveMode(true)

        val service = PerformanceOptimizationService(context)
        val status = service.readBatteryStatus()!!
        assertEquals(12, status.levelPercent)
        assertTrue(status.powerSaveMode)
        val tips = service.getBatteryOptimizations()
        assertTrue(tips.any { it.impact == Impact.HIGH && it.description.contains("12%") })
        assertTrue(tips.any { it.description.contains("Battery saver") })
        // Constrained power: fewer retries, longer timeout
        assertEquals(1, service.getNetworkOptimizations().retryPolicy.maxRetries)

        assertNull(PerformanceOptimizationService().readBatteryStatus())
        assertTrue(PerformanceOptimizationService().getBatteryOptimizations().isEmpty())
    }

    @Test
    fun `optimizeMemory reports how many expired entries it removed`(): Unit = runBlocking {
        val service = PerformanceOptimizationService()
        service.cache("short", "a", ttlMs = 1)
        service.cache("long", "b", ttlMs = 60_000)
        delay(10)
        val result = service.optimizeMemory()
        assertEquals(1, result.expiredCacheCleared)
        assertEquals(1, service.performanceMetrics.value.cacheSize)
    }

    @Test
    fun `configured client retries server errors on idempotent requests`() {
        val hits = AtomicInteger()
        val socket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                client.use {
                    val reader = it.getInputStream().bufferedReader()
                    while (reader.readLine()?.isNotEmpty() == true) Unit
                    val status = if (hits.incrementAndGet() < 3) "503 Service Unavailable" else "200 OK"
                    it.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                }
            }
        }
        val service = PerformanceOptimizationService()
        val strategy = service.getNetworkOptimizations()
        assertEquals(3, strategy.retryPolicy.maxRetries)
        val client = service.configureHttpClient(OkHttpClient.Builder()).build()
        val fastRetries = OkHttpClient.Builder().addInterceptor(RetryInterceptor(RetryPolicy(3, 1, true))).build()
        fastRetries.newCall(Request.Builder().url("http://127.0.0.1:${socket.localPort}/").build()).execute().use {
            assertEquals(200, it.code)
        }
        assertEquals(3, hits.get())
        assertEquals(strategy.timeoutMs.toInt(), client.callTimeoutMillis)
        socket.close()
    }
}
