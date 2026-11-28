#!/bin/sh
# A stand-in for the OpenShift CLI, for trying the app with no cluster:
#   ./scripts/run.sh --triage.oc.path="$PWD/scripts/fake-oc.sh"
# It pretends to have two logins: "demo" (working) and "old-lab" (expired).
# When FAKE_OC_LOG is set, every invocation is appended to that file.
[ -n "${FAKE_OC_LOG:-}" ] && echo "$*" >> "$FAKE_OC_LOG"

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

case "${1:-}" in
  version)
    echo '{"clientVersion":{"gitVersion":"v0.0.0-fake"},"releaseClientVersion":"4.99.0-fake"}'
    ;;
  config)
    cat <<'JSON'
{
  "kind": "Config",
  "current-context": "demo",
  "clusters": [
    {"name": "demo-cluster", "cluster": {"server": "https://api.demo.example:6443"}},
    {"name": "old-lab-cluster", "cluster": {"server": "https://api.old-lab.example:6443"}}
  ],
  "contexts": [
    {"name": "demo", "context": {"cluster": "demo-cluster", "namespace": "demo", "user": "developer"}},
    {"name": "old-lab", "context": {"cluster": "old-lab-cluster", "user": "developer"}}
  ],
  "users": [{"name": "developer", "user": {"token": "REDACTED"}}]
}
JSON
    ;;
  whoami)
    [ "$context" = "old-lab" ] && expired
    echo developer
    ;;
  get)
    [ "$context" = "old-lab" ] && expired
    json=
    for arg in "$@"; do [ "$arg" = "json" ] && json=yes; done
    case "${2:-}" in
      deployment|deployments|deploy)
        if [ -n "$json" ]; then
          cat <<'JSON'
{"kind": "Deployment", "metadata": {"name": "checkout", "namespace": "demo"},
 "spec": {"replicas": 1, "selector": {"matchLabels": {"app": "checkout"}},
  "template": {"spec": {"containers": [{"name": "checkout", "image": "registry.example/checkout:1.4.2",
   "env": [{"name": "PRICING_URL", "value": "http://pricing-service:8080"},
           {"name": "PRICING_API_KEY", "value": "pk_live_51Hfakefakefake"}]}]}}}}
JSON
        else
          echo "NAME       READY   UP-TO-DATE   AVAILABLE   AGE"
          echo "checkout   0/1     1            0           14m"
        fi
        ;;
      pods|pod|po)
        if [ -n "$json" ]; then
          cat <<'JSON'
{"items": [
 {"metadata": {"name": "checkout-7d9f8b6c5-x2x7q"}, "status": {"phase": "Running",
  "containerStatuses": [{"name": "checkout", "ready": false, "restartCount": 7}]}},
 {"metadata": {"name": "pricing-5b8c7d9f4-k8s2p"}, "status": {"phase": "Running",
  "containerStatuses": [{"name": "pricing", "ready": true, "restartCount": 0}]}}]}
JSON
          exit 0
        fi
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
    [ "$context" = "old-lab" ] && expired
    cat <<'LOG'
2026-01-01T10:00:00Z INFO  Starting checkout 1.4.2
2026-01-01T10:00:01Z INFO  PRICING_API_KEY=pk_live_51Hfakefakefake loaded from environment
2026-01-01T10:00:02Z ERROR java.net.ConnectException: Connection refused: pricing-service:8080
2026-01-01T10:00:02Z ERROR Readiness check failed, shutting down
LOG
    ;;
  describe)
    [ "$context" = "old-lab" ] && expired
    echo "Name:         ${3:-unknown}"
    echo "Namespace:    demo"
    echo "Status:       Running"
    echo "Events:       <none>"
    ;;
  *)
    echo "fake oc: $*"
    ;;
esac
