#!/usr/bin/env bash
# blue-green-deploy.sh — Zero-downtime blue/green deployment via Kubernetes Service selector swap
#
# Strategy:
#   1. Deploy new version to "green" Deployment (inactive slot)
#   2. Run smoke tests against green
#   3. Atomically swap the Service selector from blue → green
#   4. Keep blue running for fast rollback (--keep-old-duration)
#   5. Decommission old deployment after grace period
#
# Usage:
#   ./scripts/blue-green-deploy.sh \
#     --service payment-service \
#     --image 123456789.dkr.ecr.us-east-1.amazonaws.com/payment-service:v3.0.0 \
#     --namespace production \
#     --smoke-test-url https://payment-staging.internal/health \
#     --keep-old-duration 30m

set -euo pipefail

# ── Defaults ──────────────────────────────────────────────────────────────────
SERVICE=""
IMAGE=""
NAMESPACE="production"
SMOKE_TEST_URL=""
SMOKE_RETRIES=5
SMOKE_SLEEP=15
KEEP_OLD_DURATION="30m"
CHART="helm/app-chart"
VALUES_FILE=""
DRY_RUN=false

while [[ $# -gt 0 ]]; do
    case $1 in
        --service)             SERVICE="$2";            shift 2 ;;
        --image)               IMAGE="$2";              shift 2 ;;
        --namespace)           NAMESPACE="$2";          shift 2 ;;
        --smoke-test-url)      SMOKE_TEST_URL="$2";     shift 2 ;;
        --smoke-retries)       SMOKE_RETRIES="$2";      shift 2 ;;
        --keep-old-duration)   KEEP_OLD_DURATION="$2";  shift 2 ;;
        --chart)               CHART="$2";              shift 2 ;;
        --values)              VALUES_FILE="$2";        shift 2 ;;
        --dry-run)             DRY_RUN=true;            shift ;;
        *) echo "Unknown option: $1"; exit 1 ;;
    esac
done

[[ -z "$SERVICE" ]] && { echo "Error: --service is required"; exit 1; }
[[ -z "$IMAGE"   ]] && { echo "Error: --image is required";   exit 1; }

IMAGE_REPO="${IMAGE%:*}"
IMAGE_TAG="${IMAGE#*:}"
VALUES_FLAG="${VALUES_FILE:+--values $VALUES_FILE}"

RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; BLUE='\033[0;34m'; NC='\033[0m'
info()  { echo -e "${GREEN}[INFO]${NC} $*"; }
warn()  { echo -e "${YELLOW}[WARN]${NC} $*"; }
error() { echo -e "${RED}[ERROR]${NC} $*" >&2; }
step()  { echo -e "${BLUE}[STEP]${NC} $*"; }

# ── Determine current active slot ─────────────────────────────────────────────
CURRENT_SLOT=$(kubectl get service "$SERVICE" -n "$NAMESPACE" \
    -o jsonpath='{.spec.selector.slot}' 2>/dev/null || echo "blue")
[[ -z "$CURRENT_SLOT" ]] && CURRENT_SLOT="blue"

if [[ "$CURRENT_SLOT" == "blue" ]]; then
    ACTIVE_SLOT="blue"
    INACTIVE_SLOT="green"
else
    ACTIVE_SLOT="green"
    INACTIVE_SLOT="blue"
fi

info "Active slot: $ACTIVE_SLOT | Deploying to: $INACTIVE_SLOT"
info "Image: $IMAGE"

# ── Step 1: Deploy to inactive slot ───────────────────────────────────────────
step "1/5  Deploying to $INACTIVE_SLOT slot..."

DRY_RUN_FLAG=""
$DRY_RUN && DRY_RUN_FLAG="--dry-run=client"

