# CMSX `0602abad` Gradle settings shape

Recorded from the pinned CMSX mirror at the planning date for the Track A
settings-isolation reproduction test.

- target commit: `0602abad862a29e1233a0b2b2695fe8d8d2b64d1`
- parent commit: `6f147fe8b04ab059c6c22c897424ba4785397e19`

Both commits contain `build.gradle` and `gradlew`, and neither contains
`settings.gradle` nor `settings.gradle.kts`:

```bash
git -C eval-repos/cmsx.git cat-file -e "$COMMIT:build.gradle"
git -C eval-repos/cmsx.git cat-file -e "$COMMIT:gradlew"
git -C eval-repos/cmsx.git cat-file -e "$COMMIT:settings.gradle"       # fails
git -C eval-repos/cmsx.git cat-file -e "$COMMIT:settings.gradle.kts"   # fails
```

Nested under a directory with a `settings.gradle.kts`, the unmodified tree
fails during Gradle settings evaluation with:

```
Project directory '.../ingestion' is not part of the build defined by settings file '.../settings.gradle.kts'. If this is an unrelated build, it must have its own settings file.
```

Adding a pipeline-owned `settings.gradle` stub inside the worktree makes
`./gradlew --offline compileJava --console=plain --no-daemon` succeed while
keeping the worktree as the build's rootDir. The stub is git-ignored, so
`git clean -fdx` deletes it and the build runner must re-create it.
