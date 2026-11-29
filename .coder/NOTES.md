<!-- coder-scoped-rules -->
## Proje kuralları
- [*] Zero turns and empty steps[] for a routed COMPLEX_ARCHITECT task indicates the agent never executed — verify step execution before marking session complete
- [*] Model escalation chain (gemini-4-hydrogen → deepseek-v4.1-flash-1017 → qwen/qwen3.8-flash) failed to resolve diff errors; upgraded=false confirms escalation did not produce a passing diff
- [*] COMPLEX_ARCHITECT sessions with 0 turns and empty steps[] indicate the agent never executed despite routing; verify step execution before marking session complete
- [*] Model escalation chain (gemini-4-hydrogen → deepseek-v4.1-flash-1017 → qwen/qwen3.8-flash) failed to resolve diff errors; upgraded=false confirms escalation did not produce a passing diff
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
- [*] nemotron-3.5-lightning as architect produces 0 turns and no execution; avoid assigning it to architect role for COMPLEX_ARCHITECT tasks.
- [*] Session must be finalized with processed=true before ending; otherwise subsequent sessions repeat context-loading errors.
- [*] Refactoring that creates a new file and moves methods from Agent.kt requires reading Agent.kt fully first; SIMPLE_EDIT routing lacks the context to produce a correct diff in one shot.
- [*] QuickCheck must be run on the new AgentRouting.kt and modified Agent.kt before proposing the diff; 3 consecutive diff failures show the patches had syntax or reference errors.
- [*] Case-sensitive filesystem: `Selfhealingladder.kt` (lowercase 'l') and `SelfHealingLadder.kt` (uppercase 'L') are distinct files; delete the wrong-case duplicate before editing the correct one.
- [*] Kotlin suspend function calls on nullable receivers require safe-call (`?.`) or non-null assertion (`!!`); the repair ladder's tier functions return nullable coroutine types that must be handled explicitly.
- [*] Multi-file edits (delete + modify) in a single commit still need a local compile check (`./gradlew :app:compileDebugKotlin`) before pushing to avoid 3+ CI cycles.
- [*] ProofCarry…
## Zero-error küçük model motoru
- [*] FuzzyPatchRepairEngine: 3 kademeli deterministik onarım (MARKER_REPAIR → LINE_ENDINGS → NEAR_MATCH); çoklu adayda REJECT, LLM çağrısı yok.
- [*] ToolRegistry.replace_lines: satır aralığı yazımı; dengesiz parantez/truncation reddi, tam dosya yeniden yazımını azaltır.
- [*] DeterministicKotlinAutoFixer: 0-token paket yolu uyuşmazlığı düzeltmesi + tek adaylı import ekleme; 2+ aday varsa dokunmaz.
- [*] ReadBeforeWriteGate + Sembol Kartı: okunmamış mevcut dosyaya yazım engellenir; kart paket/ctor/fun imzalarını taşır.
- [*] ErrorScopedContextSlicer: Gradle gürültüsünü atar, hata satırı ±15 pencere (31 satır) verir.
- [*] SkeletonFirstWriter: >100 satır dosyalarda önce iskelet (imzalar), sonra gövde.
- [*] AntiLoopCircuitBreaker: aynı (dosya,hata) 2. tekrarda strateji değiştir/REPLACE_LINES, 3. tekrarda kilitli architect 5 satırlık nudge; freeOnlyMode=true iken FREE_ALT.
- [*] FreeBestOfNVerifier + CrossModelFreeVerifier: N<=3 aday içinden guard+autofix geçen kazanır; yazar modelin ailesinden farklı ücretsiz modelle denetim.
- [*] Settings: freeBestOfN, crossModelFreeAudit, freeFamilies, freeOnlyMode alanları eklendi.
- [*] Kırmızı çizgiler: kilitli architect modeli değişmez; freeOnlyMode=true iken ücretli modele çıkılmaz; ProofCarryingPatchGate kapatılamaz; statik system prompt prefix sabit kalır.
<!-- /coder-scoped-rules -->