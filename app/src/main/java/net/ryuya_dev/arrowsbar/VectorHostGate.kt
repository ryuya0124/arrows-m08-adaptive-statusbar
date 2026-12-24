package net.ryuya_dev.arrowsbar

import android.content.Context
import android.database.ContentObserver
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import net.ryuya_dev.arrowsbar.hook.Hooks

/** 両ホストで共有する監視処理。プロバイダーとの通信や監視登録は専用スレッドに限定する。 */
internal class VectorHostGate(private val context: Context) {
    private val worker = BackgroundExecutors.serial("ArrowsBarVectorHost")
    @Volatile private var snapshot: Snapshot? = null
    @Volatile private var closed = false
    private var initial: ServerGeneration? = null
    private var registered = false
    private val revision = AtomicLong()

    private data class Snapshot(val initial: ServerGeneration, val inspection: VectorInspection?, val version: Long)

    private val changes = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) {
            refresh()
        }
    }

    fun start() = worker.execute {
        runCatching { initial = ServerProperties.read(ServerProperties.bootSession(context)) }
    }

    fun refresh() {
        val version = revision.incrementAndGet()
        if (closed || RuntimeHealthGuard.bypassed) return
        runCatching {
            worker.execute {
                if (closed || version != revision.get()) return@execute
                runCatching {
                    val start = initial ?: ServerProperties.read(ServerProperties.bootSession(context))
                        ?.also { initial = it } ?: return@execute
                    if (!registered) {
                        context.contentResolver.registerContentObserver(ConfigProvider.VECTOR_URI, false, changes)
                        registered = true
                    }
                    val bundle = ConfigProviderClient.call(context, VectorDiagnostics.KEY) ?: return@execute
                    if (!bundle.containsKey(VectorDiagnostics.KEY)) return@execute
                    val baseline = ServerGeneration.decode(bundle.getString(VectorDiagnostics.BASELINE)) ?: return@execute
                    if (!VectorSafetyGate.sameServer(start, baseline)) return@execute
                    val value = bundle.getString(VectorDiagnostics.KEY)
                    if (!VectorSafetyGate.isReadableReport(value, baseline.bootSession)) return@execute
                    val inspection = VectorInspection.decode(value)?.takeIf {
                        it.state == VectorSafetyState.CONTAMINATED || it.generation.bootSession == baseline.bootSession
                    }
                    snapshot = Snapshot(baseline, inspection, version)
                }
            }
        }
    }

    fun allowsHotReload(): Boolean {
        val data = snapshot ?: return false
        if (RuntimeHealthGuard.bypassed || data.version != revision.get()) return false
        val current = ServerProperties.read(data.initial.bootSession)
        val daemon = data.inspection?.daemon?.observed()
        return !closed && data.version == revision.get() && VectorSafetyGate.allowsHotReload(
            data.initial, current, data.inspection, daemon, RuntimeHealthGuard.bypassed,
        )
    }

    private fun VectorDaemon.observed(): VectorDaemon? {
        val boot = ServerProperties.kernelBootId()
        if (boot != null && boot != bootId) return copy(bootId = boot)
        val stat = runCatching { File("/proc/$pid/stat").readText() }.getOrNull()
        // SELinux による欠測と、実際に観測した開始時刻の不一致を区別する。
        val ticks = stat?.substringAfterLast(") ")?.split(' ')?.getOrNull(19)?.toLongOrNull() ?: return null
        return copy(startTime = ticks)
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        snapshot = null
        runCatching {
            worker.execute {
                if (registered) {
                    registered = false
                    runCatching { context.contentResolver.unregisterContentObserver(changes) }.getOrElse(Hooks::log)
                }
            }
        }.getOrElse(Hooks::log)
        worker.shutdown()
    }
}
