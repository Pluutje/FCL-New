package app.aaps.plugins.aps.openAPSFCL.sim

import java.lang.reflect.InvocationTargetException

/**
 * Starts one closed loop run with a fresh copy of the algorithm classes, so no variable of an earlier run is left over.
 * Runs on the side of the test, the algorithm itself runs inside [IsolatedLoader].
 */
internal object FclSimRunner {

    fun closedLoop(
        testClassLoader: ClassLoader,
        log: String,
        settings: String,
        out: String,
        isfScale: Double,
        mealScale: Double,
        useAlgorithm: Boolean,
        overrides: String = "",
        freezeLearners: Boolean = false,
        windowSpec: String = ""
    ): String {
        val loader = IsolatedLoader(testClassLoader, "app.aaps.plugins.aps.")
        val loop = loader.loadClass("app.aaps.plugins.aps.openAPSFCL.sim.FclSimLoop")
        val method = loop.getMethod(
            "closedLoop", String::class.java, String::class.java, String::class.java,
            Double::class.javaPrimitiveType, Double::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            String::class.java, Boolean::class.javaPrimitiveType, String::class.java
        )
        return try {
            method.invoke(null, log, settings, out, isfScale, mealScale, useAlgorithm, overrides, freezeLearners, windowSpec) as String
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }
}
