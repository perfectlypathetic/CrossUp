#!/bin/bash
# CrossUp GitHub Bağlantı Kurulumu (Linux & macOS)
# Çalıştırıldığı bilgisayarda Git kullanıcı bilgilerini ve GitHub kimlik doğrulamasını ayarlar.
# Güvenlik: Token'ı repo içindeki bir dosyaya kaydetmeyin!
# Bilgileri interaktif girebilir, ortam değişkeniyle verebilir veya ~/.crossup-github.env dosyasına koyabilirsiniz.

set -euo pipefail

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_FILE="${CROSSUP_ENV_FILE:-$HOME/.crossup-github.env}"
REMOTE_URL="https://github.com/perfectlypathetic/CrossUp.git"

if [ -f "$ENV_FILE" ]; then
    # shellcheck disable=SC1090
    source "$ENV_FILE"
fi

CURRENT_NAME=$(git config --global user.name 2>/dev/null || true)
CURRENT_EMAIL=$(git config --global user.email 2>/dev/null || true)

if [ -z "${GIT_NAME:-}" ]; then
    read -r -p "Git Ad Soyad [${CURRENT_NAME:-}]: " INPUT_NAME
    GIT_NAME="${INPUT_NAME:-${CURRENT_NAME:-}}"
fi

if [ -z "${GIT_EMAIL:-}" ]; then
    read -r -p "Git E-posta [${CURRENT_EMAIL:-}]: " INPUT_EMAIL
    GIT_EMAIL="${INPUT_EMAIL:-${CURRENT_EMAIL:-}}"
fi

if [ -z "${GH_USER:-}" ]; then
    read -r -p "GitHub Kullanıcı Adı [perfectlypathetic]: " INPUT_USER
    GH_USER="${INPUT_USER:-perfectlypathetic}"
fi

if [ -z "${GH_TOKEN:-}" ]; then
    read -r -s -p "GitHub Personal Access Token (yazarken görünmez): " GH_TOKEN
    echo ""
fi

if [ -z "$GIT_NAME" ] || [ -z "$GIT_EMAIL" ] || [ -z "$GH_USER" ] || [ -z "$GH_TOKEN" ]; then
    echo "❌ Eksik bilgi: Ad Soyad, E-posta, GitHub Kullanıcı Adı ve Token alanlarının hepsi dolu olmalı."
    exit 1
fi

git config --global user.name "$GIT_NAME"
git config --global user.email "$GIT_EMAIL"

if [ "$(uname -s)" = "Darwin" ]; then
    git config --global credential.helper osxkeychain
else
    git config --global credential.helper store
fi

printf "protocol=https\nhost=github.com\n\n" | git credential reject >/dev/null 2>&1 || true
printf "protocol=https\nhost=github.com\nusername=%s\npassword=%s\n\n" "$GH_USER" "$GH_TOKEN" | git credential approve

if [ -f "$HOME/.git-credentials" ]; then
    chmod 600 "$HOME/.git-credentials"
fi

cd "$REPO_DIR" || exit 1
if git remote get-url origin >/dev/null 2>&1; then
    git remote set-url origin "$REMOTE_URL"
else
    git remote add origin "$REMOTE_URL"
fi

echo "🔍 GitHub bağlantısı test ediliyor..."
if GIT_TERMINAL_PROMPT=0 git ls-remote origin HEAD >/dev/null 2>&1; then
    echo "✅ Bağlantı başarılı! Artık bu bilgisayarda şifre sormadan push/pull yapabilirsiniz."
else
    echo "❌ Bağlantı başarısız. Kullanıcı adı veya token yetkisini (repo izni) kontrol edin."
    exit 1
fi
