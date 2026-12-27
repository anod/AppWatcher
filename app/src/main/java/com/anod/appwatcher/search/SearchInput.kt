package com.anod.appwatcher.search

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
            return when (val id = playStorePackage(text)) {
                null -> PlayStore.Keywords(text)
                else -> PlayStore.Package(id)
            }
        }

        // Never forward raw Obtainium settings in an intent or navigation key.
        fun shared(text: String, title: String): Text = when (val input = parse(text)) {
            is GitHub -> GitHub(parseRepositories(input.text).repositories.joinToString("\n") { it.name })
            is PlayStore.Package -> input
            is Edit, is PlayStore.Keywords -> Edit(title.ifBlank { text })
        }
    }
}