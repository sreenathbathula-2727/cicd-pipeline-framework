#!/usr/bin/env bash
# rollback.sh — Emergency rollback to a previous Helm revision or specific image
#
# Usage:
#   # Rollback to previous Helm revision (default)
#   ./scripts/rollback.sh --service order-service --namespace production
#
#   # Rollback to specific Helm revision
#   ./scripts/rollback.sh --service order-service --namespace production --revision 5
#
#   # Rollback to specific Docker image
#   ./scripts/rollback.sh --service order-service --namespace production \
#     --image 123456789.dkr.ecr.us-east-1.amazonaws.com/order-service:v1.9.0

set -euo pipefail

SERVICE=""
NAMESPACE="production"
REVISION=0          # 0 = previous
IMAGE=""
CHART="helm/app-chart"
VALUES_FILE=""
REASON=""

while [[ $# -gt 0 ]]; do
    case $1 in
        --service)    SERVICE="$2";    shift 2 ;;
        --namespace)  NAMESPACE="$2";  shift 2 ;;
        --revision)   REVISION="$2";   shift 2 ;;
        --image)      IMAGE="$2";      shift 2 ;;
        --chart)      CHART="$2";      shift 2 ;;
        --values)     VALUES_FILE="$2"; shift 2 ;;
        --reason)     REASON="$2";     shift 2 ;;
        *) echo "Unknown option: $1"; exit 1 ;;
    esac
done

[[ -z "$SERVICE"   ]] && { echo "Error: --service is required";   exit 1; }

RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; NC='\033[0m'
info()  { echo -e "${GREEN}[INFO]${NC} $*"; }
warn()  { echo -e "${YELLOW}[WARN]${NC} $*"; }
error() { echo -e "${RED}[ERROR]${NC} $*" >&2; }

# ── Log rollback intent ───────────────────────────────────────────────────────
warn "╔══════════════════════════════════════════════════╗"
warn "║           INITIATING ROLLBACK                    ║"
warn "╠══════════════════════════════════════════════════╣"
warn "║ Service:   ${SERVICE}"
warn "║ Namespace: ${NAMESPACE}"
warn "║ Reason:    ${REASON:-not specified}"
warn "╚══════════════════════════════════════════════════╝"

START_TIME=$(date -u +%Y-%m-%dT%H:%M:%SZ)

# ── Capture current state for audit ──────────────────────────────────────────
CURRENT_IMAGE=$(kubectl get deployment "$SERVICE" -n "$NAMESPACE" \
    -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null || echo "unknown")
CURRENT_REVISION=$(helm history "$SERVICE" -n "$NAMESPACE" --max 1 -o json \
    | jq -r '.[0].revision' 2>/dev/null || echo "unknown")

info "Current image:    $CURRENT_IMAGE"
info "Current revision: $CURRENT_REVISION"

# ── Perform rollback ──────────────────────────────────────────────────────────
if [[ -n "$IMAGE" ]]; then
    # Image-based rollback via Helm upgrade
    info "Rolling back to image: $IMAGE"
    IMAGE_REPO="${IMAGE%:*}"
    IMAGE_TAG="${IMAGE#*:}"
    VALUES_FLAG="${VALUES_FILE:+--values $VALUES_FILE}"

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
else
    # Helm revision rollback
    info "Rolling back to helm revision: ${REVISION:-previous}"
    helm rollback "$SERVICE" "$REVISION" \
        --namespace "$NAMESPACE" \
        --wait \
        --timeout 5m
fi

# ── Verify rollout ────────────────────────────────────────────────────────────
info "Verifying rollout..."
kubectl rollout status "deployment/${SERVICE}" \
    --namespace "$NAMESPACE" \
    --timeout=5m

# ── Confirm new state ─────────────────────────────────────────────────────────
NEW_IMAGE=$(kubectl get deployment "$SERVICE" -n "$NAMESPACE" \
    -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null || echo "unknown")
NEW_REVISION=$(helm history "$SERVICE" -n "$NAMESPACE" --max 1 -o json \
    | jq -r '.[0].revision' 2>/dev/null || echo "unknown")

info "━━━ Rollback Summary ━━━"
info "Service:          $SERVICE / $NAMESPACE"
info "Previous image:   $CURRENT_IMAGE"
info "Rolled back to:   $NEW_IMAGE"
info "Helm revision:    $CURRENT_REVISION → $NEW_REVISION"
info "Completed at:     $(date -u +%Y-%m-%dT%H:%M:%SZ)"

# ── Write audit record ────────────────────────────────────────────────────────
AUDIT_FILE="/tmp/rollback-audit-${SERVICE}-$(date +%Y%m%d%H%M%S).json"
cat > "$AUDIT_FILE" <<EOF
{
  "event": "rollback",
  "service": "${SERVICE}",
  "namespace": "${NAMESPACE}",
  "initiated_at": "${START_TIME}",
  "completed_at": "$(date -u +%Y-%m-%dT%H:%M:%SZ)",
  "previous_image": "${CURRENT_IMAGE}",
  "rolled_back_to": "${NEW_IMAGE}",
  "helm_revision_from": "${CURRENT_REVISION}",
  "helm_revision_to": "${NEW_REVISION}",
  "reason": "${REASON:-not specified}",
  "initiated_by": "${USER:-unknown}"
}
EOF

info "Audit record: $AUDIT_FILE"
info "Rollback complete"
