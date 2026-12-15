package net.ryuya_dev.arrowsbar.dex

import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import net.ryuya_dev.arrowsbar.BuildConfig
import org.luckypray.dexkit.DexKitBridge

/**
 * 機能別 DexKit 解析および永続キャッシュを管理するヘルパー。
 *
 * ホストプロセス（SystemUI または FjHome）の DE ストレージ専用ディレクトリへプロセス別キャッシュを
 * 原子書込で永続化し、2 回目以降の起動では DexKit を起動せずにバインディングを復元する。
 * OS・SDK・ホスト APK・split APK・モジュールバージョンのいずれかが更新されると自動的に再解析される。
 */
object DexFeatureCache {
    private const val CACHE_SCHEMA_VERSION = 2
    private const val MAX_CACHE_ENTRIES = 24
    private const val STATE_READY = "ready"
    private const val STATE_MISSING = "missing"

    @Volatile private var moduleInfo: ApplicationInfo? = null
    @Volatile private var nativeLoaded = false
    private val memoryCache = ConcurrentHashMap<String, CachedEntry>()

    /** キャッシュされた解析結果。 */
    data class CachedEntry(
        val ready: Boolean,
        val bindings: Map<String, String>,
    )

    /** 解析対象 APK とストレージ情報。 */
    data class TargetInfo(
        val apkPath: String?,
        val deviceProtectedDataDir: String?,
        val processName: String?,
        val hostVersionCode: Long = 0L,
        val splitSourceDirs: List<String> = emptyList(),
    )

    /** モジュール APK 情報を登録し、ホストプロセス内から `libdexkit.so` を安全にロード可能にする。 */
    fun configureModule(info: ApplicationInfo?) {
        moduleInfo = info
    }

    /**
     * キャッシュからのみ高速にバインディングを読み取る（DexKit 解析は一切実行しない）。
     * メインスレッドをブロックせず起動時フック適用を行うために利用する。
     */
    fun readCachedFeature(featureId: String, target: TargetInfo): CachedEntry? {
        val apk = target.apkPath?.let(::File)?.takeIf { it.isFile && it.canRead() } ?: return null
        val key = buildCacheKey(featureId, apk, target)
        memoryCache[key]?.let { return it }
        val cacheFile = appCacheFile(target) ?: return null
        return readDiskEntry(cacheFile, key)?.also { memoryCache[key] = it }
    }

    /**
     * 複数機能のキャッシュミス分を 1 つの [DexKitBridge] でまとめて解析・永続化する
     * （バックグラウンドスレッドからの呼び出し専用）。
     * 一時例外が発生した機能には負キャッシュを書込まず次回再試行を許可する。
     */
    @Synchronized
    fun resolveFeaturesBatch(
        scanners: Map<String, (DexKitBridge) -> Map<String, String>?>,
        target: TargetInfo,
        current: () -> Boolean,
    ): Map<String, Map<String, String>> {
        check(android.os.Looper.myLooper() !== android.os.Looper.getMainLooper())
        val resolved = LinkedHashMap<String, Map<String, String>>()
        if (!current() || scanners.isEmpty()) return resolved

        val apk = target.apkPath?.let(::File)?.takeIf { it.isFile && it.canRead() }
        if (apk == null) {
            Log.w("ArrowsBarDex", "DEXKIT_APK_UNREADABLE path=${target.apkPath}")
            return resolved
        }

        val cacheFile = appCacheFile(target)
        val cacheKeys = LinkedHashMap<String, String>()
        val missedFeatures = ArrayList<String>()

        for (featureId in scanners.keys) {
            val key = buildCacheKey(featureId, apk, target)
            cacheKeys[featureId] = key

            val cached =
                memoryCache[key]
                    ?: cacheFile?.let { readDiskEntry(it, key) }?.also { memoryCache[key] = it }

            if (cached != null) {
                if (cached.ready) {
                    resolved[featureId] = cached.bindings
                }
            } else {
                missedFeatures += featureId
            }
        }

        if (!current() || missedFeatures.isEmpty()) return resolved

        runCatching { ensureNativeLoaded() }
            .onFailure { error ->
                Log.e("ArrowsBarDex", "DEXKIT_NATIVE_LOAD_FAILED", error)
                return resolved
            }

        val newDiskEntries = LinkedHashMap<String, CachedEntry>()
        runCatching {
                DexKitBridge.create(apk.path).use { bridge ->
                    bridge.setThreadNum(2)
                    for (featureId in missedFeatures) {
                        if (!current()) break
                        val scanner = scanners[featureId] ?: continue
                        val key = cacheKeys[featureId] ?: continue
                        runCatching { scanner(bridge) }
                            .onSuccess { found ->
                                if (!current()) return@onSuccess
                                if (!found.isNullOrEmpty()) {
                                    val entry = CachedEntry(ready = true, bindings = found.toMap())
                                    memoryCache[key] = entry
                                    newDiskEntries[key] = entry
                                    resolved[featureId] = entry.bindings
                                } else {
                                    // 正常完了して未検出だった場合のみ負キャッシュを保存
                                    val missing =
                                        CachedEntry(ready = false, bindings = emptyMap())
                                    memoryCache[key] = missing
                                    newDiskEntries[key] = missing
                                }
                            }
                            .onFailure { scanError ->
                                // 一時例外時は負キャッシュを保存せず次回再試行を許可
                                Log.w(
                                    "ArrowsBarDex",
                                    "DEXKIT_SCAN_ERROR feature=$featureId",
                                    scanError,
                                )
                            }
                    }
                }
            }
            .onFailure { bridgeError ->
                Log.e("ArrowsBarDex", "DEXKIT_BRIDGE_FAILED apk=${apk.path}", bridgeError)
            }

        if (current() && cacheFile != null && newDiskEntries.isNotEmpty()) {
            writeDiskEntries(cacheFile, newDiskEntries)
        }

        return resolved
    }

