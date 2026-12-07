package com.util.imebackfix

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * ColorOS Global Search (com.oppo.quicksearchbox): Enter launches the top result (iOS Spotlight
 * style), and when nothing on the phone matches, Enter opens a Google search in Chrome.
 *
 * The app is R8-obfuscated and the names move between versions, so the hooks are described per
 * version in [Names]. Detected by which top-result feature class exists:
 *  - 16.x (until 2026-11): package `Pk`, SearchBar.r0, ShelfSearchViewModel.z1/D0/Z0
 *  - 17.3.1 (2026-11-30): package `jn`, widget.r.e0, ShelfSearchViewModel.O1/O0/p1
 * Anchors to find them again: strings "TopResult.ImeAction" (dispatch) and
 * "NOT post SearchBar livedata" (post) in ShelfSearchViewModel; setOnEditorActionListener in the bar.
 */
object QuickSearchBoxHook {

    private const val TAG = "BackFix"
    private const val ACTIVITY = "com.oplus.globalsearch.ui.SearchActivity"
    private const val VIEW_MODEL = "com.oplus.globalsearch.ui.viewmodel.ShelfSearchViewModel"
    private const val CONFIG = "com.oplus.globalsearch.assist.TrackingConfigManager"

    private class Names(
        val featureClass: String,      // TopResultFeature: gdb() = Enter wired, gdc() = top result computed
        val bestResultConfig: String,  // TrackingConfigManager getter of the best-result level
        val postMethod: String,        // ShelfSearchViewModel: posts the top result if gdb()
        val liveDataGetter: String,    // ShelfSearchViewModel: LiveData of the top result
        val dispatchMethod: String,    // ShelfSearchViewModel: Enter -> launch, with a key check
        val dispatchClass: String,     // static gdb(context/activity, payload) = the real launch
        val searchBar: String,         // search bar view with the Enter handler
        val enterMethod: String,       // its Enter handler
        val listenerType: String,      // best-match listener interface, gda() = launch top result
    )

    private val V17 = Names(
        "jn.gdt", "gdv", "O1", "O0", "p1", "jn.b",
        "com.oplus.globalsearch.ui.widget.r", "e0", "com.oplus.globalsearch.ui.widget.gdc\$gdc",
    )
    private val V16 = Names(
        "Pk.gdt", "gdl", "z1", "D0", "Z0", "Pk.b",
        "com.oplus.globalsearch.ui.widget.SearchBar", "r0", "com.oplus.globalsearch.ui.widget.gdb.gdc",
    )

