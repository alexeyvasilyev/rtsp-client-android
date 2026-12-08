package android.util

/** JVM replacement of the android.jar stub for unit tests. */
data class Pair<F, S>(@JvmField val first: F, @JvmField val second: S) {
    companion object {
        @JvmStatic
        fun <A, B> create(a: A, b: B): Pair<A, B> = Pair(a, b)
    }
}
