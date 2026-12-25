package net.ryuya_dev.arrowsbar

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import net.ryuya_dev.arrowsbar.hook.Hooks

internal data class HealthSample(
    val availableKiB: Long? = null,
    val lowMemory: Boolean = false,
    val swapFreeRatio: Double? = null,
    val descriptors: Int? = null,
    val descriptorLimit: Long? = null,
    val heapRatio: Double? = null,
    val exhausted: Boolean = false,
)

/** 判定履歴は監視スレッドだけで更新する。欠測値をゼロや回復の根拠にはしない。 */
internal class HealthPolicy {
    private var previousDescriptors: Int? = null
    private var heapStrikes = 0
    private var healthySince: Long? = null
    var stopped = false
        private set
    var pressure = false
        private set
    var delaySeconds = 10L
        private set

    fun observe(sample: HealthSample, now: Long) {
        val count = sample.descriptors
        val limit = sample.descriptorLimit
        val ratio = if (count != null && limit != null && limit > 0) count.toDouble() / limit else null
        val surge = count != null && previousDescriptors?.let { count - it >= 256 } == true
        previousDescriptors = count
        val available = sample.availableKiB
        val low = available != null && available < 512L * 1024
        val critical = sample.lowMemory || available != null && available < 256L * 1024 ||
            low && sample.swapFreeRatio?.let { it < .15 } == true
        val heap = sample.heapRatio
        heapStrikes = if (heap != null && heap > .92) minOf(3, heapStrikes + 1) else 0
        pressure = critical || low || heap != null && heap > .85
        if (critical || sample.exhausted || heapStrikes >= 3 ||
            ratio != null && (ratio > .80 || surge && ratio > .60)
        ) stopped = true

        val healthy = !sample.exhausted && !sample.lowMemory &&
            available != null && available >= 1024L * 1024 &&
            ratio != null && ratio <= .60 && !surge && heap != null && heap <= .85
        if (!stopped || !healthy) healthySince = null
        else {
            val since = healthySince ?: now.also { healthySince = it }
            if (now - since >= 30_000) {
                stopped = false
                healthySince = null
            }
        }
        delaySeconds = if (stopped || pressure || surge || ratio != null && ratio > .60) 2 else 10
    }
}

internal fun descriptorLimit(line: String): Long? =
    line.removePrefix("Max open files").trimStart().takeWhile(Char::isDigit)
        .toLongOrNull()?.takeIf { it > 0 }

internal fun isDescriptorExhaustion(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.take(8).any {
        it is ErrnoException && it.errno == OsConstants.EMFILE ||
            it.message?.contains("EMFILE") == true ||
            it.message?.contains("Too many open files", ignoreCase = true) == true
    }

private fun sampleHealth(context: Context): HealthSample {
    var exhausted = false
    fun <T> read(block: () -> T): T? = try {
        block()
    } catch (error: Throwable) {
        if (error is OutOfMemoryError || isDescriptorExhaustion(error)) exhausted = true
        null
    }

    val memory = read {
        File("/proc/meminfo").bufferedReader().use { reader ->
            val values = mutableMapOf<String, Long>()
            for (line in reader.lineSequence()) {
                val key = line.substringBefore(':')
                if (key == "MemAvailable" || key == "SwapTotal" || key == "SwapFree") {
                    line.substringAfter(':').trimStart().takeWhile(Char::isDigit)
                        .toLongOrNull()?.let { values[key] = it }
                }
            }
            values
        }
    }
    val info = read {
        val manager = checkNotNull(context.getSystemService(ActivityManager::class.java))
        ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }
    }
    val total = memory?.get("SwapTotal")
    val free = memory?.get("SwapFree")
    val limit = read {
        File("/proc/self/limits").bufferedReader().use { reader ->
            reader.lineSequence().firstOrNull { it.startsWith("Max open files") }?.let(::descriptorLimit)
        }
    }
    val count = read {
        Files.newDirectoryStream(File("/proc/self/fd").toPath()).use { it.count() }
    }
    val runtime = Runtime.getRuntime()
    val maxMemory = runtime.maxMemory()
    return HealthSample(
        availableKiB = memory?.get("MemAvailable") ?: info?.availMem?.takeIf { it > 0 }?.div(1024),
        lowMemory = info?.lowMemory == true,
        swapFreeRatio = if (total != null && total > 0 && free != null) free.toDouble() / total else null,
        descriptors = count,
        descriptorLimit = limit,
        heapRatio = if (maxMemory > 0) (runtime.totalMemory() - runtime.freeMemory()).toDouble() / maxMemory else null,
        exhausted = exhausted,
    )
}

/** 異常時はワーカーから即座に入口を閉じ、メインスレッドで解放してから復帰を許可する。 */
internal class RuntimeHealthGuard(
    private val readSample: () -> HealthSample,
    private val elapsedRealtime: () -> Long,
    private val post: (Runnable) -> Boolean,
    private val pause: () -> Unit,
    private val resume: () -> Unit,
) {
    constructor(context: Context, main: Handler, pause: () -> Unit, resume: () -> Unit) :
        this({ sampleHealth(context) }, SystemClock::elapsedRealtime, main::post, pause, resume)

    companion object {
        @Volatile var bypassed = false
            private set
        @Volatile private var pressure = false
        val suppressStatus get() = bypassed || pressure
    }

    private val worker = BackgroundExecutors.host.track(
        ScheduledThreadPoolExecutor(1) { task -> Thread(task, "ArrowsBarHealth") },
    )
    private val policy = HealthPolicy()
    private var lastStop: Boolean? = null
    private var closed = false
    private var revision = 0L

    fun start() = worker.execute(::poll)

    private fun poll() {
        val sample = try {
            readSample()
        } catch (_: OutOfMemoryError) {
            HealthSample(exhausted = true)
        } catch (error: Throwable) {
            HealthSample(exhausted = isDescriptorExhaustion(error))
        }
        policy.observe(sample, elapsedRealtime())
        synchronized(this) {
            if (closed) return
            pressure = policy.pressure
            val stop = policy.stopped
            if (stop != lastStop) {
                lastStop = stop
                val request = ++revision
                if (stop) bypassed = true
                val posted = post {
                    synchronized(this) {
                        if (closed || !stop && request != revision) return@post
                        if (!stop) bypassed = false
                    }
                    Hooks.log("ArrowsBar: runtime health stopped=$stop")
                    if (stop) pause() else resume()
                }
                // 通知が受理されなかったときは、次の計測でも同じ状態を通知できるようにする。
                if (!posted) lastStop = null
            }
            runCatching { worker.schedule(::poll, policy.delaySeconds, TimeUnit.SECONDS) }
        }
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        bypassed = false
        pressure = false
        worker.shutdownNow()
    }
}
