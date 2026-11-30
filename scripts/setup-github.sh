#!/bin/bash
# CrossUp GitHub Bağlantı Kurulumu (Linux & macOS)
# Sadece GitHub kullanıcı adı ve token ister; ad/e-posta ayrıca sorulmaz.

set -euo pipefail

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_FILE="${CROSSUP_ENV_FILE:-$HOME/.crossup-github.env}"
REMOTE_URL="https://github.com/perfectlypathetic/CrossUp.git"

# VS Code GIT_ASKPASS müdahalesini devre dışı bırak
unset GIT_ASKPASS VSCODE_GIT_ASKPASS_NODE VSCODE_GIT_ASKPASS_MAIN VSCODE_GIT_ASKPASS_EXTRA_ARGS

if [ -f "$ENV_FILE" ]; then
    # shellcheck disable=SC1090
    source "$ENV_FILE"
fi

if [ -z "${GH_USER:-}" ]; then
    read -r -p "GitHub Kullanıcı Adı [perfectlypathetic]: " INPUT_USER
    GH_USER="${INPUT_USER:-perfectlypathetic}"
fi

if [ -z "${GH_TOKEN:-}" ]; then
    read -r -s -p "GitHub Token (yazarken görünmez): " GH_TOKEN
    echo ""
fi

if [ -z "$GH_USER" ] || [ -z "$GH_TOKEN" ]; then
    echo "❌ Kullanıcı adı ve token boş olamaz."
    exit 1
fi

# Git commit kimliği tanımlı değilse sormadan otomatik ayarla
if [ -z "$(git config --global user.name 2>/dev/null || true)" ]; then
    git config --global user.name "$GH_USER"
fi
if [ -z "$(git config --global user.email 2>/dev/null || true)" ]; then
    git config --global user.email "${GH_USER}@users.noreply.github.com"
fi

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
