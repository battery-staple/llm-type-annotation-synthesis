package pipeline.runners

import java.io.File

/**
 * Writes harness-owned Checker Framework boundary stubs. Stubs live beside the
 * rendered init script, outside the worktree and outside agent workspaces, so
 * they never appear in a patch and are never readable by an agent.
 *
 * Each worktree gets its own subdirectory under the shared anchor path. Sibling
 * worktrees share that anchor, so one shared stub file would let a later run
 * clobber the bytes an earlier run already hashed into its cache key.
 */
object HarnessAstub {
    const val FILE_NAME = "boundary.astub"

    fun writeTo(worktreeDir: File, content: String): File {
        val absolute = worktreeDir.absoluteFile
        // A worktree with no parent (a filesystem root) has no sibling location
        // for the stub. Falling back to a path inside the worktree would expose
        // it to the agent and to patches, so refuse instead.
        val anchor = requireNotNull(absolute.parentFile) {
            "HarnessAstub: cannot place a stub outside a parentless worktree: $absolute"
        }
        val dir = anchor.resolve(".pipeline-astubs").resolve(absolute.name)
        dir.mkdirs()
        return dir.resolve(FILE_NAME).also { it.writeText(content) }
    }
}
