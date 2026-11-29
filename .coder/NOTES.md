<!-- coder-scoped-rules -->
## Proje kuralları
- [*] Zero turns and empty steps[] for a routed COMPLEX_ARCHITECT task indicates the agent never executed — verify step execution before marking session complete
- [*] Model escalation chain (gemini-4-hydrogen → deepseek-v4.1-flash-1017 → qwen/qwen3.8-flash) failed to resolve diff errors; upgraded=false confirms escalation did not produce a passing diff
- [*] COMPLEX_ARCHITECT sessions with 0 turns and empty steps[] indicate the agent never executed despite routing; verify step execution before marking session complete
- [*] Model escalation chain (gemini-4-hydrogen → deepseek-v4.1-flash-1017 → qwen/qwen3.8-flash) failed to resolve diff errors; upgraded=false confirms escalation did not produce a passing diff
- [*] COMPLEX_ARCHITECT with nemotron-3-nano-omni-30b-a3b-reasoning as architect produced 0 turns and empty steps[] — the model cannot execute architectural tasks; avoid assigning it to architect role.
- [*] Diff application required 4 model escalations (3 different models) and still had failing blocks; validate diff syntax locally with QuickCheck before each github_apply_diff attempt.
- [*] Branch remained null throughout session; git operations (commit, push, PR) require explicit branch creation via `git checkout -b` before any edits.
- [*] COMPLEX_ARCHITECT sessions with only ["submit_plan"] in steps and zero code modifications indicate the architect planned but never executed — treat as incomplete until a code-modifying step appears.
- [*] nemotron-3.5-lightning as architect produces 0 turns and no execution; avoid assigning it to architect role for COMPLEX_ARCHITECT tasks.
- [*] Session must be finalized with processed=true before ending; otherwise subsequent sessions repeat context-loading errors.
- [*] Refactoring that creates a new file and moves methods from Agent.kt requires reading Agent.kt fully first; SIMPLE_EDIT routing lacks the context to produce a correct diff in one shot.
- [*] QuickCheck must be run on the new AgentRouting.kt and modified Agent.kt before proposing the diff; 3 consecutive diff failures show the patches had syntax or reference errors.
- [*] Case-sensitive filesystem: `Selfhealingladder.kt` (lowercase 'l') and `SelfHealingLadder.kt` (uppercase 'L') are distinct files; delete the wrong-case duplicate before editing the correct one.
- [*] Kotlin suspend function calls on nullable receivers require safe-call (`?.`) or non-null assertion (`!!`); the repair ladder's tier functions return nullable coroutine types that must be handled explicitly.
- [*] Multi-file edits (delete + modify) in a single commit still need a local compile check (`./gradlew :app:compileDebugKotlin`) before pushing to avoid 3+ CI cycles.
- [*] ProofCarryingPatchGate.verifyChanges expects (List<FileChange>, File) parameters — check its signature in proof/ProofCarryingPatchGate.kt before calling
- [*] CommitGuards.kt gates follow a Result<T> returning pattern with sealed error classes; new gates must match this convention
- [*] .coder/invariants.json path is repo-root relative; resolve via repoRoot.resolve(".coder/invariants.json")
- [*] Read target files before creating diffs to avoid 'no files changed' and oscillation errors
- [*] Multi-component memory system (HybridMemoryStore, HybridMemorySearch, SessionMemoryCrystallizer, MemoryInspectorSheet + tests) requires COMPLEX route, not SIMPLE_EDIT
- [*] Preflight failures (5×) indicate model edited files without reading them first — read all target files before each diff batch
- [*] Existing context files (SemanticIndex, RepoDependencyGraph, Turn0ContextPacker, CrossSessionPrefixManager, NotesSync) must be read to understand integration points
- [*] Repair ladder must not escalate to models with 0% CI success rate (qwen/qwen3.8-flash: 0/14); prefer deepseek-v4.1-flash (66% on COMPL…
<!-- /coder-scoped-rules -->