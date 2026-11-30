#!/bin/bash
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
"$SCRIPT_DIR/auto-push.sh"
echo ""
echo "Son log kaydı:"
tail -n 3 "$SCRIPT_DIR/auto-push.log"
