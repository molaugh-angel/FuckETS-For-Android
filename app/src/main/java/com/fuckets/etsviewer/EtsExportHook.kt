package com.fuckets.etsviewer

import android.app.Activity
import android.app.Application
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * LSPosed entry point. This class is loaded only into com.ets100.secondary.
 *
 * The export has to run in that process because its AndroidKeyStore key is
 * bound to the target application's UID and signing identity.
 */
class EtsExportHook : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != TARGET_PACKAGE) return

        XposedBridge.log("ETSViewerExporter: hooking ${lpparam.packageName}")

        hookApplicationCreated(lpparam.classLoader)
        hookActivityResumed(lpparam.classLoader)
    }

    private fun hookApplicationCreated(classLoader: ClassLoader) {
        try {
            val instrumentation = XposedHelpers.findClass(
                "android.app.Instrumentation",
                classLoader,
            )
            XposedBridge.hookAllMethods(
                instrumentation,
                "callApplicationOnCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val application = param.args.firstOrNull() as? Application ?: return
                        if (application.packageName != TARGET_PACKAGE) return
                        EtsPaperExporter.requestExport(application, classLoader)
                    }
                },
            )
        } catch (error: Throwable) {
            XposedBridge.log("ETSViewerExporter: Application hook failed: $error")
        }
    }

    private fun hookActivityResumed(classLoader: ClassLoader) {
        try {
            val activity = XposedHelpers.findClass("android.app.Activity", classLoader)
            XposedBridge.hookAllMethods(
                activity,
                "onResume",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val current = param.thisObject as? Activity ?: return
                        val application = current.application
                        if (application.packageName != TARGET_PACKAGE) return
                        EtsPaperExporter.requestExport(application, classLoader)
                    }
                },
            )
        } catch (error: Throwable) {
            XposedBridge.log("ETSViewerExporter: Activity hook failed: $error")
        }
    }

    private companion object {
        const val TARGET_PACKAGE = "com.ets100.secondary"
    }
}
