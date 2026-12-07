package com.actionanand.ar.dropboxsync

/** Include the previous filename convention during an in-place rename of the same managed dataset. */
data class PreviousBackupNaming(val prefix: String, val extension: String) {
    init {
        require(prefix.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")))
        require(extension.matches(Regex("[A-Za-z0-9]{1,16}")))
    }

    internal fun matches(name: String) = name.equals("$prefix.$extension", ignoreCase = true) ||
        (name.startsWith("$prefix-", ignoreCase = true) && name.endsWith(".$extension", ignoreCase = true))
}
