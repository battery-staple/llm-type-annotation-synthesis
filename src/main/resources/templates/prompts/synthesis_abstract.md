# Bug-Class Abstraction

Read the production diff below and distill ONLY the abstract, repository-agnostic
bug-class invariant in 2 to 5 concise sentences. Write the result to
`bug_abstraction.md` in the current working directory.

## Bug context

- Benchmark: {{benchmark_id}}
- Fixed commit: {{commit_hash}} (parent {{parent_hash}})
- Description: {{description}}

## Production diff (parent vs fixed commit, production paths only)

```diff
{{commit_diff}}
```

## Rules

- Do NOT name any concrete repository class, method, variable, field, file, or package.
- Do NOT include specific method signatures, parameter counts, or incidental helper
  mechanics from surrounding lines of the diff.
- Generalize to the full bug class:
  1. What two (or more) semantic domains, roles, or states were conflated?
  2. What broad category of operations requires which role/state?
  3. What broad category of boundaries, checks, or conversions legitimizes a value?
- Write ONLY the concise 2–5 sentence abstract bug-class invariant to `bug_abstraction.md`
  in the current working directory.
- Do not read `.git`, do not run `git log`, and do not look for test files or patches.
- Do not spawn subagents or delegate to another agent.