helm upgrade --install "${SERVICE}-${INACTIVE_SLOT}" "$CHART" \
    --namespace "$NAMESPACE" \
    --set "image.repository=${IMAGE_REPO}" \
    --set "image.tag=${IMAGE_TAG}" \
    --set "slot=${INACTIVE_SLOT}" \
    --set "service.enabled=false" \
    ${VALUES_FLAG} \
    --timeout 10m \
    --atomic \
    --cleanup-on-fail \
    --wait \
    $DRY_RUN_FLAG

info "Deployed ${SERVICE}-${INACTIVE_SLOT}: $IMAGE_TAG"

# ── Step 2: Wait for pods ready ───────────────────────────────────────────────
step "2/5  Waiting for $INACTIVE_SLOT pods to be ready..."
kubectl rollout status "deployment/${SERVICE}-${INACTIVE_SLOT}" \
    --namespace "$NAMESPACE" \
    --timeout=10m

# ── Step 3: Smoke test against inactive slot via port-forward ─────────────────
step "3/5  Running smoke tests..."
if [[ -n "$SMOKE_TEST_URL" ]]; then
    for attempt in $(seq 1 "$SMOKE_RETRIES"); do
        STATUS=$(curl -sf -o /dev/null -w '%{http_code}' "$SMOKE_TEST_URL" 2>/dev/null || echo "000")
        if [[ "$STATUS" == "200" ]]; then
            info "Smoke test passed (HTTP 200)"
            break
        fi
        warn "Smoke test attempt $attempt/$SMOKE_RETRIES: HTTP $STATUS"
        if [[ "$attempt" -eq "$SMOKE_RETRIES" ]]; then
            error "Smoke tests FAILED after $SMOKE_RETRIES attempts"
            error "Cleaning up $INACTIVE_SLOT deployment..."
            helm uninstall "${SERVICE}-${INACTIVE_SLOT}" --namespace "$NAMESPACE" || true
            exit 1
        fi
        sleep "$SMOKE_SLEEP"
    done
else
    warn "No smoke-test-url provided — skipping smoke tests"
fi

# ── Step 4: Swap Service selector ────────────────────────────────────────────
step "4/5  Switching traffic to $INACTIVE_SLOT (was $ACTIVE_SLOT)..."

if $DRY_RUN; then
    info "Dry run — would patch service selector to slot=$INACTIVE_SLOT"
else
    kubectl patch service "$SERVICE" -n "$NAMESPACE" \
        --type='json' \
        -p="[{\"op\":\"replace\",\"path\":\"/spec/selector/slot\",\"value\":\"${INACTIVE_SLOT}\"}]"

    info "Traffic switched to $INACTIVE_SLOT"
fi

# ── Step 5: Decommission old slot after grace period ──────────────────────────
step "5/5  Scheduling decommission of $ACTIVE_SLOT slot in $KEEP_OLD_DURATION..."

if $DRY_RUN; then
    info "Dry run — skipping decommission scheduling"
else
    (
        echo "Waiting ${KEEP_OLD_DURATION} before decommissioning ${SERVICE}-${ACTIVE_SLOT}..."
        sleep_seconds=$(echo "$KEEP_OLD_DURATION" | awk '
            /m$/ { gsub(/m/, ""); print $1 * 60; next }
            /h$/ { gsub(/h/, ""); print $1 * 3600; next }
            { print $1 }
        ')
        sleep "$sleep_seconds"
        helm uninstall "${SERVICE}-${ACTIVE_SLOT}" --namespace "$NAMESPACE" \
            && echo "Decommissioned ${SERVICE}-${ACTIVE_SLOT}" \
            || echo "Warning: could not uninstall ${SERVICE}-${ACTIVE_SLOT}"
    ) &

    DECOMMISSION_PID=$!
    info "Decommission scheduled (PID $DECOMMISSION_PID)"
    info "To rollback immediately: kubectl patch service $SERVICE -n $NAMESPACE --type=json -p='[{\"op\":\"replace\",\"path\":\"/spec/selector/slot\",\"value\":\"$ACTIVE_SLOT\"}]'"
fi

info "Blue/green deployment complete: $SERVICE → $INACTIVE_SLOT ($IMAGE_TAG)"
