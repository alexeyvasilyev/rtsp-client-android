package android.text

/** JVM replacement of the android.jar stub for unit tests (same semantics as Android). */
object TextUtils {
    @JvmStatic
    fun isEmpty(str: CharSequence?): Boolean = str.isNullOrEmpty()

    @JvmStatic
    fun split(text: String, expression: String): Array<String> =
        if (text.isEmpty()) emptyArray() else text.split(expression.toRegex()).toTypedArray()
}
