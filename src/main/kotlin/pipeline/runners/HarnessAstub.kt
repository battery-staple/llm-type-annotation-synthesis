package pipeline.runners

import java.io.File

/**
 * Writes harness-owned Checker Framework boundary stubs. Stubs live beside the
 * rendered init script, outside the worktree and outside agent workspaces, so
 * they never appear in a patch and are never readable by an agent.
 */
object HarnessAstub {
    const val FILE_NAME = "boundary.astub"

    fun writeTo(worktreeDir: File, content: String): File {
        val anchor = worktreeDir.absoluteFile.parentFile ?: worktreeDir.absoluteFile
        val dir = anchor.resolve(".pipeline-astubs")
        dir.mkdirs()
        return dir.resolve(FILE_NAME).also { it.writeText(content) }
    }
}
