#!/usr/bin/env bash
# canary-deploy.sh — Progressive canary deployment via Helm
#
# Usage:
#   ./scripts/canary-deploy.sh \
#     --service order-service \
#     --image 123456789.dkr.ecr.us-east-1.amazonaws.com/order-service:v2.1.0 \
#     --namespace production \
#     --steps "10,50,100" \
#     --error-threshold 1.0 \
#     --latency-threshold 300 \
#     --prometheus http://prometheus:9090 \
#     --chart helm/app-chart \
#     --values helm/app-chart/values-prod.yaml

set -euo pipefail

# ── Defaults ──────────────────────────────────────────────────────────────────
SERVICE=""
IMAGE=""
NAMESPACE="production"
STEPS="10,50,100"
ERROR_THRESHOLD="1.0"
LATENCY_THRESHOLD="300"
PROMETHEUS_URL="http://localhost:9090"
CHART="helm/app-chart"
VALUES_FILE=""
STEP_DURATION=300   # seconds per step (default: 5 minutes)
DRY_RUN=false

# ── Parse arguments ───────────────────────────────────────────────────────────
while [[ $# -gt 0 ]]; do
    case $1 in
        --service)            SERVICE="$2";            shift 2 ;;
        --image)              IMAGE="$2";              shift 2 ;;
        --namespace)          NAMESPACE="$2";          shift 2 ;;
        --steps)              STEPS="$2";              shift 2 ;;
        --error-threshold)    ERROR_THRESHOLD="$2";    shift 2 ;;
        --latency-threshold)  LATENCY_THRESHOLD="$2";  shift 2 ;;
        --prometheus)         PROMETHEUS_URL="$2";     shift 2 ;;
        --chart)              CHART="$2";              shift 2 ;;
        --values)             VALUES_FILE="$2";        shift 2 ;;
        --step-duration)      STEP_DURATION="$2";      shift 2 ;;
        --dry-run)            DRY_RUN=true;            shift ;;
        *) echo "Unknown option: $1"; exit 1 ;;
    esac
done

# ── Validation ────────────────────────────────────────────────────────────────
[[ -z "$SERVICE" ]] && { echo "Error: --service is required"; exit 1; }
[[ -z "$IMAGE"   ]] && { echo "Error: --image is required";   exit 1; }

IMAGE_REPO="${IMAGE%:*}"
IMAGE_TAG="${IMAGE#*:}"
VALUES_FLAG="${VALUES_FILE:+--values $VALUES_FILE}"

# ── Colours ───────────────────────────────────────────────────────────────────
RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; NC='\033[0m'
info()    { echo -e "${GREEN}[INFO]${NC} $*"; }
warn()    { echo -e "${YELLOW}[WARN]${NC} $*"; }
error()   { echo -e "${RED}[ERROR]${NC} $*" >&2; }

# ── Snapshot stable version for rollback ─────────────────────────────────────
STABLE_TAG=$(kubectl get deployment "$SERVICE" -n "$NAMESPACE" \
    -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null \
    | grep -oP '(?<=:)[^@]+' || echo "unknown")

info "Current stable version: $STABLE_TAG"
info "Promoting canary: $IMAGE"
info "Steps: $STEPS | Error threshold: ${ERROR_THRESHOLD}% | Latency p99: ${LATENCY_THRESHOLD}ms"

