<!-- coder-scoped-rules -->
## Proje kuralları
- [*] Zero turns and empty steps[] for a routed COMPLEX_ARCHITECT task indicates the agent never executed — verify step execution before marking session complete
- [*] Model escalation chain (gemini-4-hydrogen → deepseek-v4.1-flash-1017 → qwen/qwen3.8-flash) failed to resolve diff errors; upgraded=false confirms escalation did not produce a passing diff
- [*] COMPLEX_ARCHITECT sessions with 0 turns and empty steps[] indicate the agent never executed despite routing; verify step execution before marking session complete
- [*] Model escalation chain (gemini-4-hydrogen → deepseek-v4.1-flash-1017 → qwen/qwen3.8-flash) failed to resolve diff errors; upgraded=false confirms escalation did not produce a passing diff
- [*] Settings.kt data class and SettingsScreen.kt must stay in sync — new UI fields require corresponding Settings properties with defaults
- [*] QuickCheck.kt gate catches type mismatches and missing params locally; run it before proposing any Kotlin diff
- [*] ChatViewModel.kt references ContractWarning, approve, all — these types must exist in the codebase or be imported; verify type definitions before patching unresolved-reference errors.
- [*] Branch feat/phase-5b-zero-de... carries pre-existing compile errors beyond the reported lines; run QuickCheck.kt on the full branch first to scope the real fix surface.
- [*] COMPLEX_ARCHITECT sessions that emit only ["need_more_info"] steps and zero file edits mean the architect never executed; treat as incomplete until at least one code-modifying step appears.
- [*] Turkish "uygula" + "commit" + "PR" + "release" keywords together indicate a multi-step git workflow requiring COMPLEX_ARCHITECT route, not SIMPLE_EDIT
- [*] Branch was null throughout session — git operations (commit, PR, release) require explicit branch creation before edits
- [*] 95 turns with 3 QuickCheck failures and 4 CI runs but zero successful commits indicates the agent cannot self-recover from type-check gate without architectural context
- [*] LocalRouter misroutes Turkish implementation keywords ("uygula", "devam et") combined with git workflow terms ("commit", "PR", "release") to QUESTION_ONLY instead of COMPLEX_ARCHITECT, leaving 0-turn sessions with empty 
- [*] SessionTraceRecorder logs route='UNKNOWN' while orchestrator logs 'COMPLEX_ARCHITECT' for same session — route normalization mismatch prevents accurate routing statistics
- [*] Branch remains null throughout COMPLEX_ARCHITECT session — git operations (commit, PR, release) require explicit branch creation before any edits
- [*] COMPLEX_ARCHITECT sessions that emit only ["submit_plan"] and zero code-modifying steps mean the architect planned but never executed — treat as incomplete until a file-editing step appears.
- [*] Turkish status-check questions ("yapılıyor mu", "emin misin") route to COMPLEX_ARCHITECT but should route to QUESTION_ONLY; they produce plans without execution.
- [*] COMPLEX_ARCHITECT with nemotron-3-nano-omni-30b-a3b-reasoning as architect produced 0 turns and empty steps[] — the model cannot execute architectural tasks; avoid assigning it to architect role.
- [*] Diff application required 4 model escalations (3 different models) and still had failing blocks; validate diff syntax locally with QuickCheck before each github_apply_diff attempt.
- [*] Branch remained null throughout session; git operations (commit, push, PR) require explicit branch creation via `git checkout -b` before any edits.
- [*] COMPLEX_ARCHITECT sessions with only ["submit_plan"] in steps and zero code modifications indicate the architect planned but never executed — treat as incomplete until a code-modifying step appears.
- [*] nemotron-3.5-lightning as architect produces 0 turns and no execution; avoid assigning it to architect role for COMPLEX_ARCHITECT ta…
<!-- /coder-scoped-rules -->