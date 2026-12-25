# Vector からのエントリと、プロセス境界で参照される型だけを明示的に保持する。
# マニフェストの各コンポーネントは AAPT が生成する保持規則を使用する。
-repackageclasses 'net.ryuya_dev.arrowsbar.o'
-keep,allowoptimization class net.ryuya_dev.arrowsbar.HookEntry {
    public <init>();
    public void onModuleLoaded(io.github.libxposed.api.XposedModuleInterface$ModuleLoadedParam);
    public void onPackageReady(io.github.libxposed.api.XposedModuleInterface$PackageReadyParam);
    public boolean onHotReloading(io.github.libxposed.api.XposedModuleInterface$HotReloadingParam);
    public void onHotReloaded(io.github.libxposed.api.XposedModuleInterface$HotReloadedParam);
}
-keep,allowoptimization class io.github.libxposed.service.** extends android.os.Binder { *; }
-keep,allowoptimization interface io.github.libxposed.service.** extends android.os.IInterface { *; }
-keep,allowoptimization class io.github.libxposed.service.** implements android.os.Parcelable { *; }
-keepclasseswithmembers,includedescriptorclasses class org.luckypray.dexkit.** { native <methods>; }
-dontwarn io.github.libxposed.api.**
-dontwarn org.luckypray.dexkit.**
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
