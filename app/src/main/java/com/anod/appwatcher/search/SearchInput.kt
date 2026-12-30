package com.anod.appwatcher.search

import com.anod.appwatcher.github.GitHubRepository
import com.anod.appwatcher.github.isRepositoryInput
import com.anod.appwatcher.github.parseRepositories
import com.anod.appwatcher.utils.playStorePackage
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

    @Serializable
    data class GitHub(val text: String) : Text

    @Serializable
    data class ObtainiumExport(val uri: String) : SearchInput

    @Serializable
    data object UnreadableExport : SearchInput

    companion object {
        fun parse(input: String): Text {
            val text = input.trim()
            if (text.isEmpty()) return Edit("")
            if (isRepositoryInput(text)) return GitHub(text)
            playStorePackage(text)?.let { return PlayStore.Package(it) }
            if ("://" in text) return GitHub(text)
            return PlayStore.Keywords(text)
        }

        fun explicitPlay(input: String): Text {
            val text = input.trim()
            // A bare owner/repo can also be a keyword such as AC/DC. Never override a link or import.
            if (GitHubRepository.parse(text)?.name == text) return PlayStore.Keywords(text)
            return parse(text)
        }

        // Never forward raw Obtainium settings in an intent or navigation key.
        fun forNavigation(input: Text): Text = when (input) {
            is GitHub -> repositories(input.text)
            is Edit -> if (isRepositoryInput(input.text.trim())) repositories(input.text) else input
            is PlayStore -> input
        }

        private fun repositories(text: String) = GitHub(parseRepositories(text).repositories.joinToString("\n") { it.reference })

        fun shared(text: String, title: String): Text = when (val input = parse(text)) {
            is GitHub -> repositories(input.text)
            is PlayStore.Package -> input
            is Edit, is PlayStore.Keywords -> forNavigation(Edit(title.ifBlank { text }))
        }
    }
}