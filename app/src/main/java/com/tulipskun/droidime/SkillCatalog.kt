package com.tulipskun.droidime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Markdown playbooks bundled in assets/skills and exposed through MCP. */
object SkillCatalog {
    data class Skill(
        val name: String,
        val title: String,
        val description: String,
        val asset: String
    )

    private val skills = listOf(
        Skill(
            "honkai-star-rail",
            "Honkai: Star Rail",
            "Safe operating guide for Honkai: Star Rail on Android: first-run downloads, login checks, canvas-style observation and currency safety.",
            "honkai-star-rail.md"
        ),
        Skill(
            "aig",
            "AIG — Assume It's a Game",
            "Playbook for the AIG test game: joystick hold, camera turn, jump/dash thresholds and star collection loop.",
            "aig.md"
        ),
        Skill(
            "general-android",
            "General Android control",
            "Core observe-plan-act-verify workflow, text vs image observation choices, hold gestures and safety rules.",
            "general-android.md"
        )
    )

    fun list(): List<Skill> = skills

    fun find(name: String): Skill? =
        skills.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }

    fun read(context: Context, name: String): String {
        val skill = find(name)
            ?: throw IllegalArgumentException("Unknown skill: $name")
        return context.assets.open("skills/${skill.asset}")
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
    }

    fun resources(): JSONArray = JSONArray().apply {
        skills.forEach { skill ->
            put(
                JSONObject()
                    .put("uri", "droidime://skills/${skill.name}")
                    .put("name", skill.name)
                    .put("title", skill.title)
                    .put("description", skill.description)
                    .put("mimeType", "text/markdown")
            )
        }
    }
}