# ── Query Prometheus for service metrics ──────────────────────────────────────
check_metrics() {
    local svc="$1"

    local error_query="100 * sum(rate(http_requests_total{service=\"${svc}\",status=~\"5..\"}[2m])) / sum(rate(http_requests_total{service=\"${svc}\"}[2m]))"
    local latency_query="histogram_quantile(0.99, sum(rate(http_request_duration_seconds_bucket{service=\"${svc}\"}[2m])) by (le)) * 1000"

    ERROR_RATE=$(curl -sf "${PROMETHEUS_URL}/api/v1/query" \
        --data-urlencode "query=${error_query}" \
        | jq -r '.data.result[0].value[1] // "0"' 2>/dev/null || echo "0")

    P99_LATENCY=$(curl -sf "${PROMETHEUS_URL}/api/v1/query" \
        --data-urlencode "query=${latency_query}" \
        | jq -r '.data.result[0].value[1] // "0"' 2>/dev/null || echo "0")

    # Remove decimal for integer comparison
    ERROR_INT=$(echo "$ERROR_RATE" | awk '{printf "%.0f", $1 * 100}')
    LATENCY_INT=$(echo "$P99_LATENCY" | awk '{printf "%.0f", $1}')
    THRESHOLD_INT=$(echo "$ERROR_THRESHOLD" | awk '{printf "%.0f", $1 * 100}')

    info "Metrics → error_rate=${ERROR_RATE}% p99=${P99_LATENCY}ms"

    if [[ "$ERROR_INT" -gt "$THRESHOLD_INT" ]]; then
        error "Error rate ${ERROR_RATE}% exceeds threshold ${ERROR_THRESHOLD}%"
        return 1
    fi
    if [[ "$LATENCY_INT" -gt "$LATENCY_THRESHOLD" ]]; then
        error "p99 latency ${P99_LATENCY}ms exceeds threshold ${LATENCY_THRESHOLD}ms"
        return 1
    fi
    return 0
}

# ── Rollback function ─────────────────────────────────────────────────────────
rollback() {
    warn "ROLLING BACK $SERVICE to stable:$STABLE_TAG"
    helm upgrade "$SERVICE" "$CHART" \
        --namespace "$NAMESPACE" \
        --set "image.repository=${IMAGE_REPO}" \
        --set "image.tag=${STABLE_TAG}" \
        --set "canary.enabled=false" \
        --set "canary.weight=0" \
        ${VALUES_FLAG} \
        --timeout 5m \
        --atomic \
        --wait || warn "Rollback helm upgrade failed — check cluster state"
    info "Rollback complete"
}

# ── Helm deploy at given weight ───────────────────────────────────────────────
deploy_canary() {
    local weight="$1"
    local extra_flags=""

    $DRY_RUN && extra_flags="--dry-run"

    helm upgrade --install "$SERVICE" "$CHART" \
        --namespace "$NAMESPACE" \
        --set "image.repository=${IMAGE_REPO}" \
        --set "image.tag=${IMAGE_TAG}" \
        --set "canary.enabled=true" \
        --set "canary.weight=${weight}" \
        ${VALUES_FLAG} \
        --timeout 8m \
        --atomic \
        --cleanup-on-fail \
        --wait \
        $extra_flags
}

# ── Main canary loop ──────────────────────────────────────────────────────────
trap 'error "Canary interrupted"; rollback; exit 1' INT TERM

IFS=',' read -ra STEP_ARRAY <<< "$STEPS"

for WEIGHT in "${STEP_ARRAY[@]}"; do
    info "━━━ Canary step: ${WEIGHT}% ━━━"
    deploy_canary "$WEIGHT"

    if $DRY_RUN; then
        info "Dry run — skipping metric monitoring"
        continue
    fi

    info "Monitoring at ${WEIGHT}% for ${STEP_DURATION}s..."
    CHECKS=$(( STEP_DURATION / 10 ))

    for i in $(seq 1 "$CHECKS"); do
        sleep 10
        if ! check_metrics "$SERVICE"; then
            error "Health check failed at ${WEIGHT}% (check $i/$CHECKS)"
            rollback
            exit 1
        fi
        info "Check ${i}/${CHECKS} — OK"
    done

    info "✓ Step ${WEIGHT}% passed"
done

# ── Finalise: remove canary flag ──────────────────────────────────────────────
if ! $DRY_RUN; then
    info "Finalising: setting canary.enabled=false"
    helm upgrade "$SERVICE" "$CHART" \
        --namespace "$NAMESPACE" \
        --set "image.repository=${IMAGE_REPO}" \
        --set "image.tag=${IMAGE_TAG}" \
        --set "canary.enabled=false" \
        --set "canary.weight=0" \
        ${VALUES_FLAG} \
        --timeout 5m \
        --atomic \
        --wait
fi

info "Canary deployment complete: ${SERVICE}:${IMAGE_TAG} → ${NAMESPACE}"
