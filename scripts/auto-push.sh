#!/bin/bash
# CrossUp Auto Commit & Push
# Değişiklik varsa otomatik commit & push yapar

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOG_FILE="$REPO_DIR/scripts/auto-push.log"

cd "$REPO_DIR" || exit 1

# Tarih
TIMESTAMP=$(date '+%Y-%m-%d %H:%M:%S')

# Değişiklik var mı kontrol et (untracked + modified)
if [ -z "$(git status --porcelain)" ]; then
    echo "[$TIMESTAMP] Değişiklik yok, atlanıyor." >> "$LOG_FILE"
    exit 0
fi

# Değişiklikleri stage et
git add -A

# Değişen dosyaların özeti
CHANGED_FILES=$(git diff --cached --name-only | head -5)
FILE_COUNT=$(git diff --cached --name-only | wc -l | tr -d ' ')

# Otomatik commit mesajı oluştur
if [ "$FILE_COUNT" -eq 1 ]; then
    COMMIT_MSG="Auto: Update $CHANGED_FILES"
else
    FIRST_FILE=$(echo "$CHANGED_FILES" | head -1)
    COMMIT_MSG="Auto: Update $FIRST_FILE and $((FILE_COUNT - 1)) more"
fi

# Commit
git commit -m "$COMMIT_MSG"

# Push
if GIT_TERMINAL_PROMPT=0 git push origin main 2>> "$LOG_FILE"; then
    echo "[$TIMESTAMP] ✅ Push başarılı ($FILE_COUNT dosya): $COMMIT_MSG" >> "$LOG_FILE"
else
    echo "[$TIMESTAMP] ❌ Push başarısız! (Bağlantı için scripts/setup-github.sh çalıştırın)" >> "$LOG_FILE"
fi