    /**
     * `libdexkit.so` を 3 段フォールバックでロードする。
     * 1. `nativeLibraryDir/libdexkit.so`
     * 2. `sourceDir!/lib/<abi>/libdexkit.so`（APK 内 STORED 非圧縮エントリ）
     * 3. `System.loadLibrary("dexkit")`
     */
    @Synchronized
    private fun ensureNativeLoaded() {
        if (nativeLoaded) return
        val info = moduleInfo
        val abis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS

        val extracted =
            info?.nativeLibraryDir
                ?.takeIf { it.isNotBlank() }
                ?.let { File(it, "libdexkit.so") }
                ?.takeIf { it.isFile }
        if (extracted != null && runCatching { System.load(extracted.absolutePath) }.isSuccess) {
            nativeLoaded = true
            return
        }

        val sourceDir = info?.sourceDir?.takeIf { it.isNotBlank() }
        if (sourceDir != null) {
            val apk = File(sourceDir)
            if (apk.isFile) {
                val storedEntry = findStoredNativeEntry(apk, abis)
                if (storedEntry != null && runCatching { System.load("$sourceDir!/$storedEntry") }.isSuccess) {
                    nativeLoaded = true
                    return
                }
            }
        }

        System.loadLibrary("dexkit")
        nativeLoaded = true
    }

    private fun findStoredNativeEntry(apk: File, abis: Array<String>): String? =
        runCatching {
                ZipFile(apk).use { zip ->
                    abis.map { "lib/$it/libdexkit.so" }.firstOrNull { entryName ->
                        zip.getEntry(entryName)?.method == ZipEntry.STORED
                    }
                }
            }
            .onFailure { error ->
                Log.w("ArrowsBarDex", "DEXKIT_ZIP_INSPECT_FAILED apk=${apk.path}", error)
            }
            .getOrNull()

    private fun appCacheFile(target: TargetInfo): File? {
        val base = target.deviceProtectedDataDir ?: return null
        val dir = File(base, "files/arrowsbar")
        val sanitized = target.processName.orEmpty().replace(Regex("[^a-zA-Z0-9_.-]"), "_")
        return File(dir, "dexkit_$sanitized.properties")
    }

    private fun buildCacheKey(featureId: String, apk: File, target: TargetInfo): String {
        val fingerprint = runCatching { Build.FINGERPRINT }.getOrNull().orEmpty()
        val splitSig =
            target.splitSourceDirs
                .filter { it.isNotBlank() }
                .sorted()
                .joinToString(",") { path ->
                    val file = File(path)
                    if (file.isFile) "$path:${file.length()}:${file.lastModified()}" else path
                }
        return "$featureId|$CACHE_SCHEMA_VERSION|${BuildConfig.VERSION_CODE}|$fingerprint|${Build.VERSION.SDK_INT}|${target.hostVersionCode}|${apk.path}|${apk.length()}|${apk.lastModified()}|$splitSig"
    }

    private fun encodeEntry(entry: CachedEntry): String = buildString {
        append(if (entry.ready) STATE_READY else STATE_MISSING)
        for ((k, v) in entry.bindings) {
            append('\n').append(k).append('=').append(v)
        }
    }

    private fun decodeEntry(raw: String?): CachedEntry? {
        if (raw.isNullOrEmpty()) return null
        val lines = raw.split('\n')
        val state = lines.firstOrNull()?.takeIf { it == STATE_READY || it == STATE_MISSING } ?: return null
        val bindings = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val sep = line.indexOf('=')
            if (sep <= 0) continue
            bindings[line.substring(0, sep)] = line.substring(sep + 1)
        }
        return CachedEntry(ready = state == STATE_READY, bindings = bindings)
    }

    private fun readDiskEntry(cacheFile: File, key: String): CachedEntry? {
        if (!cacheFile.isFile) return null
        return runCatching {
                val props = Properties()
                FileInputStream(cacheFile).use { props.load(it) }
                decodeEntry(props.getProperty(key))
            }
            .onFailure { error ->
                Log.w("ArrowsBarDex", "DEXKIT_CACHE_READ_FAILED file=${cacheFile.path}", error)
            }
            .getOrNull()
    }

    private fun writeDiskEntries(cacheFile: File, newEntries: Map<String, CachedEntry>) {
        val parent = cacheFile.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) return
        val lockFile = File(parent, "${cacheFile.name}.lock")
        runCatching {
                FileOutputStream(lockFile).use { lockStream ->
                    val lock = runCatching { lockStream.channel.lock() }.getOrNull()
                    try {
                        val props = Properties()
                        if (cacheFile.isFile) {
                            runCatching { FileInputStream(cacheFile).use { props.load(it) } }
                        }
                        if (props.size + newEntries.size > MAX_CACHE_ENTRIES) {
                            props.clear()
                        }
                        for ((k, v) in newEntries) {
                            props.setProperty(k, encodeEntry(v))
                        }
                        val tempFile = File(parent, "${cacheFile.name}.${System.nanoTime()}.tmp")
                        try {
                            FileOutputStream(tempFile).use { fos ->
                                props.store(fos, "ArrowsBar DexKit Cache")
                                fos.flush()
                                fos.fd.sync()
                            }
                            check(tempFile.renameTo(cacheFile)) { "Cache replacement failed" }
                        } finally {
                            tempFile.delete()
                        }
                    } finally {
                        runCatching { lock?.release() }
                    }
                }
            }
            .onFailure { error ->
                Log.w("ArrowsBarDex", "DEXKIT_CACHE_WRITE_FAILED file=${cacheFile.path}", error)
            }
    }
}
