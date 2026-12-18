#!/usr/bin/env bash
# Ставит окружение: venv, зависимости, deno.
# Запускать из корня проекта: ./scripts/setup.sh
set -euo pipefail

cd "$(dirname "$0")/.."
ROOT="$PWD"

echo "==> Виртуальное окружение"
python3 -m venv .venv
./.venv/bin/pip install --quiet --upgrade pip
./.venv/bin/pip install --quiet -r requirements.txt
echo "    yt-dlp $(./.venv/bin/yt-dlp --version)"

echo "==> deno"
# yt-dlp с 2026 года требует JS-рантайм для YouTube, и принимает именно
# deno — node не подходит. Ставим локально в vendor/, без sudo и без
# засорения системы.
if [ -x "vendor/deno/bin/deno" ]; then
    echo "    уже стоит: $(./vendor/deno/bin/deno --version | head -1)"
else
    # --no-modify-path обязателен: без него установщик дописывает строку
    # в ~/.bashrc и ~/.profile. Нам это не нужно — deno вызывается по
    # полному пути из config.toml и в PATH ему делать нечего.
    DENO_INSTALL="$ROOT/vendor/deno" bash -c \
        'curl -fsSL https://deno.land/install.sh | sh -s -- --yes --no-modify-path' \
        >/dev/null
    echo "    $(./vendor/deno/bin/deno --version | head -1)"
fi

echo "==> Проверка решателя JS-задач"
# Одного deno мало: без пакета yt-dlp-ejs часть форматов не извлекается
# ("n challenge solving failed: Some formats may be missing").
# Проверяем импортом, а не запросом к YouTube: сеть тут ни при чём, и
# лишний запрос при каждой установке только приближает rate limit.
if ./.venv/bin/python -c "import yt_dlp_ejs" 2>/dev/null; then
    echo "    yt-dlp-ejs на месте"
else
    echo "    ВНИМАНИЕ: нет yt-dlp-ejs — часть качеств будет не видна."
    echo "    Поставь: ./.venv/bin/pip install yt-dlp-ejs"
fi

echo "==> Проверка impersonation"
# Без curl-cffi YouTube отвечает 429 и 403. Версия должна быть <0.14,
# иначе yt-dlp считает её unsupported.
if ./.venv/bin/yt-dlp --list-impersonate-targets 2>/dev/null | grep -q "curl_cffi$"; then
    echo "    работает"
else
    echo "    ВНИМАНИЕ: impersonation недоступна."
    echo "    Проверь версию: ./.venv/bin/pip show curl_cffi"
fi

echo "==> Конфиг"
if [ ! -f config.toml ]; then
    cp config.example.toml config.toml
    echo "    создан config.toml — заполни его"
else
    echo "    уже есть"
fi

cat <<'EOF'

Дальше:
  1. Заполни config.toml (role = "hub" на сервере, "agent" на домашнем ПК)
  2. Подними PO token provider:   docker compose up -d
     Без него YouTube не отдаёт субтитры и роняет видео ошибкой 403.
  3. Проверь окружение:           ./.venv/bin/python -m ytarchive doctor
  4. Скачай что-нибудь вручную:   ./.venv/bin/python -m ytarchive get <ссылка>
EOF
