#!/bin/sh
# A stand-in for the OpenShift CLI, for trying the app with no cluster:
#   ./scripts/run.sh --triage.oc.path="$PWD/scripts/fake-oc.sh"
# It pretends to have two logins: "demo" (working) and "old-lab" (expired).
# When FAKE_OC_LOG is set, every invocation is appended to that file (tokens left out).
# When FAKE_OC_STATE names a file, "oc login" is remembered there: signing in to old-lab's
# server makes that login work, and signing in to any other server adds a cluster.
[ -n "${FAKE_OC_LOG:-}" ] && echo "$*" | sed 's/--token=[^ ]*/--token=HIDDEN/' >> "$FAKE_OC_LOG"
state=${FAKE_OC_STATE:-}
signed_in() { [ -n "$state" ] && [ -f "$state" ] && grep -qxF "$1" "$state"; }

context=demo
previous=
for arg in "$@"; do
  [ "$previous" = "--context" ] && context=$arg
  case "$arg" in --context=*) context=${arg#--context=} ;; esac
  previous=$arg
done

expired() {
  echo "error: You must be logged in to the server (Unauthorized)" >&2
  exit 1
}
old_lab_expired() { signed_in "https://api.old-lab.example:6443" || expired; }

case "${1:-}" in
  version)
    echo '{"clientVersion":{"gitVersion":"v0.0.0-fake"},"releaseClientVersion":"4.99.0-fake"}'
    ;;
  config)
    extra_clusters=
    extra_contexts=
    if [ -n "$state" ] && [ -f "$state" ]; then
      while IFS= read -r server; do
        case "$server" in
          ""|https://api.old-lab.example:6443|https://api.demo.example:6443) continue ;;
        esac
        host=${server#https://}
        extra_clusters="$extra_clusters,
    {\"name\": \"$host\", \"cluster\": {\"server\": \"$server\"}}"
        extra_contexts="$extra_contexts,
    {\"name\": \"default/$host/developer\", \"context\": {\"cluster\": \"$host\", \"namespace\": \"default\", \"user\": \"developer/$host\"}}"
      done < "$state"
    fi
    cat <<JSON
{
  "kind": "Config",
  "current-context": "demo",
  "clusters": [
    {"name": "demo-cluster", "cluster": {"server": "https://api.demo.example:6443"}},
    {"name": "old-lab-cluster", "cluster": {"server": "https://api.old-lab.example:6443"}}$extra_clusters
  ],
  "contexts": [
    {"name": "demo", "context": {"cluster": "demo-cluster", "namespace": "demo", "user": "developer"}},
    {"name": "demo-payments", "context": {"cluster": "demo-cluster", "namespace": "payments", "user": "developer"}},
    {"name": "old-lab", "context": {"cluster": "old-lab-cluster", "user": "developer-lab"}}$extra_contexts
  ],
  "users": [{"name": "developer", "user": {"token": "REDACTED"}}]
}
JSON
    ;;
  login)
    server=
    token=
    web=no
    for arg in "$@"; do
      case "$arg" in
        --server=*) server=${arg#--server=} ;;
        --token=*) token=${arg#--token=} ;;
        --web) web=yes ;;
      esac
    done
    case "$server" in
      *refused*) echo "error: dial tcp: connection refused" >&2; exit 1 ;;
      *oldoc*) echo "error: unknown flag: --web" >&2; exit 1 ;;
    esac
    if [ "$web" = no ] && [ "$token" != "sha256~fake-token-for-tests" ]; then
      echo "error: The token provided is invalid or expired (Unauthorized)" >&2
      exit 1
    fi
    [ "$web" = yes ] && echo "Opening login URL in the default browser: $server/oauth/authorize"
    [ -n "$state" ] && echo "$server" >> "$state"
    echo "Logged into \"$server\" as \"developer\" using the token provided."
    echo
    echo "You have access to 3 projects."
    ;;
  whoami)
    [ "$context" = "old-lab" ] && old_lab_expired
    echo developer
    ;;
  get)
    [ "$context" = "old-lab" ] && old_lab_expired
    case "${2:-}" in
      pods|pod|po)
        cat <<'TABLE'
NAME                        READY   STATUS             RESTARTS      AGE
checkout-7d9f8b6c5-x2x7q    0/1     CrashLoopBackOff   7 (2m ago)    14m
pricing-5b8c7d9f4-k8s2p     1/1     Running            0             3d
web-6c9d8f7b5-q4w8z         1/1     Running            0             3d
TABLE
        ;;
      events|event|ev)
        cat <<'TABLE'
LAST SEEN   TYPE      REASON      OBJECT                         MESSAGE
2m          Warning   BackOff     pod/checkout-7d9f8b6c5-x2x7q   Back-off restarting failed container checkout
3m          Warning   Unhealthy   pod/checkout-7d9f8b6c5-x2x7q   Readiness probe failed: connection refused
TABLE
        ;;
      *) echo "No resources found in demo namespace." ;;
    esac
    ;;
  logs)
    [ "$context" = "old-lab" ] && old_lab_expired
    cat <<'LOG'
2026-01-01T10:00:00Z INFO  Starting checkout 1.4.2
2026-01-01T10:00:01Z INFO  PRICING_API_KEY=pk_live_51Hfakefakefake loaded from environment
2026-01-01T10:00:02Z ERROR java.net.ConnectException: Connection refused: pricing-service:8080
2026-01-01T10:00:02Z ERROR Readiness check failed, shutting down
LOG
    ;;
  describe)
    [ "$context" = "old-lab" ] && old_lab_expired
    echo "Name:         ${3:-unknown}"
    echo "Namespace:    demo"
    echo "Status:       Running"
    echo "Events:       <none>"
    ;;
  *)
    echo "fake oc: $*"
    ;;
esac
