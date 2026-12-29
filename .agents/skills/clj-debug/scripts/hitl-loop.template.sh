#!/bin/sh
# Human-in-the-loop reproduction loop for Grain Starter.
# Copy this file, edit the steps below, and run it with `sh`.
# The agent runs the script; the user follows prompts in their terminal.
#
# Usage:
#   sh hitl-loop.template.sh
#
# Two helpers:
#   step "<instruction>"           -> show instruction, wait for Enter
#   VAR="$(capture "<question>")"  -> show question on stderr, read response
#
# At the end, captured values are printed as KEY=VALUE for the agent to parse.

set -eu

step() {
  printf '\n>>> %s\n' "$1" >&2
  printf '    [Enter when done] ' >&2
  IFS= read -r _unused || true
}

capture() {
  printf '\n>>> %s\n' "$1" >&2
  printf '    > ' >&2
  IFS= read -r _answer || _answer=""
  printf '%s' "$_answer"
}

# --- edit below ---------------------------------------------------------

step "Open the app at http://127.0.0.1:8080 and sign in."

ERRORED="$(capture "Trigger the failing action. Did it show an error? (y/n)")"

ERROR_MSG="$(capture "Paste the error message or console output (or 'none'):")"

# --- edit above ---------------------------------------------------------

printf '\n--- Captured ---\n'
printf 'ERRORED=%s\n' "$ERRORED"
printf 'ERROR_MSG=%s\n' "$ERROR_MSG"
