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

    fun iconParameters(loader: ClassLoader?): Array<Class<*>>? =
        symbols["icon_parameters"]?.split(',')?.map { Class.forName(it, false, loader) }?.toTypedArray()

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
