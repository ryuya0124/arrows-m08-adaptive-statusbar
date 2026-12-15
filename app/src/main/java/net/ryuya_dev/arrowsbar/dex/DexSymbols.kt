package net.ryuya_dev.arrowsbar.dex


/** キャッシュには型とシグネチャを含めて保存し、同名オーバーロードを区別する。 */
internal object DexSymbols {
    @Volatile private var symbols = emptyMap<String, String>()

    fun install(values: Collection<Map<String, String>>) {
        symbols = buildMap { values.forEach(::putAll) }
    }

    fun findClass(name: String, initialize: Boolean = false, loader: ClassLoader? = null): Class<*> =
        Class.forName(symbols["class:$name"] ?: name, initialize, loader)

    fun isClock(type: Class<*>) = type.name == symbols["clock_class"]

    private val primitives = listOf(
        Boolean::class.java, Byte::class.java,
        Short::class.java, Char::class.java,
        Int::class.java, Long::class.java,
        Float::class.java, Double::class.java, Void.TYPE,
    ).associateBy { it.name }

    /** DexKit の配列表記を Class.name と同じ形式に変換する。 */
    internal fun jvmTypeName(typeName: String): String {
        var component = typeName
        var dimensions = 0
        while (component.endsWith("[]")) {
            component = component.dropLast(2)
            dimensions++
        }
        if (component == "String") component = String::class.java.name
        if (dimensions == 0) return component
        val descriptor = when (component) {
            "boolean" -> "Z"
            "byte" -> "B"
            "short" -> "S"
            "char" -> "C"
            "int" -> "I"
            "long" -> "J"
            "float" -> "F"
            "double" -> "D"
            "void" -> throw IllegalArgumentException("Invalid void array")
            else -> "L$component;"
        }
        return "[".repeat(dimensions) + descriptor
    }

    internal fun resolveType(typeName: String, loader: ClassLoader?): Class<*> =
        primitives[typeName] ?: Class.forName(jvmTypeName(typeName), false, loader)

    fun iconParameters(loader: ClassLoader?): Array<Class<*>>? {
        val signature = symbols["icon_parameters"] ?: return null
        if (signature.isEmpty()) return emptyArray()
        return runCatching {
            signature.split(',').map {
                resolveType(it, loader).also { type -> require(type != Void.TYPE) }
            }.toTypedArray()
        }.getOrNull()
    }

    fun member(owner: Class<*>, name: String, params: Array<out Class<*>?>? = null): String {
        val suffix = params?.joinToString(",", "(", ")") { it!!.name } ?: ""
        return symbols["${owner.name}#$name$suffix"] ?: name
    }
}

internal fun Class<*>.compatibleDeclaredMethod(name: String, vararg params: Class<*>?) =
    getDeclaredMethod(DexSymbols.member(this, name, params), *params)

internal fun Class<*>.compatibleDeclaredField(name: String) =
    getDeclaredField(DexSymbols.member(this, name))

internal fun Class<*>.compatibleMethod(name: String, vararg params: Class<*>?) =
    getMethod(DexSymbols.member(this, name, params), *params)
