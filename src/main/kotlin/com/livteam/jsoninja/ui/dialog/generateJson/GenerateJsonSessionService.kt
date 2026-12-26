package com.livteam.jsoninja.ui.dialog.generateJson

import com.intellij.openapi.components.Service
import com.livteam.jsoninja.ui.dialog.generateJson.model.JsonGenerationMode
import com.livteam.jsoninja.ui.dialog.generateJson.schema.SchemaDraft

@Service(Service.Level.PROJECT)
class GenerateJsonSessionService {
    var lastGenerationMode: JsonGenerationMode = JsonGenerationMode.RANDOM
        private set

    var lastSchemaDraft: SchemaDraft? = null
        private set

    private var dialogSequence = 0L

    // A newer dialog owns the draft even if the user eventually cancels it.
    fun beginDialog(): Long = ++dialogSequence

    fun isCurrentDialog(sequence: Long): Boolean = sequence == dialogSequence

    fun rememberSession(mode: JsonGenerationMode, schemaDraft: SchemaDraft) {
        lastGenerationMode = mode
        lastSchemaDraft = schemaDraft
    }
}
