#!/bin/sh
set -eu

fail() { printf 'ERROR: %s\n' "$1" >&2; exit 1; }
source=https://git.tak.gov/weartak-plugins/weartak-plugin-aster.git
target=https://github.com/aegorsuch/weartak-plugin-aster.git
branch=refs/heads/main

if [ "${CI_SERVER_HOST:-}" != git.tak.gov ] ||
   [ "${CI_PROJECT_ID:-}" != 6988 ] ||
   [ "${CI_PROJECT_PATH:-}" != weartak-plugins/weartak-plugin-aster ] ||
   [ "${CI_DEFAULT_BRANCH:-}" != main ] ||
   [ "${CI_COMMIT_BRANCH:-}" != main ] ||
   [ -n "${CI_COMMIT_TAG:-}" ] ||
   [ "${CI_COMMIT_REF_PROTECTED:-}" != true ] ||
   [ "${CI_PIPELINE_SOURCE:-}" != push ] ||
   [ "${ASTER_GITHUB_SYNC_ENABLED:-}" != true ]; then
  fail "Not an enabled protected Aster main push pipeline."
fi
printf '%s\n' "${CI_COMMIT_SHA:-}" | grep -Eq '^[0-9a-f]{40}$' || fail "Invalid commit SHA."
: "${ASTER_GITHUB_TOKEN:?Set a protected GitHub service credential for Aster}"
: "${CI_JOB_TOKEN:?Missing canonical GitLab job credential}"
unset GIT_CONFIG_COUNT GIT_CONFIG_PARAMETERS GIT_SSL_NO_VERIFY GIT_SSL_CAINFO GIT_SSL_CAPATH
unset SSL_CERT_FILE SSL_CERT_DIR CURL_CA_BUNDLE GIT_EXEC_PATH
export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_TERMINAL_PROMPT=0
export GIT_TRACE=0 GIT_TRACE_CURL=0 GIT_TRACE_PACKET=0 GIT_CURL_VERBOSE=0
export GIT_TRACE2=0 GIT_TRACE2_EVENT=0 GIT_TRACE2_PERF=0 GIT_TRACE_REDACT=1
[ "$(git rev-parse HEAD)" = "$CI_COMMIT_SHA" ] || fail "Checkout does not match the pipeline commit."

export ASTER_GITHUB_TOKEN CI_JOB_TOKEN
source_helper='!f() {
  if [ "$1" = get ]; then
    printf "username=gitlab-ci-token\npassword=%s\n\n" "$CI_JOB_TOKEN"
  fi
}; f'
helper='!f() {
  if [ "$1" = get ]; then
    printf "username=x-access-token\npassword=%s\n\n" "$ASTER_GITHUB_TOKEN"
  fi
}; f'
canonical_git() {
  git -c credential.helper= -c credential.useHttpPath=true \
    -c "credential.$source.helper=$source_helper" \
    -c http.sslVerify=true -c http.followRedirects=false "$@"
}
github_git() {
  git -c credential.helper= -c credential.useHttpPath=true \
    -c "credential.$target.helper=$helper" \
    -c http.sslVerify=true -c http.followRedirects=false "$@"
}

listing="$(canonical_git ls-remote --refs "$source" "$branch")"
canonical_object="$(printf '%s\n' "$listing" | cut -f 1)"
[ "$canonical_object" = "$CI_COMMIT_SHA" ] || fail "Checkout is not current TAK.gov main."
github_git push --no-follow-tags "$target" "$CI_COMMIT_SHA:$branch"
listing="$(github_git ls-remote --refs "$target" "$branch")"
remote_object="$(printf '%s\n' "$listing" | cut -f 1)"
[ "$remote_object" = "$CI_COMMIT_SHA" ] || fail "Public main did not match the pushed commit."
