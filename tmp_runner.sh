#!/usr/bin/env bash
set -e
python3 - <<'EOF'
import re
p = 'build.gradle.kts'
s = open(p).read()
s = re.sub(r"\n// TMP_RUNNER_TASK_BEGIN.*?// TMP_RUNNER_TASK_END\n", "\n", s, flags=re.S)
open(p, 'w').write(s)
EOF
grep -c tmpRunner build.gradle.kts && { echo "TEMP_TASK_STILL_PRESENT"; exit 1; } || true
rm -f tmp_build.sh tmp_build.log tmp_build.pid
git rev-parse -q --verify MERGE_HEAD || { echo "NO_MERGE_HEAD_ABORT"; exit 1; }
git add -A
echo "--- staged ---"
git status --porcelain=v1
git commit -m "Merge origin/ccr-cb1cf617-73w6ci: PR #75 stres cilası düzeltmelerini core ExecutionWatchdog ile uzlaştır

- ExecutionWatchdog app'tan core'a taşındı; ARCHITECT_HANDOFF_GRACE_MS (+180 sn tek seferlik nefes payı) core'a aktarıldı
- ExecutionWatchdogCoreTest'e nefes payı testi eklendi; StressTestPolishWiringTest yeni core yolunu izliyor
- PersistentVpsRunnerClient onReconnected/evictAll, ChatViewModel durum etiketi, truncationRecoveryHint korundu
- Doğrulama: :core:test, :app:testDebugUnitTest, :app:assembleRelease BUILD SUCCESSFUL"
git log --oneline -3
git push origin HEAD:refactor/extract-jvm-core
echo "PUSH_OK"
rm -f -- "$0"
