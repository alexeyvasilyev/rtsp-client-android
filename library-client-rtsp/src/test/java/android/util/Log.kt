package android.util

/** JVM replacement of the android.jar stub for unit tests. Prints to stdout. */
object Log {
    @JvmStatic @JvmOverloads fun v(tag: String?, msg: String?, tr: Throwable? = null) = print("V", tag, msg, tr)
    @JvmStatic @JvmOverloads fun d(tag: String?, msg: String?, tr: Throwable? = null) = print("D", tag, msg, tr)
    @JvmStatic @JvmOverloads fun i(tag: String?, msg: String?, tr: Throwable? = null) = print("I", tag, msg, tr)
    @JvmStatic @JvmOverloads fun w(tag: String?, msg: String?, tr: Throwable? = null) = print("W", tag, msg, tr)
    @JvmStatic fun w(tag: String?, tr: Throwable?) = print("W", tag, "", tr)
    @JvmStatic @JvmOverloads fun e(tag: String?, msg: String?, tr: Throwable? = null) = print("E", tag, msg, tr)

    private fun print(level: String, tag: String?, msg: String?, tr: Throwable?): Int {
        println("$level/$tag: $msg" + (tr?.let { " ($it)" } ?: ""))
        return 0
    }
}
