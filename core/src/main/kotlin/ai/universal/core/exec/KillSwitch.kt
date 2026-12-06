// Copyright (c) 2026 Joshua Almeida
package ai.universal.core.exec

import java.io.File

/**
 * The single global off switch. Autonomous mode is ON unless [flagFile] exists.
 * Creating the file (from the settings toggle, adb, or a file manager) stops every
 * seed and every model action before its next step.
 */
class KillSwitch(val flagFile: File) {
    val autonomous: Boolean get() = !flagFile.exists()

    fun setAutonomous(on: Boolean) {
        if (on) flagFile.delete() else {
            flagFile.parentFile?.mkdirs()
            flagFile.writeText("Autonomous execution disabled at ${java.time.Instant.now()}\n")
        }
    }
}

class HaltedException : RuntimeException("autonomous execution is switched off (kill switch)")
