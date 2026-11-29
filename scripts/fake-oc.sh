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
    json=
    columns=
    selector=
    previous=
    for arg in "$@"; do
      [ "$arg" = "json" ] && json=yes
      case "$arg" in custom-columns=*) columns=yes ;; esac
      [ "$previous" = "-l" ] && selector=$arg
      previous=$arg
    done
    case "${2:-}" in
      deployment|deployments|deploy)
        case "${3:-}" in
          ""|-*|checkout) ;;
          *) echo "Error from server (NotFound): deployments.apps \"$3\" not found" >&2; exit 1 ;;
        esac
        if [ -n "$json" ]; then
          cat <<'JSON'
{"kind": "Deployment", "metadata": {"name": "checkout", "namespace": "demo"},
 "spec": {"replicas": 1, "selector": {"matchLabels": {"app": "checkout"}},
  "template": {"spec": {"containers": [{"name": "checkout", "image": "registry.example/checkout:1.4.2",
   "envFrom": [{"configMapRef": {"name": "checkout-config"}}],
   "env": [{"name": "PRICING_URL", "value": "http://pricing-service:8080"},
           {"name": "PRICING_API_KEY", "value": "pk_live_51Hfakefakefake"}]}]}}}}
JSON
        else
          echo "NAME       READY   UP-TO-DATE   AVAILABLE   AGE"
          echo "checkout   0/1     1            0           14m"
        fi
        ;;
      statefulset|statefulsets|sts|deploymentconfig|deploymentconfigs|dc|daemonset|daemonsets|ds)
        case "${3:-}" in
          ""|-*) echo "No resources found in demo namespace." ;;
          *) echo "Error from server (NotFound): $2 \"$3\" not found" >&2; exit 1 ;;
        esac
        ;;
      configmap|configmaps|cm)
        case "${3:-}" in
          checkout-config)
            cat <<'YAML'
apiVersion: v1
kind: ConfigMap
metadata:
  name: checkout-config
  namespace: demo
data:
  PRICING_URL: http://pricing-service:8080
  PRICING_TIMEOUT_MS: "2000"
  PRICING_API_KEY: pk_live_51Hfakefakefake
YAML
            ;;
          ""|-*)
            echo "NAME              DATA   AGE"
            echo "checkout-config   3      14m"
            ;;
          *) echo "Error from server (NotFound): configmaps \"$3\" not found" >&2; exit 1 ;;
        esac
        ;;
      service|services|svc)
        cat <<'YAML'
apiVersion: v1
kind: Service
metadata:
  name: pricing-service
  namespace: demo
spec:
  selector:
    app: pricing
  ports:
    - name: http
      port: 8081
      targetPort: 8081
YAML
        ;;
      pods|pod|po)
        if [ -n "$columns" ]; then
          # name, phase, containers, ready, restarts, waiting, last exit, init containers, init restarts
          rows='checkout-7d9f8b6c5-x2x7q   Running   checkout   false   7   CrashLoopBackOff   Error    <none>   <none>
pricing-5b8c7d9f4-k8s2p    Running   pricing    true    0   <none>             <none>   <none>   <none>
web-6c9d8f7b5-q4w8z        Running   web        true    0   <none>             <none>   <none>   <none>'
          case "$selector" in
            "") echo "$rows" ;;
            app=checkout*) echo "$rows" | grep '^checkout-' ;;
            app=pricing*) echo "$rows" | grep '^pricing-' ;;
            app=web*) echo "$rows" | grep '^web-' ;;
            *) echo "No resources found in demo namespace." >&2 ;;
          esac
          exit 0
        fi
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
        if [ -n "$columns" ]; then
          # last time, event time, reason, kind, name, count, message: what a watch asks for
          now=$(date -u +%Y-%m-%dT%H:%M:%SZ)
          echo "$now   <none>   BackOff        Pod          checkout-7d9f8b6c5-x2x7q   57   Back-off restarting failed container checkout in pod checkout-7d9f8b6c5-x2x7q"
          echo "$now   <none>   Unhealthy      Pod          checkout-7d9f8b6c5-x2x7q   12   Readiness probe failed: connection refused"
          echo "$now   <none>   FailedCreate   ReplicaSet   web-6c9d8f7b5              3    Error creating: pods \"web-6c9d8f7b5-\" is forbidden: exceeded quota: compute, requested: limits.memory=2Gi"
          exit 0
        fi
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
    prefix=
    before=
    since=
    for arg in "$@"; do
      case "$arg" in
        --prefix) prefix=yes ;;
        --previous|-p) before=yes ;;
        --since-time|--since-time=*) since=yes ;;
      esac
    done
    if [ -n "$prefix" ]; then
      # what a watch reads: every line names its pod and container and carries the time it was written
      pod=${2:-unknown}
      container=${pod%%-*}
      now=$(date -u +%Y-%m-%dT%H:%M:%SZ)
      say() { printf '[pod/%s/%s] %s %s\n' "$pod" "$container" "$now" "$1"; }
      case "$pod" in
        checkout-*)
          if [ -n "$before" ]; then
            say "INFO  Starting checkout 1.4.2"
            say "ERROR Could not price the cart"
            say "java.net.ConnectException: Connection refused: pricing-service:8080"
            say "ERROR Readiness check failed, shutting down"
          elif [ -n "$since" ]; then
            # read again: the container has tried once more since
            say "ERROR Readiness check failed, shutting down"
          else
            say "INFO  Starting checkout 1.4.2"
            say "INFO  PRICING_API_KEY=pk_live_51Hfakefakefake loaded from environment"
            say "ERROR Could not price the cart"
            say "java.net.ConnectException: Connection refused: pricing-service:8080"
            say "	at com.example.checkout.PricingClient.price(PricingClient.java:42)"
            say "	at com.example.checkout.CartService.total(CartService.java:88)"
            say "ERROR Readiness check failed, shutting down"
          fi
          ;;
        pricing-*)
          if [ -z "$since" ] && [ -z "$before" ]; then
            say "INFO  Listening on 8081"
            say "WARN  slow answer from tax-service: 1840 ms"
            say "INFO  priced 3 carts"
          fi
          ;;
        web-*)
          [ -z "$since" ] && [ -z "$before" ] && say "INFO  GET /cart 200 12ms"
          ;;
        *) echo "Error from server (NotFound): pods \"$pod\" not found" >&2; exit 1 ;;
      esac
      exit 0
    fi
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
