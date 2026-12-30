# Plan: Hydra password reset + 2FA — finalization

Status: done
Goal: close remaining gaps from first delivery: backup-code rotation, real logout-other support, email flow rollback bug, fail-closed 2FA check, backend tests, prod readiness, security review.

## Blocks
- T1 backend finalization — status: done (W1; 25 tests OK; H1/H2/M1-M6/M8 + lows fixed; R1 verify OK; final timing guard + empty-email guard deployed)
- T2 Android finalization — status: done (W2; fix round 1, compile OK, R2 verify OK)
- T3 ops/SMTP investigation (read-only prod) — status: done (W3; SMTP creds missing on prod — owner action required)
- Cross-review — status: done (R1 backend, R2 Android; fix-round verification OK)
- Deploy + prod verification — status: done (boss; live 34/34 PASS; backup /root/backup-account-security-v2-20261230-173640)
