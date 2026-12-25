package com.vaultflow.shared.model

import kotlin.jvm.JvmInline
import kotlinx.serialization.Serializable

@Serializable
@JvmInline
value class Actor(val value: String) {
    init {
        require(value.isNotBlank()) { "Actor must not be blank" }
    }

    override fun toString(): String = value

    companion object {
        val USER = Actor("user")
        val SYSTEM = Actor("system")

        fun skill(id: String, version: String): Actor = Actor("skill:$id@$version")
        fun rule(id: String): Actor = Actor("rule:$id")
    }
}
