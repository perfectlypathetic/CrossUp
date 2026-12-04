#!/bin/bash
# CrossUp Auto Commit & Push
# İlk çalıştırmada bağlantı kurulu değilse bilgileri ister, ardından commit & push yapar.

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOG_FILE="$REPO_DIR/scripts/auto-push.log"

# VS Code terminalinin tarayıcı tabanlı GitHub OAuth penceresi açmasını engelle
unset GIT_ASKPASS VSCODE_GIT_ASKPASS_NODE VSCODE_GIT_ASKPASS_MAIN VSCODE_GIT_ASKPASS_EXTRA_ARGS

cd "$REPO_DIR" || exit 1

TIMESTAMP=$(date '+%Y-%m-%d %H:%M:%S')

# Yarıda kalmış rebase/merge veya detached HEAD varsa durdur
if [ -d "$REPO_DIR/.git/rebase-merge" ] || [ -d "$REPO_DIR/.git/rebase-apply" ] || [ -f "$REPO_DIR/.git/MERGE_HEAD" ]; then
    echo "[$TIMESTAMP] ❌ Devam eden bir rebase/merge var! Önce 'git status' ile çözün veya 'git rebase --abort' çalıştırın." | tee -a "$LOG_FILE"
    exit 1
fi
CURRENT_BRANCH=$(git symbolic-ref --short HEAD 2>/dev/null || true)
if [ "$CURRENT_BRANCH" != "main" ]; then
    echo "[$TIMESTAMP] ❌ Şu an 'main' dalında değilsiniz (${CURRENT_BRANCH:-detached HEAD}). Önce 'git checkout main' çalıştırın." | tee -a "$LOG_FILE"
    exit 1
fi

has_github_credentials() {
    local creds
    creds=$(printf "protocol=https\nhost=github.com\n\n" | GIT_TERMINAL_PROMPT=0 git credential fill 2>/dev/null || true)
    echo "$creds" | grep -q "^username=" && echo "$creds" | grep -q "^password="
}

# İlk kurulum kontrolü (etkileşimli terminalde token yoksa kullanıcıdan ister)
if ! has_github_credentials; then
    if [ -t 0 ]; then
        echo "🔐 Bu bilgisayarda GitHub girişi henüz yapılmamış. Bağlantı kuruluyor..."
        "$REPO_DIR/scripts/setup-github.sh" || exit 1
    else
        echo "[$TIMESTAMP] ❌ GitHub kimlik bilgisi eksik! Terminalden ./scripts/setup-github.sh çalıştırın." | tee -a "$LOG_FILE"
        exit 1
    fi
fi

# Çalışma dizininde değişiklik varsa stage & commit et
#   Kullanım:  ./scripts/auto-push.sh                 → otomatik mesaj
#              ./scripts/auto-push.sh "feat: yeni X"  → kendi commit mesajın
MAX_FILE_MB="${MAX_FILE_MB:-10}"
COMMIT_MSG=""
if [ -n "$(git status --porcelain)" ]; then
    git add -A

    # --- Güvenlik kontrolleri: derleme çıktıları, imza anahtarları ve büyük dosyalar commit'e girmesin ---
    BLOCKED=$(git diff --cached --name-only --diff-filter=AM | grep -E '(^|/)(build|\.gradle|\.kotlin|\.idea)/|\.(apk|aab|jks|keystore|log)$|^local\.properties$' || true)
    LARGE=""
    while IFS= read -r f; do
        [ -f "$f" ] || continue
        size_kb=$(( $(wc -c < "$f") / 1024 ))
        [ "$size_kb" -gt $((MAX_FILE_MB * 1024)) ] && LARGE="$LARGE\n  $f (${size_kb} KB)"
    done < <(git diff --cached --name-only --diff-filter=AM)
    if [ -n "$BLOCKED" ] || [ -n "$LARGE" ]; then
        git reset -q
        echo "[$TIMESTAMP] ❌ Commit iptal edildi. Şu dosyalar repoya girmemeli:" | tee -a "$LOG_FILE"
        [ -n "$BLOCKED" ] && echo "$BLOCKED" | sed 's/^/  /' | tee -a "$LOG_FILE"
        [ -n "$LARGE" ] && printf "  > ${MAX_FILE_MB} MB:%b\n" "$LARGE" | tee -a "$LOG_FILE"
        echo "  → .gitignore'a ekleyin veya 'git rm --cached <dosya>' ile çıkarın." | tee -a "$LOG_FILE"
        exit 1
    fi

    CHANGED_FILES=$(git diff --cached --name-only | head -5)
    FILE_COUNT=$(git diff --cached --name-only | wc -l | tr -d ' ')

    if [ -n "${1:-}" ]; then
        COMMIT_MSG="$1"
    elif [ "$FILE_COUNT" -eq 1 ]; then
        COMMIT_MSG="chore: update $CHANGED_FILES"
    else
        FIRST_FILE=$(echo "$CHANGED_FILES" | head -1)
        COMMIT_MSG="chore: update $FIRST_FILE and $((FILE_COUNT - 1)) more"
    fi

    # Gövdeye değişen dosyaların listesini ekle (git log'da neyin değiştiği görünsün)
    git commit -q -m "$COMMIT_MSG" -m "$(git diff --cached --stat | tail -n 25)" || exit 1
fi

# Diğer PC'den gelen değişiklikleri çek (rebase ile temiz geçmiş)
if ! GIT_TERMINAL_PROMPT=0 git pull --rebase origin main 2>> "$LOG_FILE"; then
    echo "[$TIMESTAMP] ❌ Pull/rebase sırasında çakışma oluştu! 'git status' ile çözüp 'git rebase --continue' çalıştırın." | tee -a "$LOG_FILE"
    exit 1
fi

# Gönderilmeyi bekleyen commit var mı?
AHEAD_COUNT=$(git rev-list --count origin/main..HEAD 2>/dev/null || echo 1)
if [ "$AHEAD_COUNT" -eq 0 ]; then
    echo "[$TIMESTAMP] Değişiklik yok, GitHub güncel." | tee -a "$LOG_FILE"
    exit 0
fi

# Push (yetki hatası olursa etkileşimli terminalde bilgileri yenileyip tekrar dener)
if GIT_TERMINAL_PROMPT=0 git push origin main 2>> "$LOG_FILE"; then
    echo "[$TIMESTAMP] ✅ GitHub'a yüklendi ($AHEAD_COUNT commit)${COMMIT_MSG:+: $COMMIT_MSG}" | tee -a "$LOG_FILE"
elif [ -t 0 ]; then
    echo "⚠️ Push yetki hatası verdi. GitHub bilgilerini yeniden girmek ister misiniz?"
    "$REPO_DIR/scripts/setup-github.sh" || exit 1
    if GIT_TERMINAL_PROMPT=0 git push origin main 2>> "$LOG_FILE"; then
        echo "[$TIMESTAMP] ✅ GitHub'a yüklendi ($AHEAD_COUNT commit)${COMMIT_MSG:+: $COMMIT_MSG}" | tee -a "$LOG_FILE"
    else
        echo "[$TIMESTAMP] ❌ Push başarısız! Ayrıntılar için scripts/auto-push.log dosyasına bakın." | tee -a "$LOG_FILE"
        exit 1
    fi
else
    echo "[$TIMESTAMP] ❌ Push başarısız!" | tee -a "$LOG_FILE"
    exit 1
fi
