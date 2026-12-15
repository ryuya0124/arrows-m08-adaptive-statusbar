package net.ryuya_dev.arrowsbar

import android.graphics.Bitmap
import android.graphics.Bitmap.Config
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.SystemClock
import android.view.SurfaceControl
import net.ryuya_dev.arrowsbar.dex.DexSymbols
import net.ryuya_dev.arrowsbar.dex.compatibleMethod
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import kotlin.math.abs

/** ワーカー上でステータスバーの背景だけを取得する。 */
class LayerCapture : AutoCloseable {
    private val cap: Class<*>
    private val builder: Class<*>
    private val operations by lazy {
        BuilderOperations(
            builder.getConstructor(SurfaceControl::class.java),
            builder.compatibleMethod("setChildrenOnly", Boolean::class.javaPrimitiveType),
            builder.compatibleMethod("setSourceCrop", Rect::class.java),
            builder.compatibleMethod("setFrameScale", Float::class.javaPrimitiveType),
            builder.compatibleMethod("setExcludeLayers", Array<SurfaceControl>::class.java),
            protectionPolicy(builder, "setSecureContentPolicy", "setCaptureSecureLayers"),
            protectionPolicy(builder, "setProtectedContentPolicy", "setAllowProtected"),
            builder.compatibleMethod("build"),
        )
    }
    private var captureLayers: Method? = null
    private var shotAccess: ShotAccess? = null
    private var mirror: SurfaceControl? = null
    private var display: Int = -1
    var lastCaptureCostMs: Double = 0.0
        private set

    init {
        cap = try {
            Class.forName("android.window.ScreenCaptureInternal")
        } catch (_: ClassNotFoundException) {
            Class.forName("android.window.ScreenCapture")
        }
        builder = DexSymbols.findClass(cap.name + "\$LayerCaptureArgs\$Builder")
    }

    @Throws(Exception::class)
    fun capture(displayId: Int, crop: Rect, exclude: SurfaceControl?): Bitmap {
        return capture(displayId, crop, arrayOf<SurfaceControl?>(exclude))
    }

    @Throws(Exception::class)
    fun capture(displayId: Int, crop: Rect, excludes: Array<SurfaceControl?>): Bitmap {
        check(excludes.isNotEmpty()) {
            "Missing SystemUI exclusion surface"
        }
        for (surface in excludes) if (surface == null || !surface.isValid())
            throw LayerCapture.UnavailableException()
        if (mirror == null || display != displayId) {
            close()
            val candidate = SurfaceControl::class.java.getConstructor().newInstance()
            try {
                val wm =
                    DexSymbols.findClass("android.view.WindowManagerGlobal")
                        .compatibleMethod("getWindowManagerService")
                        .invoke(null)
                val ok: Boolean =
                    DexSymbols.findClass("android.view.IWindowManager")
                        .compatibleMethod(
                            "mirrorDisplay",
                            Int::class.javaPrimitiveType,
                            SurfaceControl::class.java,
                        )
                        .invoke(wm, displayId, candidate) as Boolean
                check(ok) { "mirrorDisplay denied" }
            } catch (error: Throwable) {
                candidate.release()
                throw error
            }
            mirror = candidate
            display = displayId
            // ミラー生成直後は合成結果に含まれない場合があるため、初回だけ待つ。
            SystemClock.sleep(50)
        }
        val ops = operations
        val b = ops.constructor.newInstance(mirror)
        ops.childrenOnly.invoke(b, false)
        ops.crop.invoke(b, crop)
        ops.scale.invoke(b, .5f)
        ops.excludes.invoke(b, excludes as Any?)
        ops.secure.applyTo(b)
        ops.protectedContent.applyTo(b)
        val args = ops.build.invoke(b)
        val capture = captureLayers ?: cap.compatibleMethod("captureLayers", args.javaClass)
            .also { captureLayers = it }
        val start = SystemClock.elapsedRealtimeNanos()
        try {
            val shot = capture.invoke(null, args) ?: throw UnavailableException()
            val access = shotAccess?.takeIf { it.type === shot.javaClass }
                ?: ShotAccess(shot.javaClass).also { shotAccess = it }
            return access.copyCapture(shot, crop)
        } finally {
            lastCaptureCostMs = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
        }
    }

    private data class BuilderOperations(
        val constructor: Constructor<*>,
        val childrenOnly: Method,
        val crop: Method,
        val scale: Method,
        val excludes: Method,
        val secure: ProtectionPolicy,
        val protectedContent: ProtectionPolicy,
        val build: Method,
    )

    class UnavailableException :
        IllegalStateException("Capture unavailable (secure, protected, or surface transition)")

    class ProtectedContentException : SecurityException("Secure layers")

    override fun close() {
        if (mirror != null) {
            mirror!!.release()
            mirror = null
        }
        display = -1
    }

    internal class ShotAccess(val type: Class<*>) {
        private val getHardwareBuffer = type.compatibleMethod("getHardwareBuffer")
        private val containsSecureLayers = type.compatibleMethod("containsSecureLayers")
        private val asBitmap = type.compatibleMethod("asBitmap")

        fun copyCapture(shot: Any, crop: Rect): Bitmap {
            val buffer = getHardwareBuffer.invoke(shot) as? HardwareBuffer
            // 画面切替中にはバッファを含まない結果が返る場合がある。
            if (buffer == null) throw LayerCapture.UnavailableException()
            try {
                if (containsSecureLayers.invoke(shot) as Boolean)
                    throw LayerCapture.ProtectedContentException()
                val hw = asBitmap.invoke(shot) as? Bitmap
                if (hw == null) throw LayerCapture.UnavailableException()
                try {
                    check(matchesScaledSize(hw.width, hw.height, crop.width(), crop.height())) {
                        "Crop was ignored"
                    }
                    val copy = hw.copy(Config.ARGB_8888, false)
                    if (copy == null) throw LayerCapture.UnavailableException()
                    return copy
                } finally {
                    hw.recycle()
                }
            } finally {
                buffer.close()
            }
        }
    }
}

/** 縮小時の端数処理による差だけを許容する。 */
internal fun matchesScaledSize(
    actualWidth: Int,
    actualHeight: Int,
    cropWidth: Int,
    cropHeight: Int,
    scale: Float = 0.5f,
): Boolean =
    actualWidth > 0 && actualHeight > 0 && cropWidth > 0 && cropHeight > 0 &&
        abs(actualWidth - (cropWidth * scale).toInt()) <= 1 &&
        abs(actualHeight - (cropHeight * scale).toInt()) <= 1

/** 実際の縮小率で左上は切り捨て、右下は切り上げて端の画素も含める。 */
internal fun scaledSampleEdge(offset: Int, cropSize: Int, actualSize: Int, roundUp: Boolean): Int {
    val numerator = offset.toLong() * actualSize + if (roundUp) cropSize - 1 else 0
    return (numerator / cropSize).coerceIn(0L, actualSize.toLong()).toInt()
}

/** 保護対象を除外できないビルダーでは取得自体を行わない。 */
internal class ProtectionPolicy(private val method: Method, private val argument: Any) {
    fun applyTo(builder: Any) { method.invoke(builder, argument) }
}

internal fun protectionPolicy(type: Class<*>, policy: String, flag: String): ProtectionPolicy =
    try {
        ProtectionPolicy(type.getMethod(policy, Integer.TYPE), 2)
    } catch (_: NoSuchMethodException) {
        ProtectionPolicy(type.getMethod(flag, java.lang.Boolean.TYPE), false)
    }
