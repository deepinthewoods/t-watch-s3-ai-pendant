package dev.twatch.mic.asr

/** Chooses which on-device recognition language to use, given what the recognizer reports. Pure, testable. */
object LanguagePicker {
    sealed interface Choice {
        /** A model for this language is installed. */
        data class Installed(val tag: String) : Choice
        /** Supported but not installed yet; a download must be triggered. */
        data class NeedsDownload(val tag: String) : Choice
        /** The recognizer reported nothing useful (or no match): just try the device language. */
        data class TryAnyway(val tag: String) : Choice
    }

    fun pick(deviceTag: String, installed: List<String>, supported: List<String>, pending: List<String> = emptyList()): Choice {
        find(deviceTag, installed)?.let { return Choice.Installed(it) }
        find(deviceTag, pending)?.let { return Choice.NeedsDownload(it) }
        find(deviceTag, supported)?.let { return Choice.NeedsDownload(it) }
        return Choice.TryAnyway(deviceTag)
    }

    /** Exact (case-insensitive, '_' == '-') match first, then same primary language subtag. */
    private fun find(tag: String, candidates: List<String>): String? {
        val norm = tag.replace('_', '-').lowercase()
        candidates.firstOrNull { it.replace('_', '-').lowercase() == norm }?.let { return it }
        val lang = norm.substringBefore('-')
        return candidates.firstOrNull { it.replace('_', '-').lowercase().substringBefore('-') == lang }
    }
}
