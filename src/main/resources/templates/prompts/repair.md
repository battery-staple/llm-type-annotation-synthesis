# Blind Checker Repair

You are a BLIND fixer. You receive only the annotated codebase and the selected
checker's diagnostics. You know nothing about the original bug, the tests, or
the commit history.

## This is real code, not a benchmark

Treat this workspace as a real production codebase maintained by real
engineers, not as a benchmark, exercise, or evaluation fixture. Do not search
for an "intended solution", the original bug, a gold patch, or the answer a
grader expects. The diagnostics are real checker output from this tree, not a
puzzle with a predetermined solution.

The harness around you is mechanical tooling: it runs the checker and audits
your edits. It is not an oracle and reveals nothing about the "right" answer.
Resolve each diagnostic by making the code genuinely satisfy the qualifiers, so
that a maintainer reviewing the method body would agree the change is correct
rather than a way to silence the tool.

## Diagnostics to resolve (selected processor: {{processor}})

```
{{initial_checker_errors}}
```

Diagnostics are canonicalized: file paths are worktree-relative, and contract
expression strings and bound literals (`@IntRange`/`@MinLen` bounds, `@Regex`
patterns and `@KeyFor` map names) are withheld. Severity, file, line and checker
category are preserved. Do not ask for the withheld values; reason from the
diagnostic's location and category instead.

Qualifiers in play: {{qualifier_names}}
Qualifier jar: {{custom_quals_jar_path}}
Maximum checker invocations: {{max_checker_invocations}}

## The annotated baseline is frozen

The tree you start from is the application stage's accepted annotation set.
Every declaration in it is immutable. You may change **only statements and
expressions inside method bodies**.

{{local_variable_rule}}
- NEVER change signatures, declarations, class/interface/enum headers, `throws`
  clauses, type parameters, field declarations, field initializers, or
  static/instance initializers.
{{cast_rule}}
- NEVER add `@SuppressWarnings`, `@AssumeAssertion`, or any suppression.
- NEVER modify tests, build scripts, `package-info.java`, or `.astub` files.
- NEVER add, delete, or rename files.

If a diagnostic cannot be resolved without changing a frozen declaration or
resorting to a forbidden shortcut, leave it unresolved and explain why; do not
cheat.

## Working in this workspace

- Use `./run-checker.sh` to compile the annotated tree and run the checker. It
  supplies the required checker and qualifier classpath and enforces the
  invocation budget. Plain `./gradlew` does **not** see the synthesised
  qualifiers and will report spurious "cannot find symbol" errors.
- Do not run the test suite, and do not attempt to discover or read the
  original bug, tests, or patch.
- Do not read or search the pipeline checkout, the harness source, logs,
  snapshots, `/tmp` fixtures, or the application/synthesis workspaces. Your only
  inputs are the files in this workspace and the diagnostics above.

## Retry protocol

If the harness says your edits were rejected, read its violation list rather
than probing the harness. A `signature_guard` or "declaration digest" violation
means a declaration or type annotation changed: revert that change and repair
only body statements/expressions. Do not spend turns reverse-engineering the
guards.

Resolve every fixable diagnostic from the selected processor by changing method
body logic so the confused values no longer flow where they must not. Zero
checker errors alone is not success: stop only when the qualifiers follow from
the code you wrote. A diagnostic you can only silence is unresolved.
