#!/usr/bin/env bash
# Быстрая проверка компиляции (по умолчанию :shared:compileCommonMainKotlinMetadata и :shared:compileKotlinJvm).
#
# Если запущено приложение (`:desktopApp:run`), Gradle держит блокировку проекта и сборка в том же
# каталоге будет бесконечно ждать. В этом случае скрипт собирает текущие изменения в изолированном
# git worktree (scratch/compile-wt, каталог в .gitignore), не трогая запущенное приложение.
#
# Использование: scripts/check-compile.sh [gradle-task ...]
# Код выхода: 0 — сборка успешна, иначе — ошибка (строки `e:` выводятся).
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TASKS=("$@")
[ ${#TASKS[@]} -eq 0 ] && TASKS=(":shared:compileCommonMainKotlinMetadata" ":shared:compileKotlinJvm")
TIMEOUT_SEC="${CHECK_COMPILE_TIMEOUT:-300}"
FILTER='^e: |BUILD SUCCESSFUL|BUILD FAILED|FAILED|FAILURE:|What went wrong|Timeout waiting|waiting for'

run_build() {
    local dir="$1" log rc
    log="$(mktemp)"
    # --foreground и </dev/null защищают Gradle от SIGTTOU/SIGTTIN (остановки в состоянии Tl) в фоновом PTY.
    (cd "$dir" && timeout --foreground -k 5 "$TIMEOUT_SEC" ./gradlew "${TASKS[@]}" --console=plain </dev/null >"$log" 2>&1)
    rc=$?
    grep -E "$FILTER" "$log" | head -80
    [ $rc -eq 124 ] && echo "TIMEOUT: сборка не завершилась за ${TIMEOUT_SEC} с (вероятно, блокировка Gradle). Лог: $log"
    [ $rc -ne 124 ] && rm -f "$log"
    return $rc
}

if pgrep -f "desktopApp:(run|hotRun|runDistributable)" >/dev/null 2>&1; then
    WT="$ROOT/scratch/compile-wt"
    echo "Обнаружен запущенный desktopApp — сборка в изолированном worktree: $WT"
    git -C "$ROOT" worktree remove --force "$WT" >/dev/null 2>&1
    rm -rf "$WT"
    git -C "$ROOT" worktree prune
    git -C "$ROOT" worktree add -q --detach "$WT" HEAD || exit 1
    # Незакоммиченные изменения (staged + unstaged) и новые файлы.
    if ! git -C "$ROOT" diff --quiet HEAD; then
        git -C "$ROOT" diff HEAD --binary | git -C "$WT" apply --whitespace=nowarn || exit 1
    fi
    (cd "$ROOT" && git ls-files --others --exclude-standard -z | xargs -0 -r cp --parents -t "$WT")
    [ -f "$ROOT/local.properties" ] && cp "$ROOT/local.properties" "$WT/"
    run_build "$WT"
    rc=$?
    git -C "$ROOT" worktree remove --force "$WT" >/dev/null 2>&1
    exit $rc
fi

run_build "$ROOT"
