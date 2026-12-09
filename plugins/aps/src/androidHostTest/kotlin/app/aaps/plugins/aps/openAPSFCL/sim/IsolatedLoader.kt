package app.aaps.plugins.aps.openAPSFCL.sim

/**
 * Class loader that gives every run of the FCL algorithm its own copy of the classes.
 *
 * The algorithm keeps about 80 top-level variables that no test can reset. One run would leak into the next.
 * When each run loads its own copy of the classes, those variables start fresh every time. No production
 * code has to change for that.
 *
 * Classes whose name starts with [prefix] are defined again from the same bytes. Everything else (Android
 * stubs, Mockito, Joda, Kotlin) comes from the parent, so it is shared.
 */
class IsolatedLoader(
    parent: ClassLoader,
    private val prefix: String
) : ClassLoader(parent) {

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        synchronized(this) {
            if (!name.startsWith(prefix)) return super.loadClass(name, resolve)
            val loaded = findLoadedClass(name) ?: findClass(name)
            if (resolve) resolveClass(loaded)
            return loaded
        }
    }

    override fun findClass(name: String): Class<*> {
        val path = name.replace('.', '/') + ".class"
        val bytes = parent.getResourceAsStream(path)?.use { it.readBytes() }
            ?: throw ClassNotFoundException(name)
        return defineClass(name, bytes, 0, bytes.size)
    }
}
