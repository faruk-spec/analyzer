package com.example.aviatorsignallab.engine

enum class EngineMode(val code: String, val displayName: String) {
    AVIATOR("AVIATOR", "Aviator"),
    COLOUR("COLOUR", "Colour");

    companion object {
        fun fromCode(code: String?): EngineMode =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: COLOUR
    }
}
