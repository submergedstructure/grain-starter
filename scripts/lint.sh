#!/bin/sh
set -eu

cd "$(dirname "$0")/.."

if ! command -v bb >/dev/null 2>&1; then
    echo "Lint checks require Babashka (bb) on PATH." >&2
    exit 1
fi

bb scripts/lint_languages.bb "$@"
bb scripts/lint_allium_files.bb "$@"
xargs -n 1 -P 8 bb <<'LINTS'
scripts/lint_code_comments.bb
scripts/lint_no_sql_delete.bb
scripts/lint_grain_declarations.bb
scripts/lint_logic_files.bb
scripts/lint_read_model_versions.bb
scripts/lint_explicit_dependencies.bb
scripts/lint_no_declare.bb
scripts/lint_grain_logic.bb
scripts/lint_view_files.bb
scripts/lint_no_any_schemas.bb
scripts/lint_service_components.bb
scripts/lint_event_modeling.bb
scripts/lint_no_debug_prints.bb
scripts/lint_clojure_libraries.bb
LINTS
