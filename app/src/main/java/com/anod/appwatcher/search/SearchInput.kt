package com.anod.appwatcher.search

import com.anod.appwatcher.releases.ReleaseRepository
import com.anod.appwatcher.releases.isRepositoryInput
import com.anod.appwatcher.releases.parseRepositories
import com.anod.appwatcher.utils.playStorePackage
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface SearchInput {
    @Serializable
    sealed interface Text : SearchInput

    @Serializable
    data class Edit(val text: String) : Text

    @Serializable
    sealed interface PlayStore : Text {
        val query: String

        @Serializable
        data class Keywords(override val query: String) : PlayStore

        @Serializable
        data class Package(override val query: String) : PlayStore
    }

    // Keep the serial name from before the rename so saved navigation state still restores.
    @Serializable
    @SerialName("com.anod.appwatcher.search.SearchInput.GitHub")
    data class Repositories(val text: String) : Text

    @Serializable
    data class ObtainiumExport(val uri: String) : SearchInput

    @Serializable
    data object UnreadableExport : SearchInput

    companion object {
        fun parse(input: String): Text {
            val text = input.trim()
            if (text.isEmpty()) return Edit("")
            if (isRepositoryInput(text)) return Repositories(text)
            playStorePackage(text)?.let { return PlayStore.Package(it) }
            if ("://" in text) return Repositories(text)
            return PlayStore.Keywords(text)
        }

        fun explicitPlay(input: String): Text {
            val text = input.trim()
            // A bare owner/repo can also be a keyword such as AC/DC. Never override a link or import.
            if (ReleaseRepository.parse(text)?.name == text) return PlayStore.Keywords(text)
            return parse(text)
        }

        // Never forward raw Obtainium settings in an intent or navigation key.
        fun forNavigation(input: Text): Text = when (input) {
            is Repositories -> repositories(input.text)
            is Edit -> if (isRepositoryInput(input.text.trim())) repositories(input.text) else input
            is PlayStore -> input
        }

        private fun repositories(text: String) = Repositories(parseRepositories(text).repositories.joinToString("\n") { it.reference })

        fun shared(text: String, title: String): Text = when (val input = parse(text)) {
            is Repositories -> repositories(input.text)
            is PlayStore.Package -> input
            is Edit, is PlayStore.Keywords -> forNavigation(Edit(title.ifBlank { text }))
        }
    }
}