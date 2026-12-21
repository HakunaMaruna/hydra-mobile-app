#!/usr/bin/env bash
# Sandbox test for server-admin/deploy_remote.sh without touching production.
set -euo pipefail

ROOT=/tmp/deploy_sandbox
rm -rf "$ROOT"
mkdir -p "$ROOT/bin" "$ROOT/target/hg_panel" "$ROOT/target/hg_panel/__pycache__" "$ROOT/backup"

echo "fake" > "$ROOT/target/app.js"
echo "print(1)" > "$ROOT/target/api.py"
echo "cached" > "$ROOT/target/hg_panel/__pycache__/x.pyc"

# Fake systemctl/curl that log invocations and simulate a healthy API.
cat > "$ROOT/bin/systemctl" <<'EOF'
#!/usr/bin/env bash
echo "systemctl $*" >> "$CALLS"
exit 0
EOF
cat > "$ROOT/bin/curl" <<'EOF'
#!/usr/bin/env bash
echo "curl $*" >> "$CALLS"
# fail the first two probes, then succeed (simulates slow start)
n=$(grep -c '^curl' "$CALLS" 2>/dev/null || echo 0)
[ "$n" -ge 3 ] && exit 0 || exit 7
EOF
chmod +x "$ROOT/bin/systemctl" "$ROOT/bin/curl"

# Fake tarball with top-level server-admin/
mkdir -p "$ROOT/pack/server-admin/hg_panel"
echo "print(2)" > "$ROOT/pack/server-admin/api.py"
echo "panel" > "$ROOT/pack/server-admin/app.js"
echo "mod" > "$ROOT/pack/server-admin/hg_panel/files.py"
tar -czf "$ROOT/deploy.tgz" -C "$ROOT/pack" server-admin

export PATH="$ROOT/bin:$PATH"
export CALLS="$ROOT/calls.log"
export TARGET_DIR="$ROOT/target"
export API_BIN="$ROOT/target/api.py"
export HEALTH="http://health/api/health"
export DRY_RUN=0
export BACKUP_ROOT="$ROOT/backup"
export SUDO=""

cd /tmp/opencode/hydra-design
if bash server-admin/deploy_remote.sh "$ROOT/deploy.tgz" > "$ROOT/out.log" 2>&1; then
  echo "RESULT: success"
else
  echo "RESULT: failure"
  cat "$ROOT/out.log"
  exit 1
fi

echo "--- log"; cat "$ROOT/out.log"
echo "--- calls"; cat "$CALLS"
echo "--- api content"; cat "$ROOT/target/api.py"
echo "--- new module deployed"; cat "$ROOT/target/hg_panel/files.py"
echo "--- pycache cleaned"; ls "$ROOT/target/hg_panel/__pycache__" 2>/dev/null || echo "pycache removed"
echo "--- backup exists:"; ls -d "$ROOT"/backup/hg-backup-* 2>/dev/null | tail -1

# Rollback test: make health never pass.
cat > "$ROOT/bin/curl" <<'EOF'
#!/usr/bin/env bash
echo "curl $*" >> "$CALLS"
exit 7
EOF
chmod +x "$ROOT/bin/curl"
mkdir -p "$ROOT/target2/hg_panel"
echo "old" > "$ROOT/target2/api.py"
export TARGET_DIR="$ROOT/target2"
export API_BIN="$ROOT/target2/api.py"
if bash /tmp/opencode/hydra-design/server-admin/deploy_remote.sh "$ROOT/deploy.tgz" > "$ROOT/out2.log" 2>&1; then
  echo "UNEXPECTED: deploy reported success"
  exit 1
else
  echo "RESULT: failure detected (expected)"
fi
grep -q "rolling back" "$ROOT/out2.log" && echo "rollback triggered: yes"
grep -q "rollback complete" "$ROOT/out2.log" && echo "rollback verified: yes"
echo "--- restored api content:"; cat "$ROOT/target2/api.py"
echo "--- backup dir:"; ls -d "$ROOT"/backup/hg-backup-* 2>/dev/null | tail -1
