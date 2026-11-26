package app.sweepphoto.diagnostics

/**
 * Removes user-identifying source locations from local diagnostics. Photo content never enters
 * these logs; this is the last line of defence for paths, content URIs and filenames.
 */
object DiagnosticsSanitizer {
    private val contentUri = Regex("""(?:content|file)://\S+""")
    private val unixPath = Regex("""(?<!\w)/(?:storage|sdcard|data|mnt|system|proc)/\S+""")
    private val windowsPath = Regex("""[A-Za-z]:\\\S+""")
    private val photoFile = Regex(
        """(?i)\b[^\s/\\]+\.(?:jpg|jpeg|png|heic|heif|webp|dng|cr2|nef|arw|tif|tiff|mp4|mov)\b"""
    )

    fun sanitize(input: String): String = input
        .replace(contentUri, "<uri>")
        .replace(windowsPath, "<path>")
        .replace(unixPath, "<path>")
        .replace(photoFile, "<file>")
        .take(MAX_CHARS)

    private const val MAX_CHARS = 2_000
}
