package local.aichat.data

/** 将可编辑文本的长度与服务器的 Unicode 码点计数对齐。 */
internal fun String.fitsTextLimit(limit: Int): Boolean = codePointCount(0, length) <= limit

internal fun String.limitText(limit: Int): String =
    if (fitsTextLimit(limit)) this else substring(0, offsetByCodePoints(0, limit))