    @Volatile private var bestMatchListenerField: java.lang.reflect.Field? = null

    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        val n = when {
            XposedHelpers.findClassIfExists(V17.featureClass, cl) != null -> V17
            XposedHelpers.findClassIfExists(V16.featureClass, cl) != null -> V16
            else -> null
        }
        XposedBridge.log("$TAG: quicksearchbox names = ${n?.featureClass ?: "unknown"}")
        if (n != null) {
            hookFeatureFlags(cl, n)
            hookBestResultConfig(cl, n)
            hookTopResultPost(cl, n)
            hookSearchBarEnter(cl, n)
            hookTopResultDispatch(cl, n)
        }
        hookClearOnResume(cl)
        hookFinishOnUserLeave()
    }

    /** Leaving an app launched from search (back/home) must not surface the stale search screen. */
    private fun hookFinishOnUserLeave() {
        try {
            XposedBridge.hookAllMethods(Activity::class.java, "onUserLeaveHint", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    if (activity.javaClass.name != ACTIVITY) return
                    try {
                        if (!activity.isFinishing) activity.finish()
                    } catch (t: Throwable) {
                        XposedBridge.log("$TAG: finish-on-user-leave failed: ${Log.getStackTraceString(t)}")
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: failed to hook onUserLeaveHint: ${t.message}")
        }
    }

    /** The no-argument method returning the query EditText (16.x: gdk(), 17.x: gdg()), found by type. */
    private fun editTextGetter(start: Class<*>): java.lang.reflect.Method? {
        var c: Class<*>? = start
        while (c != null && c != Activity::class.java) {
            for (m in c.declaredMethods) {
                if (m.parameterTypes.isEmpty() && EditText::class.java.isAssignableFrom(m.returnType)) {
                    m.isAccessible = true
                    return m
                }
            }
            c = c.superclass
        }
        return null
    }

    /** The search Activity is reused between openings: start every opening from an empty field. */
    private fun hookClearOnResume(cl: ClassLoader) {
        try {
            val activityClass = XposedHelpers.findClass(ACTIVITY, cl)
            val getter = editTextGetter(activityClass)
            if (getter == null) {
                XposedBridge.log("$TAG: no EditText getter on SearchActivity, clear-on-resume off")
                return
            }
            XposedBridge.hookAllMethods(activityClass, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val editText = getter.invoke(param.thisObject) as? EditText
                        if (editText != null && !editText.text.isNullOrEmpty()) editText.setText("")
                    } catch (t: Throwable) {
                        XposedBridge.log("$TAG: clear-on-resume failed: ${Log.getStackTraceString(t)}")
                    }
                }
            })
            XposedBridge.log("$TAG: hooked SearchActivity.onResume for clear via ${getter.name}")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: failed to hook SearchActivity.onResume: ${t.message}")
        }
    }

    /**
     * TopResultFeature: gdb() wires the top result to Enter (remote rollout flag, off here; also off
     * on foldables), gdc() computes a top result at all (off with "Local App Display Horizontally").
     */
    private fun hookFeatureFlags(cl: ClassLoader, n: Names) {
        val featureClass = XposedHelpers.findClassIfExists(n.featureClass, cl) ?: return
        for (name in listOf("gdb", "gdc")) {
            try {
                XposedBridge.hookAllMethods(featureClass, name, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.result = true
                    }
                })
                XposedBridge.log("$TAG: hooked ${n.featureClass}.$name feature flag")
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: failed to hook ${n.featureClass}.$name: ${t.message}")
            }
        }
    }

    /** The best-result level from OPPO's cloud config (null right after boot): force level 2. */
    private fun hookBestResultConfig(cl: ClassLoader, n: Names) {
        try {
            XposedBridge.hookAllMethods(XposedHelpers.findClass(CONFIG, cl), n.bestResultConfig, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.result = 2
                }
            })
            XposedBridge.log("$TAG: hooked TrackingConfigManager.${n.bestResultConfig} (best result feature = 2)")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: failed to hook TrackingConfigManager.${n.bestResultConfig}: ${t.message}")
        }
    }

    /** The post is guarded by the small static flag that ART may inline: post the top result ourselves. */
    private fun hookTopResultPost(cl: ClassLoader, n: Names) {
        try {
            XposedBridge.hookAllMethods(XposedHelpers.findClass(VIEW_MODEL, cl), n.postMethod, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        val liveData = XposedHelpers.callMethod(param.thisObject, n.liveDataGetter)
                        XposedHelpers.callMethod(liveData, "gdo", param.args.getOrNull(0))
                        param.result = null
                    } catch (t: Throwable) {
                        XposedBridge.log("$TAG: ${n.postMethod} override failed: ${Log.getStackTraceString(t)}")
                    }
                }
            })
            XposedBridge.log("$TAG: hooked ShelfSearchViewModel.${n.postMethod}")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: failed to hook ShelfSearchViewModel.${n.postMethod}: ${t.message}")
        }
    }

    /** Walks up the class hierarchy looking for the (single) field whose type is [typeClass]. */
    private fun findFieldByType(startClass: Class<*>, typeClass: Class<*>): java.lang.reflect.Field? {
        var current: Class<*>? = startClass
        while (current != null) {
            for (field in current.declaredFields) {
                if (typeClass.isAssignableFrom(field.type)) {
                    field.isAccessible = true
                    return field
                }
            }
            current = current.superclass
        }
        return null
    }

    /**
     * Enter in the search field: launch the top result whatever the bar's internal state is; if
     * there is none (nothing on the phone matches), search Google in Chrome, as it used to.
     */
    private fun hookSearchBarEnter(cl: ClassLoader, n: Names) {
        try {
            val searchBarClass = XposedHelpers.findClass(n.searchBar, cl)
            val listenerInterface = XposedHelpers.findClass(n.listenerType, cl)
            XposedBridge.hookAllMethods(searchBarClass, n.enterMethod, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        val bar = param.thisObject as View
                        val query = ((param.args.getOrNull(0) as? TextView)?.text ?: "").toString().trim()
                        if (query.isEmpty()) return     // empty field: the app's own handling
                        val field = bestMatchListenerField
                            ?: findFieldByType(bar.javaClass, listenerInterface)?.also { bestMatchListenerField = it }
                        val listener = field?.get(bar)
                        val launched = listener != null && XposedHelpers.callMethod(listener, "gda") == true
                        XposedBridge.log("$TAG: Enter: top result launched=$launched")
                        if (launched || webSearch(bar.context, query)) param.result = true
                    } catch (t: Throwable) {
                        XposedBridge.log("$TAG: ${n.enterMethod} override failed: ${Log.getStackTraceString(t)}")
                    }
                }
            })
            XposedBridge.log("$TAG: hooked ${n.searchBar}.${n.enterMethod}")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: failed to hook ${n.searchBar}.${n.enterMethod}: ${t.message}")
        }
    }

    private fun webSearch(context: Context, query: String): Boolean {
        val uri = Uri.parse("https://www.google.com/search?q=" + Uri.encode(query))
        for (pkg in listOf("com.android.chrome", null)) {
            try {
                val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (pkg != null) intent.setPackage(pkg)
                context.startActivity(intent)
                return true
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: web search via ${pkg ?: "default browser"} failed: ${t.message}")
            }
        }
        return false
    }

    /** The launch also checks that the payload's cached key still equals the query (debounce): skip it. */
    private fun hookTopResultDispatch(cl: ClassLoader, n: Names) {
        try {
            XposedBridge.hookAllMethods(XposedHelpers.findClass(VIEW_MODEL, cl), n.dispatchMethod, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        // 17.x: p1(Activity, payload); 16.x: Z0(payload) with the context from l()
                        val payload = param.args.lastOrNull()
                        if (payload == null) {
                            param.result = false
                            return
                        }
                        val context = if (param.args.size >= 2) param.args[0]
                        else XposedHelpers.callMethod(param.thisObject, "l")
                        val dispatchClass = XposedHelpers.findClass(n.dispatchClass, cl)
                        param.result = XposedHelpers.callStaticMethod(dispatchClass, "gdb", context, payload)
                    } catch (t: Throwable) {
                        XposedBridge.log("$TAG: ${n.dispatchMethod} override failed: ${Log.getStackTraceString(t)}")
                    }
                }
            })
            XposedBridge.log("$TAG: hooked ShelfSearchViewModel.${n.dispatchMethod}")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: failed to hook ShelfSearchViewModel.${n.dispatchMethod}: ${t.message}")
        }
    }
}
