package android.util

/**
 * JVM replacement of the android.jar stub for unit tests. Like Android, decode() throws
 * IllegalArgumentException on bad input.
 */
object Base64 {
    const val DEFAULT = 0
    const val NO_PADDING = 1
    const val NO_WRAP = 2

    private val VALID = Regex("[A-Za-z0-9+/=\\r\\n]*")

    @JvmStatic
    fun decode(str: String, flags: Int): ByteArray {
        // The MIME decoder silently skips illegal characters, Android rejects them.
        require(VALID.matches(str)) { "bad base-64" }
        return java.util.Base64.getMimeDecoder().decode(str)
    }

    @JvmStatic
    fun encode(input: ByteArray, flags: Int): ByteArray {
        var encoder = java.util.Base64.getEncoder()
        if (flags and NO_PADDING != 0)
            encoder = encoder.withoutPadding()
        return encoder.encode(input)
    }
}
