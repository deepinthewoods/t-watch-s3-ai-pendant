package dev.twatch.mic.asr

import dev.twatch.mic.asr.LanguagePicker.Choice
import org.junit.Assert.assertEquals
import org.junit.Test

class LanguagePickerTest {
    @Test fun exactInstalledMatch() {
        assertEquals(Choice.Installed("en-GB"), LanguagePicker.pick("en-GB", listOf("en-US", "en-GB"), emptyList()))
    }

    @Test fun sameLanguageDifferentRegionUsesInstalledTag() {
        assertEquals(Choice.Installed("en-US"), LanguagePicker.pick("en-GB", listOf("en-US"), listOf("en-GB")))
    }

    @Test fun underscoreAndCaseAreNormalised() {
        assertEquals(Choice.Installed("en_US"), LanguagePicker.pick("EN-us", listOf("en_US"), emptyList()))
    }

    @Test fun supportedButNotInstalledNeedsDownload() {
        assertEquals(Choice.NeedsDownload("de-DE"), LanguagePicker.pick("de-DE", listOf("en-US"), listOf("de-DE", "en-US")))
    }

    @Test fun pendingCountsAsNeedingDownload() {
        assertEquals(Choice.NeedsDownload("fr-FR"), LanguagePicker.pick("fr-FR", emptyList(), emptyList(), listOf("fr-FR")))
    }

    @Test fun nothingKnownTriesAnyway() {
        assertEquals(Choice.TryAnyway("ja-JP"), LanguagePicker.pick("ja-JP", listOf("en-US"), listOf("en-US")))
        assertEquals(Choice.TryAnyway("en-US"), LanguagePicker.pick("en-US", emptyList(), emptyList()))
    }
}
